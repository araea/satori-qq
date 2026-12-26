package com.satori.qq.core;

import com.satori.qq.Cfg;
import com.satori.qq.L;
import com.satori.qq.net.HttpServer;
import com.satori.qq.net.HttpServer.HttpReq;
import com.satori.qq.net.HttpServer.HttpResult;
import com.satori.qq.qq.ExtraSvc;
import com.satori.qq.qq.Media;
import com.satori.qq.qq.QQClient;
import com.satori.qq.satori.Codec;
import com.satori.qq.satori.Multipart;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/** HTTP 这一侧：鉴权、路由、请求体解析、资源文件的回读（含 Range），错误统一成 {code, message}。 */
final class HttpRoutes {
    private final Cfg cfg;
    private final QQClient qq;
    private final Identity identity;
    private final MsgStore store;
    private final Resources resources;
    private final OutboundGate gate;
    private final Dispatcher dispatcher;
    private final Monitor monitor;
    private final Webhooks webhooks;
    private final Events events;

    HttpRoutes(Cfg cfg, QQClient qq, Identity identity, MsgStore store, Resources resources, OutboundGate gate,
               Dispatcher dispatcher, Monitor monitor, Webhooks webhooks, Events events) {
        this.webhooks = webhooks;
        this.events = events;
        this.cfg = cfg;
        this.qq = qq;
        this.identity = identity;
        this.store = store;
        this.resources = resources;
        this.gate = gate;
        this.dispatcher = dispatcher;
        this.monitor = monitor;
    }

    /** upload.create 的请求体直接流到磁盘，不整份读进 QQ 进程的堆。 */
    boolean streams(String method, String path) {
        return "POST".equals(method) && "/v1/upload.create".equals(path);
    }

    HttpResult handle(HttpReq req) {
        try {
            String path = req.path == null ? "/" : req.path;
            boolean get = "GET".equals(req.method);
            if (get && path.startsWith("/v1/proxy/")) return proxy(path.substring("/v1/proxy/".length()), req);
            if (get && path.startsWith("/v1/internal/")) return internalResource(path, req);
            if (get && "/healthz".equals(path)) {
                return HttpResult.json(qq.isOnline() ? 200 : 503, monitor.healthz().toString());
            }
            if (!authorized(req)) {
                // 协议的状态码表：缺失鉴权 401，权限不足（令牌不对）403。
                return hasCredentials(req)
                        ? HttpResult.error(403, "invalid_token", "invalid token", null)
                        : HttpResult.error(401, "missing_token", "missing token", null);
            }
            if (get && "/".equals(path)) {
                return HttpResult.json(200, new JSONObject()
                        .put("name", SatoriHub.APP_NAME).put("version", SatoriHub.APP_VERSION)
                        .put("protocol", "v1").toString());
            }
            if (!"POST".equals(req.method)) {
                return path.startsWith("/v1/") ? HttpResult.error(405, "Please use POST") : HttpResult.error(404, "not found");
            }
            if (!path.startsWith("/v1/")) return HttpResult.error(404, "not found");
            String method = path.substring("/v1/".length());
            // 元信息 API 与登录无关，不看 Satori-Platform / Satori-User-ID（协议 advanced/meta）。
            if ("meta".equals(method)) return json(meta());
            if ("meta/webhook.create".equals(method)) return json(webhooks.create(body(req)));
            if ("meta/webhook.delete".equals(method)) return json(webhooks.delete(body(req)));
            if (method.startsWith("meta/")) throw ApiError.unsupported(method);
            checkLoginHeaders(req);
            if ("upload.create".equals(method)) return json(upload(req));

            boolean internal = method.startsWith("internal/");
            String rawAction = internal ? method.substring("internal/".length()) : method;
            String action = policyName(internal, rawAction);
            JSONObject params = internal ? internalBody(req) : body(req);
            if ("message.create".equals(action)) {
                String idem = req.header("idempotency-key");
                if (idem != null && !idem.trim().isEmpty() && !params.has("idempotency_key")) {
                    params.put("idempotency_key", idem.trim());
                }
            }
            boolean contractMode = !req.header("x-satori-contract").isEmpty()
                    || req.header("accept").toLowerCase(Locale.ROOT).contains("application/vnd.satori-link+json");
            if (!internal && "message.create".equals(method) && contractMode) {
                Object data;
                try {
                    data = gate.guarded(method, () -> dispatcher.createMessage(params, true));
                } catch (ApiError e) {
                    if (e.http() == 400 && !"send_rejected".equals(e.slug)) throw e;
                    int sent = e.sentCount;
                    int requested = e.requestedCount > 0 ? e.requestedCount : Math.max(1, sent + 1);
                    data = SendReceipts.errorEnvelope(events, params.optString("idempotency_key", ""),
                            e, requested, sent, e.sentIds);
                }
                touchAfterWrite(false, "message.create", params);
                return json(data);
            }
            boolean multipart = internal && req.header("content-type").toLowerCase(Locale.ROOT)
                    .startsWith("multipart/form-data");
            Policy policy = multipart ? NO_CACHE : policy(internal, action, params);
            if (policy.cache && !internal && !"login.get".equals(action) && !qq.isOnline()) {
                policy = NO_CACHE;
            }
            String cacheKey = null;
            if (policy.cache) {
                cacheKey = CacheKey(method, req.header("satori-pagination"), req.body);
                HttpResult hit = cacheGet(cacheKey, policy);
                if (hit != null) return hit;
            }
            Object data;
            if (internal) {
                data = dispatcher.internal(rawAction, params);
            } else if (OutboundGuard.isMutation(method)) {
                data = gate.guarded(method, () -> dispatcher.call(method, params));
            } else {
                data = dispatcher.call(method, params);
            }
            HttpResult result = json(paginate(req, data));
            if (result.status == 200) {
                if (policy.cache && cacheableBody(result.body)) cachePut(cacheKey, result, policy);
                else if (mutates(internal, action, params)) touchAfterWrite(internal, action, params);
            }
            return result;
        } catch (ApiError e) {
            Map<String, String> extra = e.retryAfter > 0 ? Collections.singletonMap("Retry-After", String.valueOf(e.retryAfter)) : null;
            return HttpResult.error(e.http(), e.slug, e.getMessage(), extra);
        } catch (IllegalArgumentException e) {
            // 参数缺失 / 格式不对是调用方的问题，不是服务端错误。扩展动作大量用这个异常。
            return HttpResult.error(400, e.getMessage());
        } catch (IllegalStateException e) {
            return HttpResult.error(500, e.getMessage());
        } catch (Throwable t) {
            L.e("http " + req.method + " " + req.path, t);
            return HttpResult.error(500, String.valueOf(t));
        }
    }

    // ------------------------------------------------------------------ 读接口响应缓存
    //
    // 读接口的重复调用（客户端写元数据、翻同一页历史、轮询目录）占本机流量的绝大部分。
    // 这里缓存最终序列化好的 JSON 字节，不重新转换、不重进内核；失效不是模糊的 TTL：
    // 消息/目录/登录各自有版本号，任何真实变更或写动作都会把对应版本推进一格。

    private static final int CACHE_MAX_ENTRIES = 512;
    private static final long CACHE_MAX_BYTES = 32L * 1024 * 1024;
    private static final long CACHE_MAX_BODY = 1L * 1024 * 1024;

    private static final class Policy {
        final boolean cache;
        final long ttlMs;
        final long version;
        Policy(boolean cache, long ttlMs, long version) {
            this.cache = cache; this.ttlMs = ttlMs; this.version = version;
        }
    }

    private static final Policy NO_CACHE = new Policy(false, 0, 0);

    private static final class Cached {
        final HttpResult result;
        final long version;
        final long expiresAt;
        final long at;
        Cached(HttpResult result, long version, long ttlMs) {
            this.result = result;
            this.version = version;
            this.at = System.currentTimeMillis();
            this.expiresAt = ttlMs >= Long.MAX_VALUE / 2 ? Long.MAX_VALUE : at + ttlMs;
        }
    }

    private final ConcurrentHashMap<String, Cached> cache =
            new ConcurrentHashMap<>();
    private final AtomicLong cacheBytes =
            new AtomicLong();

    private static String CacheKey(String method, String pagination, byte[] body) {
        String raw;
        try { raw = new String(body, StandardCharsets.UTF_8); }
        catch (Throwable t) { raw = ""; }
        return method + '\0' + (pagination == null ? "" : pagination) + '\0' + raw;
    }

    private HttpResult cacheGet(String key, Policy policy) {
        Cached hit = cache.get(key);
        if (hit == null) return null;
        long now = System.currentTimeMillis();
        if (hit.version != policy.version || now >= hit.expiresAt) {
            if (cache.remove(key, hit)) cacheBytes.addAndGet(-hit.result.body.length);
            return null;
        }
        return hit.result;
    }

    private void cachePut(String key, HttpResult result, Policy policy) {
        if (key == null || result == null || result.body.length > CACHE_MAX_BODY) return;
        if (cache.size() >= CACHE_MAX_ENTRIES || cacheBytes.get() > CACHE_MAX_BYTES) {
            long now = System.currentTimeMillis();
            for (Map.Entry<String, Cached> e : cache.entrySet()) {
                Cached c = e.getValue();
                if (now >= c.expiresAt || cache.size() >= CACHE_MAX_ENTRIES) {
                    if (cache.remove(e.getKey(), c)) cacheBytes.addAndGet(-c.result.body.length);
                    if (cache.size() < CACHE_MAX_ENTRIES / 2) break;
                }
            }
            if (cacheBytes.get() > CACHE_MAX_BYTES) {
                for (String k : cache.keySet()) {
                    Cached c = cache.remove(k);
                    if (c != null) cacheBytes.addAndGet(-c.result.body.length);
                }
            }
        }
        Cached old = cache.put(key, new Cached(result, policy.version, policy.ttlMs));
        if (old != null) cacheBytes.addAndGet(-old.result.body.length);
        cacheBytes.addAndGet(result.body.length);
    }

    private static boolean cacheableBody(byte[] body) {
        if (body == null || body.length == 0) return false;
        byte first = body[0];
        return first == '{' || first == '[';
    }

    private static String policyName(boolean internal, String raw) {
        if (!internal) return raw;
        String name = raw == null ? "" : raw;
        String prefix = Identity.PLATFORM + "/";
        if (name.startsWith(prefix)) {
            int slash = name.indexOf('/', prefix.length());
            if (slash > 0) name = name.substring(slash + 1);
        }
        if (name.startsWith("_api/")) name = name.substring(5);
        if (name.startsWith("/")) name = name.substring(1);
        return Dispatcher.snakeCase(name.trim());
    }

    private long messageVersionFor(JSONObject p) {
        String ch = p.optString("channel_id", "");
        if (ch.isEmpty()) {
            long g = p.optLong("guild_id", 0);
            if (g == 0) g = Ids.parse(p.optString("guild_id", ""));
            if (g != 0) return store.channelVersion(QQClient.CT_GROUP, g, "");
            return store.messageVersion();
        }
        long peer = Codec.channelPeer(ch);
        if (peer == 0) return store.messageVersion();
        int chatType = Codec.isPrivateChannel(ch) ? QQClient.CT_C2C : QQClient.CT_GROUP;
        return store.channelVersion(chatType, peer, "");
    }

    private static long mix(long a, long b) {
        return (a * 0x9E3779B97F4A7C15L) ^ b;
    }

    private long directoryVersionFor(JSONObject p) {
        long v = mix(store.directoryVersion(), qq.groupVersion());
        String gid = p.optString("guild_id", p.optString("group_id", p.optString("channel_id", "")));
        long g = Ids.parse(gid);
        if (g != 0) v = mix(v, qq.memberVersion(g));
        return v;
    }

    private Policy policy(boolean internal, String name, JSONObject p) {
        if (internal) {
            if (name.equals("call") || name.equals("status") || name.equals("stealth")
                    || name.equals("search_probe") || name.equals("request_list")) return NO_CACHE;
            if (name.equals("capabilities") || name.equals("help")) return new Policy(true, Long.MAX_VALUE, 0);
            if (name.equals("version")) return new Policy(true, 300_000L, 0);
            if (name.equals("compat") || name.equals("selftest")) {
                if (p.optBoolean("force", false)) return NO_CACHE;
                return new Policy(true, 1_000L, store.directoryVersion());
            }
            if (name.equals("message_search")) {
                if (p.optBoolean("refresh", false)) return NO_CACHE;
                return new Policy(true, 30_000L, messageVersionFor(p));
            }
            if (name.equals("message_context") || name.equals("chat_screenshot")
                    || name.equals("get_forward") || name.equals("voice_to_text")) {
                return new Policy(true, 60_000L, messageVersionFor(p));
            }
            if (name.equals("reaction_summary")) {
                return new Policy(true, 5_000L, messageVersionFor(p));
            }
            if (name.equals("title_display") || name.equals("honor_display")) {
                if (p.has("show") || p.has("enable")) return NO_CACHE;
                return new Policy(true, 60_000L, directoryVersionFor(p));
            }
            if (name.equals("group_settings")) {
                // Without any write key this is a read of the cached detail.
                for (String writeKey : new String[]{"join", "add_option", "question", "answer",
                        "allow_invite", "searchable", "search_by_name", "search_by_code",
                        "msg_limit", "intro"}) {
                    if (p.has(writeKey)) return NO_CACHE;
                }
                return new Policy(true, 60_000L, directoryVersionFor(p));
            }
            ExtraSvc.Spec spec = ExtraSvc.find(name);
            if (spec != null) {
                if (spec.write) return NO_CACHE;
                if (p.optBoolean("force", false) || p.optBoolean("refresh", false)) return NO_CACHE;
                if ("group_detail".equals(name) && p.optBoolean("refresh", false)) return NO_CACHE;
                long ttl = ("group_essence_list".equals(name) || "group_bulletin_get".equals(name)
                        || "group_honor".equals(name) || "fav_emoji_list".equals(name)
                        || "group_essence_latest".equals(name) || "pskey".equals(name)
                        || "group_file_list".equals(name) || "group_file_get".equals(name))
                        ? 10_000L : 60_000L;
                return new Policy(true, ttl, directoryVersionFor(p));
            }
            if (Capabilities.isReadAction(name)) return new Policy(true, 60_000L, directoryVersionFor(p));
            return NO_CACHE;
        }
        switch (name) {
            case "login.get":
                return new Policy(true, 10_000L, store.loginVersion());
            case "message.list":
            case "message.get":
            case "reaction.list":
                return new Policy(true, 120_000L, messageVersionFor(p));
            case "channel.get":
            case "channel.list":
            case "guild.get":
            case "guild.list":
            case "guild.member.get":
            case "guild.member.list":
            case "guild.member.role.list":
            case "guild.role.list":
            case "user.channel.create":
            case "user.get":
            case "friend.list":
                if (p.optBoolean("refresh", false)) return NO_CACHE;
                return new Policy(true, 60_000L, directoryVersionFor(p));
            default:
                return NO_CACHE;
        }
    }

    /** Message/reaction writes no longer invalidate directory/member caches; only real directory writes do. */
    private void touchAfterWrite(boolean internal, String name, JSONObject params) {
        String action = name;
        JSONObject target = params;
        if (internal && "call".equals(name) && params != null) {
            action = params.optString("action", "").trim();
            target = params.optJSONObject("params");
        }
        if (!internal) {
            switch (action) {
                case "message.create":
                case "message.delete":
                case "reaction.create":
                case "reaction.delete":
                    store.touchMessage();
                    touchChannelFrom(target);
                    return;
                case "channel.update":
                case "channel.mute":
                case "guild.member.kick":
                case "guild.member.mute":
                case "guild.member.role.set":
                case "guild.member.role.unset":
                case "friend.approve":
                case "friend.delete":
                case "guild.approve":
                case "guild.member.approve":
                    store.touchDirectory();
                    store.touchMessage();
                    return;
                default:
                    store.touchAll();
                    return;
            }
        }
        switch (action == null ? "" : action) {
            case "poke":
            case "dice":
            case "rps":
            case "essence":
            case "reaction_clear":
            case "message_forward":
            case "forward_message":
            case "typing":
                store.touchMessage();
                touchChannelFrom(target);
                return;
            case "nick":
            case "avatar":
            case "set_avatar":
            case "long_nick":
            case "signature":
            case "profile_set":
            case "online_status":
                store.touchLogin();
                store.touchDirectory();
                return;
            default:
                store.touchAll();
        }
    }

    private void touchChannelFrom(JSONObject p) {
        if (p == null) return;
        String channel = p.optString("channel_id", "");
        if (channel.isEmpty()) {
            long g = p.optLong("guild_id", p.optLong("group_id", 0));
            if (g != 0) store.touchChannel(QQClient.CT_GROUP, g, "");
            else {
                long u = p.optLong("user_id", 0);
                if (u != 0) store.touchChannel(QQClient.CT_C2C, u, "");
            }
            return;
        }
        long peer = Codec.channelPeer(channel);
        if (peer == 0) return;
        store.touchChannel(Codec.isPrivateChannel(channel) ? QQClient.CT_C2C : QQClient.CT_GROUP, peer, "");
    }

    private static boolean mutates(boolean internal, String name, JSONObject params) {
        if (internal) {
            if ("call".equals(name) && params != null) {
                return Capabilities.isWriteAction(params.optString("action", "").trim());
            }
            return Capabilities.isWriteAction(name);
        }
        return OutboundGuard.isMutation(name);
    }

    private static HttpResult json(Object data) {
        return HttpResult.jsonBytes(200, Json.bytes(data == null ? JSONObject.NULL : data));
    }

    private JSONObject meta() throws Exception {
        return new JSONObject()
                .put("logins", new JSONArray().put(identity.loginFull()))
                .put("proxy_urls", new JSONArray());
    }

    // ------------------------------------------------------------------ 鉴权

    /** 请求带了令牌（不论对错）：区分「缺失鉴权」与「令牌不对」。 */
    private static boolean hasCredentials(HttpReq req) {
        if (!req.header("authorization").isEmpty()) return true;
        for (String part : req.query.split("&")) {
            if (part.equals("access_token") || part.startsWith("access_token=")) return true;
        }
        return false;
    }

    private static boolean constantTimeEquals(String expected, String given) {
        if (expected == null) expected = "";
        if (given == null) given = "";
        byte[] a = expected.getBytes(StandardCharsets.UTF_8);
        byte[] b = given.getBytes(StandardCharsets.UTF_8);
        return a.length == b.length && MessageDigest.isEqual(a, b);
    }

    private boolean authorized(HttpReq req) {
        if (cfg.token == null || cfg.token.isEmpty()) return true;
        String auth = req.header("authorization");
        if (auth.regionMatches(true, 0, "Bearer ", 0, 7)
                && constantTimeEquals(cfg.token, auth.substring(7).trim())) return true;
        for (String part : req.query.split("&")) {
            int eq = part.indexOf('=');
            if (eq > 0 && "access_token".equals(part.substring(0, eq))) {
                String given = part.substring(eq + 1);
                try { given = URLDecoder.decode(given, "UTF-8"); } catch (Exception ignore) {}
                if (constantTimeEquals(cfg.token, given)) return true;
            }
        }
        return false;
    }

    /** A single-account implementation tolerates omitted selectors for compatibility, but never
     * routes a request explicitly addressed to another platform or login. */
    private void checkLoginHeaders(HttpReq req) {
        String platform = req.header("satori-platform");
        String userId = req.header("satori-user-id");
        if (!platform.isEmpty() && !Identity.PLATFORM.equals(platform)) {
            throw ApiError.loginNotFound("login not found: Satori-Platform " + platform);
        }
        if (Identity.isForeignLogin(userId, identity.selfUin())) {
            throw ApiError.loginNotFound("login not found: Satori-User-ID " + userId);
        }
    }

    // ------------------------------------------------------------------ 请求体

    private static JSONObject body(HttpReq req) {
        String text = req.bodyText();
        if (Json.blank(text)) return new JSONObject();
        try {
            return new JSONObject(text);
        } catch (Exception e) {
            throw ApiError.badRequest("malformed JSON request body");
        }
    }

    /**
     * Koishi's Satori internal proxy encodes method arguments as a JSON array, sent as JSON when
     * nothing is a blob and as {@code multipart/form-data} with the array under the field
     * {@code $} when something is. Both shapes arrive here.
     */
    private static JSONObject internalBody(HttpReq req) {
        String text = req.bodyText();
        String type = req.header("content-type");
        if (type.toLowerCase(Locale.ROOT).startsWith("multipart/form-data")) {
            List<Multipart.Part> parts = Collections.emptyList();
            try {
                parts = Multipart.parseStream(new ByteArrayInputStream(req.body), type, Media.uploadDir(), 1024 * 1024);
                for (Multipart.Part part : parts) {
                    // Only the argument array matters here; the blobs next to it are not used by any action.
                    if ("$".equals(part.name)) text = new String(Files.readAllBytes(part.file.toPath()), StandardCharsets.UTF_8);
                }
            } catch (Exception e) {
                throw ApiError.badRequest("malformed internal multipart body");
            } finally {
                for (Multipart.Part part : parts) if (part.file != null) part.file.delete();
            }
        }
        if (Json.blank(text)) return new JSONObject();
        String value = text.trim();
        try {
            if (!value.startsWith("[")) return new JSONObject(value);
            JSONArray args = new JSONArray(value);
            if (args.length() == 0) return new JSONObject();
            JSONObject first = args.optJSONObject(0);
            if (args.length() == 1 && first != null) return first;
            return new JSONObject().put("_args", args);
        } catch (Exception e) {
            throw ApiError.badRequest("malformed internal request body");
        }
    }

    /**
     * Honour {@code Satori-Pagination: true}, which the client sends when it is going to drive
     * {@code for await}. It only accepts an object with a {@code data} array, so wrap a bare array
     * (our list-shaped actions return one) and leave an already-paginated result alone. Actions
     * return everything in one page; the client then stops on the missing {@code next}.
     */
    private static Object paginate(HttpReq req, Object data) throws Exception {
        if (!"true".equalsIgnoreCase(req.header("satori-pagination").trim())) return data;
        if (data instanceof JSONArray rows) return new JSONObject().put("data", rows);
        if (data instanceof JSONObject o) {
            return o.optJSONArray("data") != null ? o : new JSONObject().put("data", new JSONArray().put(o));
        }
        return new JSONObject().put("data", new JSONArray());
    }

    // ------------------------------------------------------------------ upload.create

    private JSONObject upload(HttpReq req) throws Exception {
        String type = req.header("content-type");
        InputStream body = req.stream != null ? req.stream : new ByteArrayInputStream(req.body);
        List<Multipart.Part> parts;
        try {
            parts = Multipart.parseStream(body, type, Media.uploadDir(), HttpServer.MAX_UPLOAD_BYTES);
        } catch (Multipart.TooLarge e) {
            throw ApiError.tooLarge(e.getMessage() + "; a single upload.create file may be at most "
                    + HttpServer.MAX_UPLOAD_BYTES + " bytes");
        } catch (IllegalArgumentException e) {
            throw ApiError.badRequest(e.getMessage());
        }
        try {
            if (parts.isEmpty()) throw ApiError.badRequest("upload contains no files");
            Set<String> names = new HashSet<>();
            for (Multipart.Part part : parts) {
                if (part.name == null || part.name.isEmpty()) throw ApiError.badRequest("upload part missing name");
                if (!names.add(part.name)) throw ApiError.badRequest("duplicate upload name: " + part.name);
                if (part.contentType == null || part.contentType.isEmpty()) {
                    throw ApiError.badRequest("upload part missing Content-Type: " + part.name);
                }
            }
            JSONObject out = new JSONObject();
            JSONObject files = new JSONObject();
            for (Multipart.Part part : parts) {
                String filename = part.filename == null || part.filename.isEmpty() ? "upload.bin" : part.filename;
                File file = Media.adoptUpload(part.file, filename, part.contentType);
                part.file = null;
                JSONObject pub = resources.publishUpload(file, filename, part.contentType, part.sha256);
                String url = pub.optString("url", "");
                JSONObject media = pub.optJSONObject("media");
                out.put(part.name, url);
                if (media != null) out.put(part.name + "__media", media);
                JSONObject entry = new JSONObject().put("url", url);
                if (media != null) entry.put("media", media);
                files.put(part.name, entry);
                if (!out.has("file")) out.put("file", url);
            }
            out.put("files", files);
            return out;
        } finally {
            // Whatever was not adopted (a validation error part-way) must not linger on disk.
            for (Multipart.Part part : parts) if (part.file != null) part.file.delete();
        }
    }

    private static String kindOf(String contentType) {
        String type = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (type.startsWith("image/")) return "image";
        if (type.startsWith("audio/")) return "record";
        if (type.startsWith("video/")) return "video";
        return "file";
    }

    // ------------------------------------------------------------------ 资源回读

    private HttpResult asset(String rawId, HttpReq req) {
        if (rawId == null || rawId.isEmpty()) return HttpResult.error(400, "missing id", "missing id", null);
        String id = rawId;
        int q = id.indexOf('?');
        if (q >= 0) id = id.substring(0, q);
        try {
            id = URLDecoder.decode(id, "UTF-8");
        } catch (Exception ignore) {
            // 解不开就按原样当 id 找
        }
        try {
            if (store.getResource(id) == null) {
                return HttpResult.error(404, "media_not_found", "media not found", null);
            }
            JSONObject resolved = resources.lookup(new JSONObject().put("file", id), null);
            String file = resolved.optString("file", "");
            File local = file.isEmpty() ? null : new File(file);
            if (local == null || !local.isFile()) {
                return HttpResult.error(404, "media_not_found", "media not found", null);
            }
            String uri = identity.assetBase() + id;
            JSONObject media = resources.mediaRef(store.getResource(id), local, uri);
            long size = media.optLong("size_bytes", local.length());
            String owner = media.optString("owner_login", "");
            String mime = media.optString("mime", "application/octet-stream");
            String filename = media.optString("filename", local.getName());
            String sha = media.optString("sha256", "");
            long expires = media.optLong("expires_at_ms", 0);
            Map<String, String> extra = new LinkedHashMap<>();
            extra.put("Access-Control-Allow-Origin", "*");
            extra.put("Cache-Control", "private, max-age=60");
            extra.put("Accept-Ranges", "bytes");
            extra.put("X-Media-Owner", owner);
            extra.put("X-Media-Max-Bytes", String.valueOf(media.optLong("max_bytes", size)));
            if (expires > 0) extra.put("X-Media-Expires-At-Ms", String.valueOf(expires));
            if (!sha.isEmpty()) {
                extra.put("X-Media-Sha256", sha);
                extra.put("ETag", "\"" + sha + "\"");
            }
            extra.put("Content-Disposition", "inline; filename*=UTF-8''" + percentEncode(filename));
            long[] range = byteRange(req == null ? "" : req.header("range"), size);
            if (range != null && range[0] < 0) {
                extra.put("Content-Range", "bytes */" + size);
                resources.noteRejected();
                return HttpResult.error(416, "range_not_satisfiable",
                        "requested range is outside the " + size + " byte resource", extra);
            }
            if (range != null) {
                long length = range[1] - range[0] + 1;
                resources.noteServed(length);
                extra.put("Content-Range", "bytes " + range[0] + "-" + range[1] + "/" + size);
                return HttpResult.file(206, mime, local, range[0], length, extra);
            }
            resources.noteServed(size);
            return HttpResult.file(200, mime, local, 0, size, extra);
        } catch (ApiError e) {
            return HttpResult.error(e.http(), e.slug, e.getMessage(), null);
        } catch (Throwable t) {
            return HttpResult.error(500, "internal_error", String.valueOf(t), null);
        }
    }

    private static String percentEncode(String text) {
        try {
            StringBuilder out = new StringBuilder();
            for (byte b : (text == null ? "" : text).getBytes(StandardCharsets.UTF_8)) {
                int c = b & 0xff;
                if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                        || c == '.' || c == '_' || c == '-') out.append((char) c);
                else out.append(String.format("%%%02X", c));
            }
            return out.toString();
        } catch (Throwable t) {
            return "media";
        }
    }

    /**
     * A single {@code bytes=a-b} / {@code bytes=a-} / {@code bytes=-n} range as {@code {first, last}}
     * (inclusive). {@code null} means serve the whole thing (no header, a unit we do not know, or a
     * list of ranges — RFC 9110 lets a server ignore those); {@code {-1}} means unsatisfiable.
     */
    static long[] byteRange(String header, long size) {
        if (header == null) return null;
        String h = header.trim();
        if (!h.regionMatches(true, 0, "bytes=", 0, 6) || h.indexOf(',') >= 0) return null;
        String spec = h.substring(6).trim();
        int dash = spec.indexOf('-');
        if (dash < 0) return null;
        try {
            String from = spec.substring(0, dash).trim(), to = spec.substring(dash + 1).trim();
            long first, last;
            if (from.isEmpty()) {
                if (to.isEmpty()) return null;
                long suffix = Long.parseLong(to);
                if (suffix <= 0) return new long[]{-1};
                first = Math.max(0, size - suffix);
                last = size - 1;
            } else {
                first = Long.parseLong(from);
                last = to.isEmpty() ? size - 1 : Math.min(Long.parseLong(to), size - 1);
            }
            if (first < 0 || first >= size || last < first) return new long[]{-1};
            return new long[]{first, last};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String mimeOf(byte[] head, String name, String kind) {
        String ext = Media.guessExt(head);
        String sniffed = ext == null ? null : switch (ext) {
            case ".png" -> "image/png";
            case ".jpg" -> "image/jpeg";
            case ".gif" -> "image/gif";
            case ".webp" -> "image/webp";
            case ".mp4" -> "video/mp4";
            case ".wav" -> "audio/wav";
            case ".mp3" -> "audio/mpeg";
            default -> null;
        };
        if (sniffed != null) return sniffed;
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg") || "image".equals(kind)) return "image/jpeg";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".mp4") || "video".equals(kind)) return "video/mp4";
        if ("record".equals(kind) || n.endsWith(".silk") || n.endsWith(".amr")) return "audio/silk";
        return "application/octet-stream";
    }

    private HttpResult proxy(String encoded, HttpReq req) {
        if (encoded == null || encoded.isEmpty()) return HttpResult.error(400, "missing url");
        String url;
        try {
            url = URLDecoder.decode(encoded, "UTF-8");
        } catch (Exception e) {
            return HttpResult.error(400, "invalid url");
        }
        if (url.startsWith("internal:")) {
            // internal:{platform}/{user.id}/{path}；格式不对 400，找不到登录 404。
            String[] parts = url.substring("internal:".length()).split("/", 3);
            if (parts.length < 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
                return HttpResult.error(400, "invalid_internal_url", "invalid internal url", null);
            }
            if (!Identity.PLATFORM.equals(parts[0]) || !String.valueOf(identity.selfUin()).equals(parts[1])) {
                return HttpResult.error(404, "login_not_found", "login or resource not found", null);
            }
            if (!parts[2].startsWith("_tmp/")) return HttpResult.error(404, "media_not_found", "media not found", null);
            String id = parts[2].substring("_tmp/".length());
            if (id.isEmpty() || id.indexOf('/') >= 0 || id.indexOf('\\') >= 0) {
                return HttpResult.error(400, "invalid_internal_url", "invalid internal url", null);
            }
            return asset(id, req);
        }
        if (!isHttpUrl(url)) return HttpResult.error(400, "invalid url");
        // 本实现不下载任何外链，proxy_urls 恒为空，所以合法的外链一律不在代理范围内。
        return HttpResult.error(403, "proxy url not allowed");
    }

    private static boolean isHttpUrl(String url) {
        try {
            URI uri = new URI(url);
            String scheme = uri.getScheme();
            return scheme != null && (scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                    && uri.getHost() != null && !uri.getHost().isEmpty();
        } catch (URISyntaxException e) {
            return false;
        }
    }

    /**
     * The Satori client's login-scoped internal route, {@code /v1/internal/{platform}/{selfId}/…}.
     *
     * <p>Resource ids that {@code upload.create} hands out are written as
     * {@code internal:{platform}/{selfId}/_tmp/{id}}. A client resolving one of those goes through
     * its own internal router and comes back here as a plain GET, so without this route the id we
     * just returned cannot be read. Received media uses the same links, so this and
     * {@code /v1/proxy/…} are the only resource routes. Local-only and unauthenticated: a browser
     * {@code <img>} cannot send a token.
     */
    private HttpResult internalResource(String path, HttpReq req) {
        String[] parts = path.substring("/v1/internal/".length()).split("/", 3);
        if (parts.length < 3 || parts[2].isEmpty()) return HttpResult.error(404, "media_not_found", "media not found", null);
        if (!Identity.PLATFORM.equals(parts[0]) || Identity.isForeignLogin(parts[1], identity.selfUin())) {
            return HttpResult.error(404, "login_not_found", "internal login not found", null);
        }
        // _api is POST-only; anything else under a login is not a resource we publish.
        if (parts[2].startsWith("_tmp/")) return asset(parts[2].substring("_tmp/".length()), req);
        return HttpResult.error(404, "media_not_found", "media not found", null);
    }
}

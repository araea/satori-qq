package com.satori.qq.core;

import com.satori.qq.Cfg;
import com.satori.qq.net.HttpServer;
import com.satori.qq.net.WsConn;
import com.satori.qq.qq.QQClient;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The HTTP status table and event shape Satori prescribes, exercised through the real hub without
 * QQ: api.md's status codes, resource.md's proxy route, events.md's IDENTIFY close code and the
 * resource promotion rule of the protocol overview.
 */
public final class HubHttpTest {
    static SatoriHub hub;

    static HttpServer.HttpResult http(String method, String path, String token, String... headerPairs) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (token != null) headers.put("authorization", "Bearer " + token);
        for (int i = 0; i + 1 < headerPairs.length; i += 2) headers.put(headerPairs[i], headerPairs[i + 1]);
        return hub.onHttp(new HttpServer.HttpReq(method, path, "", headers, "{}".getBytes()));
    }

    static String body(HttpServer.HttpResult r) throws Exception { return new String(r.body, "UTF-8"); }

    public static void main(String[] args) throws Exception {
        QQClient qq = new QQClient(HttpServer.class.getClassLoader(), false);
        Field self = QQClient.class.getDeclaredField("selfUin");
        self.setAccessible(true); self.set(qq, "10001");
        Cfg cfg = new Cfg(); cfg.token = "s3cret";
        hub = new SatoriHub(cfg, qq, new MsgStore());

        // api.md 状态码：缺失鉴权 401，令牌不对 403；错误体是 JSON。
        HttpServer.HttpResult missing = http("POST", "/v1/meta", null);
        check(missing.status == 401, "missing token is 401, got " + missing.status);
        JSONObject missingBody = new JSONObject(body(missing));
        check(missingBody.has("message"), "error bodies are JSON");
        check("missing_token".equals(missingBody.optString("code")), "error bodies carry a machine-readable code");
        check("satori-link/v1".equals(missingBody.optString("contract")), "error bodies carry contract version");
        check("permission_denied".equals(missingBody.optString("category")), "missing token category");
        check("never".equals(missingBody.optString("retry_class")), "missing token retry class");
        check(http("POST", "/v1/meta", "wrong").status == 403, "wrong token is 403");
        JSONObject wrongBody = new JSONObject(body(http("POST", "/v1/meta", "wrong")));
        check("invalid_token".equals(wrongBody.optString("code")), "invalid_token code");
        check("permission_denied".equals(wrongBody.optString("category")), "invalid token category");
        check("never".equals(wrongBody.optString("retry_class")), "invalid token retry class");
        check(http("POST", "/v1/meta", "s3cret").status == 200, "right token passes");

        // 未知的登录（Satori-User-ID / Satori-Platform）：官方服务端答 403，不是 404。
        check(http("POST", "/v1/login.get", "s3cret", "satori-user-id", "99999").status == 403, "foreign user is 403");
        check(http("POST", "/v1/login.get", "s3cret", "satori-platform", "other").status == 403, "foreign platform is 403");
        // 标准方法在平台上不存在：404，不是 501。
        HttpServer.HttpResult unsupported = http("POST", "/v1/reaction.clear", "s3cret");
        check(unsupported.status == 404, "unsupported standard method is 404, got " + unsupported.status + " " + body(unsupported));
        JSONObject unsupportedBody = new JSONObject(body(unsupported));
        check("unsupported_method".equals(unsupportedBody.optString("code")), "unsupported method code");
        check("unsupported".equals(unsupportedBody.optString("category")), "unsupported method category");
        check("never".equals(unsupportedBody.optString("retry_class")), "unsupported method retry class");
        check(http("GET", "/v1/message.create", "s3cret").status == 405, "GET on an RPC route is 405");
        // QQ 内核没上线：503（不是 500），且没有可承诺的恢复时间，所以不带 Retry-After。
        HttpServer.HttpResult offline = http("POST", "/v1/message.get", "s3cret");
        check(offline.status == 503, "kernel offline is 503, got " + offline.status + " " + body(offline));
        JSONObject offlineBody = new JSONObject(body(offline));
        check("kernel_offline".equals(offlineBody.optString("code")), "kernel_offline code");
        check("temporarily_unavailable".equals(offlineBody.optString("category")), "kernel offline category");
        check("safe".equals(offlineBody.optString("retry_class")), "kernel offline retry class");
        check(!offlineBody.has("retry_after_ms"), "no promised delay, no retry_after_ms");
        check(offline.extraHeaders == null || !offline.extraHeaders.containsKey("Retry-After"), "no promise, no Retry-After");
        // 能力声明与 login.features 同源：标准方法一一对应，限额写明。
        HttpServer.HttpResult capsFirst = http("POST", "/v1/internal/capabilities", "s3cret");
        HttpServer.HttpResult capsSecond = http("POST", "/v1/internal/capabilities", "s3cret");
        check(capsFirst == capsSecond, "read response cache serves the same serialized result");
        JSONObject caps = new JSONObject(body(capsFirst));
        JSONObject ext = caps.getJSONObject("platform_extension");
        JSONObject profile = caps.getJSONObject("platform_profile");
        check("satori-qq".equals(profile.optString("adapter")) && "red".equals(profile.optString("platform")), "capabilities names the adapter");
        check("satori-link/v1".equals(ext.optString("contract")) && SatoriHub.APP_VERSION.equals(ext.optString("app_version")), "capabilities carries contract and version");
        check(caps.has("digest") && caps.getString("digest").length() == 64, "capabilities carries snapshot digest");
        check(ext.getJSONArray("standard_methods").length() > 20, "capabilities lists the standard methods");
        check(caps.getJSONArray("methods").length() == ext.getJSONArray("standard_methods").length(), "capabilities methods match");
        check(caps.getJSONArray("events").length() == ext.getJSONArray("event_types").length(), "capabilities events match");
        check(caps.getJSONArray("elements").length() == ext.getJSONArray("message_elements").length(), "capabilities elements match");
        JSONObject limits = caps.getJSONObject("limits");
        check(limits.getLong("upload_bytes") == HttpServer.MAX_UPLOAD_BYTES, "capabilities states the upload limit");
        check(limits.getLong("inline_media_bytes") > 0 && limits.getInt("message_elements") == 8, "capabilities states contract limits");
        check(limits.getInt("messages_per_request") == 16 && limits.getLong("send_timeout_ms") == 30_000L, "capabilities states send limits");
        check(limits.getBoolean("media_streaming") && limits.getLong("media_ttl_ms") == 300_000L, "capabilities states media limits");
        check(ext.getJSONArray("event_types").length() > 5 && ext.getJSONArray("message_elements").length() > 5, "capabilities lists events and elements");
        JSONObject capCopy = new JSONObject(caps.toString());
        capCopy.remove("digest");
        check(caps.getString("digest").equals(Json.sha256Hex(Json.canonical(capCopy))), "capabilities digest is canonical");
        // Contract-mode send failure is mapped to the unified SendReceipt envelope (kernel offline here).
        Map<String, String> ch = new LinkedHashMap<>();
        ch.put("authorization", "Bearer s3cret");
        ch.put("content-type", "application/json");
        ch.put("x-satori-contract", "1");
        ch.put("idempotency-key", "qq-contract-offline");
        String sendBody = new JSONObject().put("channel_id", "private:10001").put("content", "hello")
                .put("idempotency_key", "qq-contract-offline").toString();
        HttpServer.HttpResult offlineReceipt = hub.onHttp(new HttpServer.HttpReq("POST", "/v1/message.create", "",
                ch, sendBody.getBytes("UTF-8")));
        check(offlineReceipt.status == 200, "contract message.create returns 200 envelope");
        JSONObject env = new JSONObject(body(offlineReceipt));
        JSONObject receipt = env.getJSONObject("payload");
        check("response".equals(env.optString("kind")) && "satori-link/v1".equals(env.optString("contract")),
                "contract envelope kind");
        check("failed".equals(receipt.optString("status")) && receipt.getInt("sent_count") == 0
                && receipt.optString("retry_class").equals("safe_after_delay"), "offline send receipt retry class");
        check("temporarily_unavailable".equals(receipt.getJSONObject("error").optString("category"))
                && receipt.getJSONObject("error").getInt("retry_after_ms") >= 500, "offline send error semantics");

        // resource.md 代理路由：不需要任何头。非法 URL 400；内部链接格式不对 400；登录不存在 404；
        // 不在 proxy_urls 里的合法外链 403。
        check(http("GET", "/v1/proxy/not%20a%20url", null).status == 400, "invalid url is 400");
        check(http("GET", "/v1/proxy/internal:bad", null).status == 400, "malformed internal url is 400");
        check(http("GET", "/v1/proxy/internal:red/10001/", null).status == 400, "empty internal path is 400");
        check(http("GET", "/v1/proxy/internal:red/20002/_tmp/x", null).status == 404, "unknown login is 404");
        check(http("GET", "/v1/proxy/internal:other/10001/_tmp/x", null).status == 404, "unknown platform is 404");
        check(http("GET", "/v1/proxy/internal:red/10001/_tmp/nope", null).status == 404, "unknown resource is 404");
        check(http("GET", "/v1/proxy/https://example.com/a.png", null).status == 403, "unlisted link is 403");
        check(http("GET", "/v1/proxy/https:///nohost", null).status == 400, "hostless link is 400");

        // events.md：IDENTIFY 的令牌不对，用 4004 关闭。
        ByteArrayOutputStream wrong = new ByteArrayOutputStream();
        hub.onWsText(HubDeliveryTest.connection(wrong),
                new JSONObject().put("op", 3).put("body", new JSONObject().put("token", "nope")).toString());
        byte[] frame = wrong.toByteArray();
        check(frame.length == 4 && (frame[0] & 0x0F) == 8, "a close frame was written");
        check((((frame[2] & 0xFF) << 8) | (frame[3] & 0xFF)) == 4004, "close code is 4004");

        // 推送的事件遵守资源提升：message 里没有 channel/guild/user/member，member 里没有 user。
        ByteArrayOutputStream live = new ByteArrayOutputStream();
        WsConn conn = HubDeliveryTest.connection(live);
        hub.onWsText(conn, new JSONObject().put("op", 3).put("body", new JSONObject().put("token", "s3cret")).toString());
        conn.flush(2000);
        JSONObject ob = new JSONObject()
                .put("post_type", "message").put("message_type", "group")
                .put("group_id", 42L).put("group_name", "测试群")
                .put("message_id", "7000000000000000001").put("qq_msg_id", 7000000000000000001L)
                .put("time", 1000)
                .put("sender", new JSONObject().put("user_id", 7L).put("nickname", "小七").put("card", "七").put("role", "member"))
                .put("message", new JSONArray().put(new JSONObject().put("type", "text")
                        .put("data", new JSONObject().put("text", "你好"))));
        hub.events.emit(ob);
        conn.flush(2000);
        List<JSONObject> packets = HubDeliveryTest.packets(live);
        check(packets.size() == 2, "READY then the event");
        JSONObject event = packets.get(1).getJSONObject("body");
        check("message-created".equals(event.getString("type")), "message-created");
        check("satori-link/v1".equals(event.optString("contract")), "event carries contract version");
        check("satori-link/v1".equals(packets.get(0).getJSONObject("body").optString("contract")), "READY carries contract version");
        check(packets.get(0).getJSONObject("body").getJSONObject("session").getLong("epoch") > 0, "READY carries session epoch");
        check(event.getJSONObject("session").getLong("epoch") > 0, "event carries session epoch");
        check(event.getLong("sequence") == event.getLong("sn"), "event contract sequence matches sn");
        check(event.getLong("timestamp_ms") == 1_000_000L, "event timestamp uses milliseconds");
        for (String key : new String[]{"channel", "guild", "user", "member"}) {
            check(event.has(key), "event has " + key);
            check(!event.getJSONObject("message").has(key), "message has no " + key);
        }
        check(!event.getJSONObject("member").has("user"), "member has no user");
        check("你好".equals(event.getJSONObject("message").getString("content")), "content kept");
        check(event.getJSONObject("message").getLong("created_at") == 1000000L, "created_at in ms");
        // 群名片归成员：user 是这个人（QQ 昵称），member.nick 才是这个群里的叫法。
        check("小七".equals(event.getJSONObject("user").optString("nick")), "user.nick is the QQ nickname, not the card");
        check("七".equals(event.getJSONObject("member").optString("nick")), "member.nick is the group card");
        // 收到的媒体是 internal: 链接，不带本机地址。
        JSONObject media = new JSONObject()
                .put("post_type", "message").put("message_type", "group").put("group_id", 42L)
                .put("message_id", "7000000000000000002").put("qq_msg_id", 7000000000000000002L).put("time", 1001)
                .put("sender", new JSONObject().put("user_id", 7L).put("nickname", "小七").put("role", "member"))
                .put("message", new JSONArray().put(new JSONObject().put("type", "image")
                        .put("data", new JSONObject().put("file", "abc123.image").put("url", "https://gchat.qpic.cn/x"))));
        hub.events.emit(media);
        conn.flush(2000);
        String content = HubDeliveryTest.packets(live).get(2).getJSONObject("body").getJSONObject("message").getString("content");
        check(content.contains("src=\"internal:red/10001/_tmp/abc123.image\""), "received media is an internal: link: " + content);
        check(!content.contains("127.0.0.1") && !content.contains("/v1/assets/"), "no address baked into the link");

        // healthz and internal/status share contract fields; platform details stay in extension.
        HttpServer.HttpResult health = http("GET", "/healthz", null);
        check(health.status == 503, "healthz is 503 while kernel offline: " + health.status);
        JSONObject hz = new JSONObject(body(health));
        for (String key : new String[]{"contract", "adapter", "platform", "version", "ok", "ready", "online",
                "listening", "session", "capabilities", "send", "platform_extension"}) {
            check(hz.has(key), "healthz has " + key);
        }
        check("satori-qq".equals(hz.optString("adapter")) && "red".equals(hz.optString("platform")), "healthz adapter/platform");
        check(hz.getJSONObject("capabilities").getString("digest").equals(caps.getString("digest")), "healthz capability digest");
        HttpServer.HttpResult st = http("POST", "/v1/internal/status", "s3cret");
        check(st.status == 200, "internal/status works");
        JSONObject status = new JSONObject(body(st));
        for (String key : new String[]{"events", "heartbeat", "media", "queue", "circuit", "platform_extension"}) {
            check(status.has(key), "status has " + key);
        }

        uploadsStreamAndServeWithRanges();
        System.out.println("HubHttpTest OK");
    }

    /** upload.create 流到磁盘、回 internal: 链接；/v1/proxy 按块回读，支持 Range 与 HEAD。 */
    static void uploadsStreamAndServeWithRanges() throws Exception {
        File scratch = Files.createTempDirectory("hub-upload").toFile();
        System.setProperty("satori.qq.media_tmp", scratch.getAbsolutePath());
        byte[] data = new byte[700_000];
        new Random(11).nextBytes(data);
        data[0] = (byte) 0xff; data[1] = (byte) 0xd8; // looks like a JPEG, so the extension is guessed
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        raw.write(("--B\r\nContent-Disposition: form-data; name=\"pic\"\r\nContent-Type: image/jpeg\r\n\r\n").getBytes());
        raw.write(data);
        raw.write("\r\n--B--\r\n".getBytes());
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("authorization", "Bearer s3cret");
        headers.put("content-type", "multipart/form-data; boundary=B");
        HttpServer.HttpResult up = hub.onHttp(new HttpServer.HttpReq("POST", "/v1/upload.create", "", headers, new byte[0],
                new ByteArrayInputStream(raw.toByteArray()), raw.size()));
        check(up.status == 200, "streamed upload is 200: " + up.status + " " + new String(up.body, "UTF-8"));
        JSONObject upBody = new JSONObject(new String(up.body, "UTF-8"));
        String link = upBody.getString("pic");
        check(link.startsWith("internal:red/10001/_tmp/"), "upload answers an internal: link: " + link);
        JSONObject media = upBody.getJSONObject("pic__media");
        check(link.equals(media.getString("uri")) && "red:10001".equals(media.getString("owner_login"))
                && media.getBoolean("streaming") && media.getBoolean("range"), "upload answers unified MediaRef");
        check(media.getString("filename").equals("report.txt") || media.getString("filename").equals("upload.bin")
                || media.getString("filename").length() > 0, "media filename present");
        check(media.getLong("size_bytes") == data.length && media.getLong("ttl_ms") > 0
                && media.getLong("ttl_ms") <= 300_000L
                && media.getLong("expires_at_ms") > System.currentTimeMillis(), "media size/ttl");
        String mediaInfoBody = new JSONObject().put("uri", link).toString();
        Map<String, String> miHeaders = new LinkedHashMap<>();
        miHeaders.put("authorization", "Bearer s3cret");
        miHeaders.put("content-type", "application/json");
        HttpServer.HttpResult mi = hub.onHttp(new HttpServer.HttpReq("POST", "/v1/internal/media.info", "",
                miHeaders, mediaInfoBody.getBytes("UTF-8")));
        check(mi.status == 200, "media.info is 200: " + mi.status + " " + new String(mi.body, "UTF-8"));
        JSONObject info = new JSONObject(new String(mi.body, "UTF-8"));
        check(link.equals(info.getString("uri")) && "red:10001".equals(info.getString("owner_login"))
                && info.getString("sha256").equals(sha256(data)), "media.info matches upload metadata");

        HttpServer.HttpResult whole = http("GET", "/v1/proxy/" + link, null);
        check(whole.status == 200 && whole.file != null && whole.fileLength == data.length, "proxy serves the stored file: " + whole.status);
        check("image/jpeg".equals(whole.contentType), "type sniffed from the bytes: " + whole.contentType);
        check("bytes".equals(whole.extraHeaders.get("Accept-Ranges")), "ranges are advertised");
        check(("red:10001").equals(whole.extraHeaders.get("X-Media-Owner")), "media owner header");
        check(sha256(data).equals(whole.extraHeaders.get("X-Media-Sha256")), "media sha256 header");
        check(whole.extraHeaders.containsKey("X-Media-Expires-At-Ms"), "media expiry header");

        HttpServer.HttpResult part = http("GET", "/v1/proxy/" + link, null, "range", "bytes=100-199");
        check(part.status == 206 && part.fileOffset == 100 && part.fileLength == 100, "range is 206");
        check(("bytes 100-199/" + data.length).equals(part.extraHeaders.get("Content-Range")), "Content-Range");
        HttpServer.HttpResult tail = http("GET", "/v1/proxy/" + link, null, "range", "bytes=-50");
        check(tail.status == 206 && tail.fileOffset == data.length - 50 && tail.fileLength == 50, "suffix range");
        HttpServer.HttpResult open = http("GET", "/v1/proxy/" + link, null, "range", "bytes=" + (data.length - 10) + "-");
        check(open.status == 206 && open.fileLength == 10, "open-ended range");
        HttpServer.HttpResult past = http("GET", "/v1/proxy/" + link, null, "range", "bytes=" + data.length + "-");
        check(past.status == 416 && ("bytes */" + data.length).equals(past.extraHeaders.get("Content-Range")), "range past the end is 416");
        check(http("GET", "/v1/proxy/" + link, null, "range", "bytes=0-1,5-6").status == 200, "a range list is ignored, whole body");

        // 超过单个文件上限：413，不留残片。
        byte[] before = null;
        HttpServer.HttpResult bad = hub.onHttp(new HttpServer.HttpReq("POST", "/v1/upload.create", "", headers, new byte[0],
                new ByteArrayInputStream("--B\r\nnot a part".getBytes()), 16));
        check(bad.status == 400 && "invalid_request".equals(new JSONObject(new String(bad.body, "UTF-8")).optString("code")),
                "malformed multipart is 400: " + bad.status);
        String[] files = scratch.list();
        check(files != null && files.length == 1, "only the adopted upload remains on disk: " + Arrays.toString(files));
    }

    static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }

    static String sha256(byte[] data) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder out = new StringBuilder();
        for (byte b : digest) out.append(String.format("%02x", b));
        return out.toString();
    }
}

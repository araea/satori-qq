package com.satori.qq.core;

import com.satori.qq.net.HttpServer;
import com.satori.qq.qq.Media;
import com.satori.qq.qq.QQClient;
import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;

/**
 * 资源 id 与本地文件之间的换算。收到的媒体、{@code upload.create} 的产物、截图都以
 * {@code internal:red/<uin>/_tmp/<id>} 链接对外；这里把链接、id 与磁盘上的文件对上。
 * 统一 MediaRef 元数据（owner_login/mime/filename/sha256/size/ttl/range）也在这里生成。
 */
final class Resources {
    static final long UPLOAD_TTL_MS = 5L * 60_000L;
    static final long RECEIVED_TTL_MS = 7L * 24 * 3600_000L;
    /** 图片预取的客户端通常等 30 秒；留 5 秒给 HTTP 回包，别让两条下载路径串行撞线。 */
    private static final long IMAGE_FETCH_TIMEOUT_MS = 25_000;
    private static final ExecutorService IMAGE_FETCHES = Executors.newFixedThreadPool(8, runnable -> {
        Thread thread = new Thread(runnable, Workers.IMAGE_FETCH);
        thread.setDaemon(true);
        return thread;
    });

    private final QQClient qq;
    private final MsgStore store;
    private final Identity identity;
    private final AtomicLong uploaded = new AtomicLong();
    private final AtomicLong served = new AtomicLong();
    private final AtomicLong bytesServed = new AtomicLong();
    private final AtomicLong evicted = new AtomicLong();
    private final AtomicLong rejected = new AtomicLong();
    private final AtomicLong expired = new AtomicLong();

    Resources(QQClient qq, MsgStore store, Identity identity) {
        this.qq = qq;
        this.store = store;
        this.identity = identity;
    }

    private String ownerLogin() {
        try { return identity.loginId(); } catch (Throwable t) { return Identity.PLATFORM + ":0"; }
    }

    /** 登记一个已落盘的文件，返回对外的 {@code internal:} 链接（received/generated TTL 7 天）。 */
    String publish(String kind, File file, String filename) {
        JSONObject ref = publishRef(kind, file, filename, null, null, RECEIVED_TTL_MS, false);
        return ref.optString("url", "");
    }

    /** upload.create 产物：5 分钟 TTL，带完整 MediaRef。 */
    JSONObject publishUpload(File file, String filename, String contentType, String sha256) {
        String kind = kindOf(contentType);
        uploaded.incrementAndGet();
        return publishRef(kind, file, filename, contentType, sha256, UPLOAD_TTL_MS, true);
    }

    private JSONObject publishRef(String kind, File file, String filename, String contentType,
                                  String sha256, long ttlMs, boolean upload) {
        String mime = contentType == null || contentType.isEmpty()
                ? detectMime(file, filename, kind) : contentType;
        String sha = sha256 != null && !sha256.isEmpty() ? sha256 : Media.sha256Hex(file);
        long expires = ttlMs > 0 ? System.currentTimeMillis() + ttlMs : 0;
        String id = store.putResource(kind, "", file.getAbsolutePath(), "", filename, file.length(),
                mime, sha, ownerLogin(), expires);
        MsgStore.Resource resource = store.getResource(id);
        if (resource != null && resource.learnedAt == 0) resource.learnedAt = System.currentTimeMillis();
        JSONObject out = new JSONObject();
        try {
            out.put("url", identity.assetBase() + id);
            out.put("media", mediaRef(resource, file, identity.assetBase() + id));
        } catch (Exception ignore) {}
        return out;
    }

    private static String kindOf(String contentType) {
        String type = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (type.startsWith("image/")) return "image";
        if (type.startsWith("audio/")) return "record";
        if (type.startsWith("video/")) return "video";
        return "file";
    }

    /** 把 {@code internal:} 链接解回本地文件路径；链接属于别的登录或文件已不在，按 404 回。 */
    String resolveLink(String src) throws Exception {
        String prefix = identity.assetBase();
        if (!src.startsWith(prefix)) throw ApiError.notFound("internal resource login not found");
        String id = src.substring(prefix.length());
        checkExpiry(store.getResource(id));
        String file = lookup(new JSONObject().put("file", id), null).optString("file", "");
        if (file.isEmpty()) throw ApiError.mediaNotFound("internal resource not found");
        return file;
    }

    /** 头像一类的入参：本地路径、file:、data:、http(s)、base64 或 internal: 链接。 */
    File resolveImage(String spec) throws Exception {
        String value = spec == null ? "" : spec.trim();
        if (value.isEmpty()) throw ApiError.badRequest("missing avatar");
        if (value.startsWith("internal:")) value = resolveLink(value);
        File local = Media.resolve(value, value);
        if (local == null || !local.isFile()) throw ApiError.badRequest("cannot resolve avatar");
        return local;
    }

    private void checkExpiry(MsgStore.Resource resource) throws Exception {
        if (resource == null) return;
        if (resource.expiresAtMs > 0 && System.currentTimeMillis() > resource.expiresAtMs) {
            expired.incrementAndGet();
            if (resource.path != null && Media.isOwnedTempPath(resource.path)) {
                new File(resource.path).delete();
            }
            throw ApiError.mediaExpired("media link expired");
        }
    }

    /** Resolve an opaque file id learned from an incoming segment to a local path and/or source URL. */
    JSONObject lookup(JSONObject p, String expectedType) throws Exception {
        String id = p.optString("file", p.optString("file_id", p.optString("id", ""))).trim();
        if (id.isEmpty()) throw ApiError.badRequest("missing file/file_id");
        MsgStore.Resource resource = store.getResource(id);
        boolean registered = resource != null;
        if (resource == null) {
            // Also accept a direct local path or URL for compatibility with clients that retain segment data.
            resource = new MsgStore.Resource();
            resource.id = id;
            resource.type = expectedType == null ? "file" : expectedType;
            if (id.startsWith("http://") || id.startsWith("https://")) resource.url = id;
            else resource.path = id.startsWith("file://") ? id.substring(7) : id;
        } else {
            checkExpiry(resource);
        }
        if (expectedType != null && resource.type != null && !expectedType.equals(resource.type)) {
            throw ApiError.badRequest("resource type is " + resource.type + ", expected " + expectedType);
        }

        // Prefer an existing local file. A received image has two independent sources: the fresh
        // qpic URL and QQ's authenticated kernel downloader. Fetch both concurrently: putting the
        // kernel's 30-second wait first used to consume the caller's whole timeout before the URL
        // fallback even started. Other media keep the original sequential policy.
        File local = Media.resolve(resource.path, "");
        if (local == null && "image".equals(resource.type)) {
            local = fetchImage(resource);
            if (local != null) {
                resource.path = local.getAbsolutePath();
                resource.size = local.length();
            }
        }
        if (local == null && !"image".equals(resource.type) && resource.msgId != 0 && qq.isOnline()) {
            String downloaded = qq.downloadRichMedia(resource.chatType, resource.peerUid, resource.msgId,
                    resource.elementId, resource.fileModelId);
            if (!downloaded.isEmpty()) {
                local = new File(downloaded);
                resource.path = downloaded;
                resource.size = local.length();
            }
        }
        if (local == null && "video".equals(resource.type) && resource.msgId != 0 && qq.isOnline()) {
            String play = qq.getVideoPlayUrl(resource.chatType, resource.peerUid, resource.msgId, resource.elementId);
            if (!play.isEmpty()) {
                resource.url = play;
                local = Media.resolve("", play);
                if (local != null) resource.size = local.length();
            }
        }
        boolean hasUrl = resource.url != null && !resource.url.isEmpty();
        if (local == null && hasUrl && !"image".equals(resource.type)) local = Media.resolve("", resource.url);
        if (local == null && !hasUrl) {
            String why = !registered ? "unregistered" : resource.msgId == 0 ? "no download context" : "download failed";
            throw ApiError.mediaNotFound("resource unavailable (" + why + ")");
        }

        JSONObject out = new JSONObject()
                .put("resource_id", resource.id)
                .put("resource_type", resource.type == null ? "file" : resource.type)
                .put("file_name", resource.name == null ? "" : resource.name)
                .put("file_size", local != null ? local.length() : resource.size);
        if (local != null && "record".equals(expectedType)) {
            String format = p.optString("out_format", p.optString("outFormat", "")).trim();
            if (!format.isEmpty()) {
                File converted = Media.convertRecord(qq.ref, local, format);
                if (converted == null) throw ApiError.badRequest("unsupported or failed out_format: " + format);
                local = converted;
                String produced = converted.getName();
                int dot = produced.lastIndexOf('.');
                out.put("out_format", dot >= 0 ? produced.substring(dot + 1) : format);
                out.put("file_size", local.length());
            }
        }
        out.put("file", local != null ? local.getAbsolutePath() : resource.url);
        if (hasUrl) out.put("url", resource.url);
        boolean changed = false;
        if (resource.ownerLogin == null || resource.ownerLogin.isEmpty()) {
            resource.ownerLogin = ownerLogin();
            changed = true;
        }
        if (resource.expiresAtMs == 0) {
            resource.expiresAtMs = resource.learnedAt + RECEIVED_TTL_MS;
            changed = true;
        }
        if (local != null && local.isFile()) {
            if (resource.mime == null || resource.mime.isEmpty()) {
                resource.mime = detectMime(local, resource.name, resource.type);
                changed = true;
            }
            if (resource.size <= 0) {
                resource.size = local.length();
                changed = true;
            }
        }
        if (changed) store.saveResource(resource);
        return out;
    }

    /** POST /v1/internal/media.info {uri} -> unified MediaRef or 404 media_expired/media_not_found. */
    JSONObject mediaInfo(JSONObject p) throws Exception {
        String uri = p.optString("uri", "").trim();
        if (uri.isEmpty()) uri = p.optString("url", p.optString("file", "")).trim();
        if (uri.isEmpty()) throw ApiError.badRequest("uri required");
        String prefix = identity.assetBase();
        if (!uri.startsWith(prefix)) throw ApiError.loginNotFound("internal resource login not found");
        String id = uri.substring(prefix.length());
        MsgStore.Resource resource = store.getResource(id);
        if (resource == null) throw ApiError.mediaNotFound("media not found");
        checkExpiry(resource);
        JSONObject resolved = lookup(new JSONObject().put("file", id), null);
        String path = resolved.optString("file", "");
        File local = path.isEmpty() ? null : new File(path);
        resource = store.getResource(id);
        return mediaRef(resource, local, uri);
    }

    /** Build the contract MediaRef for a resource; lazily computes sha256/mime and persists them. */
    JSONObject mediaRef(MsgStore.Resource resource, File local, String uri) throws Exception {
        if (resource == null) throw ApiError.mediaNotFound("media not found");
        long size = local != null && local.isFile() ? local.length() : resource.size;
        String mime = resource.mime == null ? "" : resource.mime;
        if (mime.isEmpty() && local != null) mime = detectMime(local, resource.name, resource.type);
        if (mime.isEmpty()) mime = "application/octet-stream";
        String sha = resource.sha256 == null ? "" : resource.sha256;
        if (sha.isEmpty() && local != null && local.isFile()) sha = Media.sha256Hex(local);
        long now = System.currentTimeMillis();
        long ttl = resource.expiresAtMs > 0 ? Math.max(0, resource.expiresAtMs - resource.learnedAt) : 0;
        long expires = resource.expiresAtMs > 0 ? resource.expiresAtMs : now + RECEIVED_TTL_MS;
        boolean changed = false;
        if (resource.ownerLogin == null || resource.ownerLogin.isEmpty()) {
            resource.ownerLogin = ownerLogin();
            changed = true;
        }
        if (resource.expiresAtMs == 0) {
            resource.expiresAtMs = expires;
            changed = true;
        }
        if (!mime.equals(resource.mime)) { resource.mime = mime; changed = true; }
        if (!sha.isEmpty() && !sha.equals(resource.sha256)) { resource.sha256 = sha; changed = true; }
        if (size > 0 && resource.size != size) { resource.size = size; changed = true; }
        if (changed) store.saveResource(resource);
        JSONObject out = new JSONObject()
                .put("uri", uri)
                .put("owner_login", resource.ownerLogin)
                .put("mime", mime)
                .put("filename", resource.name == null || resource.name.isEmpty()
                        ? (local != null ? local.getName() : resource.id) : resource.name)
                .put("size_bytes", size)
                .put("max_bytes", Math.max(size, HttpServer.MAX_UPLOAD_BYTES))
                .put("streaming", true)
                .put("range", true)
                .put("ttl_ms", Math.max(0, ttl))
                .put("expires_at_ms", expires);
        if (!sha.isEmpty()) out.put("sha256", sha);
        return out;
    }

    private static String detectMime(File file, String name, String kind) {
        if (file != null && file.isFile()) {
            byte[] head = new byte[32];
            int n = 0;
            try (FileInputStream in = new FileInputStream(file)) { n = Math.max(0, in.read(head)); }
            catch (Throwable ignore) {}
            String ext = Media.guessExt(n == head.length ? head : Arrays.copyOf(head, n));
            if (ext != null) {
                String mime = switch (ext) {
                    case ".png" -> "image/png";
                    case ".jpg" -> "image/jpeg";
                    case ".gif" -> "image/gif";
                    case ".webp" -> "image/webp";
                    case ".mp4" -> "video/mp4";
                    case ".wav" -> "audio/wav";
                    case ".mp3" -> "audio/mpeg";
                    default -> null;
                };
                if (mime != null) return mime;
            }
        }
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg") || "image".equals(kind)) return "image/jpeg";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".mp4") || "video".equals(kind)) return "video/mp4";
        if (n.endsWith(".pdf")) return "application/pdf";
        if ("record".equals(kind) || n.endsWith(".silk") || n.endsWith(".amr")) return "audio/silk";
        return "application/octet-stream";
    }

    /** Hourly TTL cleanup: remove expired resource entries and module-owned files. */
    int cleanup() {
        long now = System.currentTimeMillis();
        List<MsgStore.Resource> gone = store.expireResources(now);
        int deleted = 0;
        for (MsgStore.Resource r : gone) {
            expired.incrementAndGet();
            evicted.incrementAndGet();
            if (r.path != null && !r.path.isEmpty() && Media.isOwnedTempPath(r.path)) {
                if (new File(r.path).delete()) deleted++;
            }
        }
        return deleted;
    }

    void noteRejected() { rejected.incrementAndGet(); }
    void noteServed(long bytes) {
        served.incrementAndGet();
        bytesServed.addAndGet(Math.max(0, bytes));
    }

    JSONObject stats() {
        JSONObject out = new JSONObject();
        try {
            out.put("uploaded", uploaded.get());
            out.put("served", served.get());
            out.put("bytes_served", bytesServed.get());
            out.put("evicted", evicted.get());
            out.put("rejected", rejected.get());
            out.put("expired", expired.get());
            out.put("ttl_ms", UPLOAD_TTL_MS);
            out.put("max_bytes", HttpServer.MAX_UPLOAD_BYTES);
            out.put("streaming", true);
            out.put("range", true);
        } catch (Exception ignore) {}
        return out;
    }

    /**
     * Race the public image URL against QQ's message-scoped downloader. The first non-empty file
     * wins; if one source fails, the other still has the rest of the shared 25-second budget.
     * Cancelling the loser also interrupts a kernel latch wait. A native download already started
     * by QQ may finish in the background, which is harmless and can populate QQ's own cache.
     */
    private File fetchImage(MsgStore.Resource resource) {
        String url = resource.url == null ? "" : resource.url;
        boolean kernel = resource.msgId != 0 && qq.isOnline();
        if (url.isEmpty() && !kernel) return null;

        CompletableFuture<File> first = new CompletableFuture<>();
        AtomicInteger remaining = new AtomicInteger((url.isEmpty() ? 0 : 1) + (kernel ? 1 : 0));
        List<Future<?>> tasks = new ArrayList<>(2);
        if (!url.isEmpty()) {
            tasks.add(IMAGE_FETCHES.submit(() -> {
                try {
                    File file = Media.resolve("", url);
                    if (usable(file)) first.complete(file);
                } finally {
                    if (remaining.decrementAndGet() == 0) first.complete(null);
                }
            }));
        }
        if (kernel) {
            tasks.add(IMAGE_FETCHES.submit(() -> {
                try {
                    String path = qq.downloadRichMedia(resource.chatType, resource.peerUid, resource.msgId,
                            resource.elementId, resource.fileModelId);
                    File file = path.isEmpty() ? null : new File(path);
                    if (usable(file)) first.complete(file);
                } finally {
                    if (remaining.decrementAndGet() == 0) first.complete(null);
                }
            }));
        }
        try {
            File file = first.get(IMAGE_FETCH_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            return usable(file) ? file : null;
        } catch (TimeoutException | ExecutionException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            for (Future<?> task : tasks) task.cancel(true);
        }
    }

    private static boolean usable(File file) {
        return file != null && file.isFile() && file.length() > 0;
    }
}

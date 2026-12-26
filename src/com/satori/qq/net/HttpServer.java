package com.satori.qq.net;

import com.satori.qq.Cfg;
import com.satori.qq.L;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;

/** HTTP + RFC6455 server on one local port. Satori API is HTTP; events are WebSocket. */
public final class HttpServer {
    public interface Handler {
        HttpResult onHttp(HttpReq req);
        /**
         * 这条路由要不要流式读请求体。是的话 {@link HttpReq#stream} 给出限长的输入流，{@link HttpReq#body}
         * 为空，处理方自己读（上传一类大请求体不进堆）；读不完的部分由服务器在应答后丢弃。
         */
        default boolean streams(String method, String path) { return false; }
        void onWsText(WsConn conn, String text);
        default void onWsOpen(WsConn conn) {}
        default void onWsClose(WsConn conn) {}
    }

    public static final class HttpReq {
        public final String method;
        public final String path;
        public final String query;
        public final Map<String, String> headers;
        public final byte[] body;
        /** 流式路由的请求体（见 {@link Handler#streams}），其余请求为 null。 */
        public final InputStream stream;
        /** 请求体声明的长度；流式路由时 {@link #body} 为空，长度以它为准。 */
        public final long length;
        public HttpReq(String method, String path, String query, Map<String, String> headers, byte[] body) {
            this(method, path, query, headers, body, null, body == null ? 0 : body.length);
        }
        public HttpReq(String method, String path, String query, Map<String, String> headers, byte[] body,
                       InputStream stream, long length) {
            this.method = method;
            this.path = path;
            this.query = query == null ? "" : query;
            this.headers = headers;
            this.body = body == null ? new byte[0] : body;
            this.stream = stream;
            this.length = length;
        }
        public String header(String name) {
            String v = headers.get(name.toLowerCase(Locale.ROOT));
            return v == null ? "" : v;
        }
        public String bodyText() {
            try { return new String(body, "UTF-8"); } catch (Exception e) { return ""; }
        }
    }

    public static final class HttpResult {
        public final int status;
        public final String contentType;
        public final byte[] body;
        public final Map<String, String> extraHeaders;
        /** 正文来自文件的一段（{@link #file} 非空时 {@link #body} 为空）：按块写出，不整份读进堆。 */
        public final File file;
        public final long fileOffset;
        public final long fileLength;
        public HttpResult(int status, String contentType, byte[] body) {
            this(status, contentType, body, null);
        }
        public HttpResult(int status, String contentType, byte[] body, Map<String, String> extra) {
            this(status, contentType, body, extra, null, 0, 0);
        }
        private HttpResult(int status, String contentType, byte[] body, Map<String, String> extra,
                           File file, long fileOffset, long fileLength) {
            this.status = status;
            this.contentType = contentType == null ? "text/plain; charset=utf-8" : contentType;
            this.body = body == null ? new byte[0] : body;
            this.extraHeaders = extra;
            this.file = file;
            this.fileOffset = fileOffset;
            this.fileLength = fileLength;
        }
        /** 文件里 [offset, offset+length) 这一段做正文（整份文件就是 0 到 file.length()）。 */
        public static HttpResult file(int status, String contentType, File file, long offset, long length,
                                      Map<String, String> extra) {
            return new HttpResult(status, contentType, null, extra, file, offset, length);
        }
        public static HttpResult json(int status, String json) {
            return json(status, json, null);
        }
        public static HttpResult json(int status, String json, Map<String, String> extra) {
            byte[] b;
            try { b = json.getBytes("UTF-8"); } catch (Exception e) { b = new byte[0]; }
            return new HttpResult(status, "application/json; charset=utf-8", b, extra);
        }
        public static HttpResult jsonBytes(int status, byte[] json) {
            return jsonBytes(status, json, null);
        }
        public static HttpResult jsonBytes(int status, byte[] json, Map<String, String> extra) {
            return new HttpResult(status, "application/json; charset=utf-8", json, extra);
        }
        /**
         * 错误体在旧版 {@code code}/{@code message} 之上带 satori-link/v1 的分类、重试语义和
         * 可检索诊断引用。客户端按 {@code code} 分支判断，按 {@code category}/{@code retry_class}
         * 决定重试策略，不必匹配文案；{@code safe_after_delay} 一定带 {@code retry_after_ms}。
         * {@code code} 缺省按状态码取（400 invalid_request、404 not_found……）。
         */
        public static HttpResult error(int status, String message) {
            return error(status, null, message, null);
        }
        public static HttpResult error(int status, String code, String message, Map<String, String> extra) {
            String slug = code != null && !code.isEmpty() ? code : defaultCode(status);
            String category = contractCategory(slug, status);
            String retry = contractRetry(category, slug);
            try {
                JSONObject body = contractErrorJson(slug, message, category, retry, retryAfterMs(extra, category, slug));
                return json(status, body.toString(), extra);
            } catch (Exception e) { return json(status, errorBody(slug, message), extra); }
        }
        private static JSONObject contractErrorJson(String slug, String message, String category, String retry,
                                                   long retryAfterMs) throws Exception {
            JSONObject body = new JSONObject()
                    .put("contract", "satori-link/v1")
                    .put("code", slug)
                    .put("message", message == null ? "" : message)
                    .put("category", category)
                    .put("retry_class", retry)
                    .put("diagnostic_ref", "diag://satori-qq/" + (slug == null ? "error" : slug));
            if ("safe_after_delay".equals(retry)) {
                body.put("retry_after_ms", Math.min(3_600_000L, Math.max(1L, retryAfterMs)));
            }
            return body;
        }
        private static String contractCategory(String code, int status) {
            String c = code == null ? "" : code.toLowerCase(Locale.ROOT);
            if (c.equals("unsupported_method") || c.equals("unknown_action") || c.equals("removed_action")
                    || c.equals("method_not_allowed") || c.equals("unsupported_media_type")
                    || c.equals("backend_not_implemented") || c.equals("proxy_not_implemented")) return "unsupported";
            if (c.equals("send_unknown") || c.contains("outcome_unknown")) return "outcome_unknown";
            if (c.contains("rate_limit")) return "rate_limited";
            if (c.equals("send_rejected") || c.equals("internal_error") || c.equals("upload_failed")
                    || c.equals("out_of_memory")) return "platform_error";
            if (c.equals("permission_denied") || c.equals("invalid_token") || c.equals("missing_token")
                    || c.equals("login_not_found") || c.equals("forbidden") || status == 401 || status == 403) return "permission_denied";
            if (c.equals("session_stabilizing") || c.equals("kernel_offline") || c.equals("media_transfer_failed")
                    || c.startsWith("outbound_") || c.equals("kernel_search_unavailable")
                    || c.equals("overloaded") || c.equals("unavailable") || c.equals("outbound_busy")
                    || status == 429 || status == 503) return "temporarily_unavailable";
            if (c.contains("target") || c.equals("invalid_channel") || c.equals("payload_too_large")
                    || c.equals("invalid_request") || c.equals("bad_request") || c.equals("not_found")
                    || c.equals("range_not_satisfiable") || status == 400 || status == 404 || status == 413
                    || status == 416) return "invalid_target";
            return "platform_error";
        }
        private static String contractRetry(String category, String code) {
            if ("outcome_unknown".equals(category)) return "unknown_outcome";
            if ("rate_limited".equals(category)) return "safe_after_delay";
            if ("temporarily_unavailable".equals(category)) {
                String c = code == null ? "" : code.toLowerCase(Locale.ROOT);
                if (c.equals("session_stabilizing") || c.equals("media_transfer_failed")
                        || c.equals("outbound_queue_full") || c.equals("outbound_queue_timeout")
                        || c.equals("outbound_circuit_open")) return "safe_after_delay";
                return "safe";
            }
            return "never";
        }
        private static long retryAfterMs(Map<String, String> extra, String category, String code) {
            if (extra != null) {
                for (Map.Entry<String, String> entry : extra.entrySet()) {
                    if (entry.getKey() == null || !entry.getKey().toLowerCase(Locale.ROOT).equals("retry-after")) continue;
                    try {
                        double seconds = Double.parseDouble(entry.getValue().trim());
                        if (seconds > 0) return Math.round(seconds * 1000.0);
                    } catch (Exception ignored) {}
                }
            }
            if ("rate_limited".equals(category)) return 3000L;
            String c = code == null ? "" : code.toLowerCase(Locale.ROOT);
            if (c.equals("outbound_queue_timeout")) return 5000L;
            if (c.equals("media_transfer_failed") || c.equals("outbound_queue_full")) return 2000L;
            return 1000L;
        }
        public static String errorBody(String code, String message) {
            String slug = code == null ? "error" : code;
            String category = contractCategory(slug, 500);
            String retry = contractRetry(category, slug);
            long retryAfter = retryAfterMs(null, category, slug);
            try {
                return contractErrorJson(slug, message, category, retry, retryAfter).toString();
            } catch (Exception e) {
                String delay = "safe_after_delay".equals(retry) ? ",\"retry_after_ms\":" + Math.min(3_600_000L, Math.max(1L, retryAfter)) : "";
                return "{\"contract\":\"satori-link/v1\",\"code\":\"" + slug + "\",\"message\":\"error\",\"category\":\"" + category + "\",\"retry_class\":\"" + retry + "\"" + delay + ",\"diagnostic_ref\":\"diag://satori-qq\"}";
            }
        }
        public static String defaultCode(int status) {
            switch (status) {
                case 400: return "invalid_request";
                case 401: return "missing_token";
                case 403: return "forbidden";
                case 404: return "not_found";
                case 405: return "method_not_allowed";
                case 413: return "payload_too_large";
                case 416: return "range_not_satisfiable";
                case 429: return "rate_limited";
                case 503: return "unavailable";
                default: return status >= 500 ? "internal_error" : "error";
            }
        }
        public static HttpResult text(int status, String text) {
            byte[] b;
            try { b = text.getBytes("UTF-8"); } catch (Exception e) { b = new byte[0]; }
            return new HttpResult(status, "text/plain; charset=utf-8", b);
        }
    }

    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    /** 一个请求体的字节上限。整份读进内存，所以设防；对客户端的口径见 {@link #MAX_UPLOAD_BYTES}。 */
    public static final int MAX_BODY_BYTES = 64 * 1024 * 1024;
    /** keep-alive 连接空闲多久后关闭。本地客户端通常几秒内就有下一请求。 */
    private static final int KEEPALIVE_TIMEOUT_MS = 30_000;
    /** {@code upload.create} 里单个文件能有多大：请求体上限扣掉 multipart 的封装余量。 */
    public static final long MAX_UPLOAD_BYTES = MAX_BODY_BYTES - 1024 * 1024;
    private final Cfg cfg;
    private final Handler handler;
    private volatile ServerSocket server;
    private volatile boolean running;
    private volatile String lastError = "";
    /** Set by {@link #stop()}; the accept loop must not start another listener afterwards. */
    private volatile boolean stopped = true;
    private final Set<WsConn> conns = new CopyOnWriteArraySet<>();
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger CLIENT_THREADS = new AtomicInteger(1);
    private volatile ExecutorService clientPool;

    public HttpServer(Cfg cfg, Handler handler) { this.cfg = cfg; this.handler = handler; }

    public void start() {
        stopped = false;
        ExecutorService pool = Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task, "pool-4-thread-" + (CLIENT_THREADS.incrementAndGet() % 100));
            thread.setDaemon(true);
            return thread;
        });
        clientPool = pool;
        Thread t = new Thread(this::acceptLoop, "pool-4-thread-1");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Closes the listener and every attached WebSocket. The hub calls this when the master switch
     * is turned off; the port must disappear, not keep answering on a half-closed loop.
     */
    public void stop() {
        stopped = true;
        running = false;
        ServerSocket s = server;
        if (s != null) try { s.close(); } catch (Throwable ignore) {}
        for (WsConn c : conns) c.close();
        conns.clear();
        for (Socket c : clients) try { c.close(); } catch (Throwable ignore) {}
        clients.clear();
        ExecutorService pool = clientPool;
        clientPool = null;
        if (pool != null) pool.shutdownNow();
    }

    public int connectionCount() { return conns.size(); }

    /** 最近一次绑定/accept 失败的原因；绑定成功时清空。给启动阶段诊断用。 */
    public String lastError() {
        return lastError;
    }

    /** True while the accept loop holds an open, bound socket on the Satori port. */
    public boolean isListening() {
        ServerSocket s = server;
        return running && s != null && s.isBound() && !s.isClosed();
    }

    public void broadcast(String text) {
        for (WsConn c : conns) c.send(text);
    }

    private void acceptLoop() {
        while (!stopped) {
            try {
                if (stopped) return;
                server = new ServerSocket();
                server.setReuseAddress(true);
                server.bind(new InetSocketAddress(cfg.host, cfg.port));
                running = true;
                lastError = "";
                L.i("Satori server listening on " + cfg.host + ":" + cfg.port);
                while (running) {
                    Socket s = server.accept();
                    clients.add(s);
                    try {
                        ExecutorService pool = clientPool;
                        if (pool == null) throw new RejectedExecutionException("server stopped");
                        pool.execute(() -> handleClient(s));
                    } catch (Throwable rejected) {
                        clients.remove(s);
                        try { s.close(); } catch (Throwable ignore) {}
                    }
                }
            } catch (Throwable e) {
                if (stopped) return;
                lastError = e.getClass().getSimpleName()
                        + (e.getMessage() == null ? "" : ": " + e.getMessage());
                L.e("accept loop error, retry in 3s", e);
                try { if (server != null) server.close(); } catch (Throwable ignore) {}
                try { Thread.sleep(3000); } catch (InterruptedException ie) { return; }
            }
        }
    }

    /**
     * 一个连接上的请求循环。HTTP/1.1 默认复用 TCP：同一客户端连续调用方法不必反复三次握手、
     * 反复起线程；请求带 {@code Connection: close}、HTTP/1.0 未要求 keep-alive、或读请求体失败
     * 时才关闭。WebSocket 升级后由 {@link #readFrames} 接管同一条连接。
     */
    private void handleClient(Socket s) {
        WsConn conn = null;
        try {
            s.setTcpNoDelay(true);
            s.setSoTimeout(KEEPALIVE_TIMEOUT_MS);
            FastInput in = new FastInput(s.getInputStream());
            OutputStream out = s.getOutputStream();
            while (!stopped) {
                String raw;
                try {
                    raw = in.readHttpHeaders(16_384);
                } catch (SocketTimeoutException idle) {
                    break;
                }
                if (raw == null) break;
                int firstBreak = raw.indexOf("\r\n");
                String reqLine = firstBreak < 0 ? raw : raw.substring(0, firstBreak);
                int sp1 = reqLine.indexOf(' ');
                int sp2 = sp1 < 0 ? -1 : reqLine.indexOf(' ', sp1 + 1);
                String method = sp1 > 0 ? reqLine.substring(0, sp1) : "GET";
                // HEAD 就是不带正文的 GET：照 GET 路由处理，响应只写头（Content-Length 仍是正文的长度）。
                final boolean headOnly = "HEAD".equals(method);
                if (headOnly) method = "GET";
                String target = sp1 > 0 ? reqLine.substring(sp1 + 1, sp2 > 0 ? sp2 : reqLine.length()) : "/";
                String httpVersion = sp2 > 0 ? reqLine.substring(sp2 + 1).trim() : "HTTP/1.1";
                Map<String, String> headers = new LinkedHashMap<>(16, 0.75f);
                for (int pos = firstBreak < 0 ? raw.length() : firstBreak + 2; pos < raw.length(); ) {
                    int end = raw.indexOf("\r\n", pos);
                    if (end < 0) end = raw.length();
                    if (end > pos) {
                        int c = raw.indexOf(':', pos);
                        if (c > pos && c < end) {
                            headers.put(raw.substring(pos, c).trim().toLowerCase(Locale.ROOT),
                                    raw.substring(c + 1, end).trim());
                        }
                    }
                    if (end >= raw.length()) break;
                    pos = end + 2;
                }
                String path = target;
                String query = "";
                int q = target.indexOf('?');
                if (q >= 0) {
                    path = target.substring(0, q);
                    query = target.substring(q + 1);
                }
                if (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);

                String upgrade = headers.get("upgrade");
                boolean ws = upgrade != null && upgrade.equalsIgnoreCase("websocket");
                if (ws) {
                    if (!"/v1/events".equals(path)) {
                        writeResult(out, HttpResult.error(404, "not found"), false, false);
                        s.close();
                        return;
                    }
                    String key = headers.get("sec-websocket-key");
                    if (key == null) {
                        writeResult(out, HttpResult.error(400, "bad request"), false, false);
                        s.close();
                        return;
                    }
                    String accept = Base64.getEncoder().encodeToString(
                            MessageDigest.getInstance("SHA-1").digest((key + GUID).getBytes("UTF-8")));
                    String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                            + "Upgrade: websocket\r\n"
                            + "Connection: Upgrade\r\n"
                            + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
                    out.write(resp.getBytes("UTF-8"));
                    out.flush();
                    conn = new WsConn(s, out);
                    conns.add(conn);
                    L.i("Satori events connected: " + s.getRemoteSocketAddress() + " (total " + conns.size() + ")");
                    try { handler.onWsOpen(conn); } catch (Throwable t) { L.e("onWsOpen", t); }
                    readFrames(in, conn);
                    return;
                }

                String connection = headers.getOrDefault("connection", "").toLowerCase(Locale.ROOT);
                boolean keepAlive = !"close".equals(connection.trim())
                        && (httpVersion.equalsIgnoreCase("HTTP/1.1") || connection.contains("keep-alive"));
                if (headers.getOrDefault("transfer-encoding", "").toLowerCase(Locale.ROOT).contains("chunked")) {
                    // 本模块的客户端（Koishi / fetch / curl / multipart）都带 Content-Length。
                    // 不实现 chunked 时明确拒绝，比把 chunk 头当成正文、再挂住连接要好。
                    writeResult(out, HttpResult.error(400, "chunked request bodies are not supported"),
                            false, false);
                    s.close();
                    return;
                }
                long contentLength = 0;
                try { contentLength = Long.parseLong(headers.getOrDefault("content-length", "0").trim()); }
                catch (Exception ignore) {}
                if (contentLength < 0) contentLength = 0;
                if (contentLength > MAX_BODY_BYTES) {
                    // 先应答再把没读的丢掉：客户端还在发请求体时就关连接，对方会收到 RST 而读不到这条 413。
                    writeResult(out, HttpResult.error(413, "payload_too_large",
                            "request body exceeds " + (MAX_BODY_BYTES >> 20) + " MiB; a single upload.create file may be at most "
                                    + MAX_UPLOAD_BYTES + " bytes", null), false, false);
                    lingerAndDrain(s, in, contentLength);
                    return;
                }
                if (contentLength > 0 && "100-continue".equalsIgnoreCase(headers.getOrDefault("expect", "").trim())) {
                    out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes("UTF-8"));
                    out.flush();
                }
                LimitedInput stream = null;
                HttpReq req;
                if (handler.streams(method, path)) {
                    stream = new LimitedInput(in, contentLength);
                    req = new HttpReq(method, path, query, headers, new byte[0], stream, contentLength);
                } else {
                    byte[] body = readFully(in, (int) contentLength);
                    req = new HttpReq(method, path, query, headers, body);
                }
                HttpResult result;
                try {
                    result = handler.onHttp(req);
                } catch (Throwable t) {
                    L.e("http handler " + method + " " + path, t);
                    result = HttpResult.error(500, String.valueOf(t));
                }
                if (result == null) result = HttpResult.error(404, "not found");
                if (stream != null && stream.remaining() > 0) {
                    // 路由没读完请求体：keep-alive 下必须把它读干净，否则下一个请求会从正文中间开始。
                    if (!drain(in, stream.remaining())) keepAlive = false;
                }
                writeResult(out, result, headOnly, keepAlive);
                if (!keepAlive) break;
                s.setSoTimeout(KEEPALIVE_TIMEOUT_MS);
            }
        } catch (SocketTimeoutException ignored) {
            // 空闲连接到期
        } catch (IOException e) {
            // connection reset, client went away mid-request
        } catch (Throwable e) {
            L.e("http connection", e);
        } finally {
            clients.remove(s);
            if (conn != null) {
                conns.remove(conn);
                try { handler.onWsClose(conn); } catch (Throwable t) { L.e("onWsClose", t); }
            }
            try { s.close(); } catch (Throwable ignore) {}
            if (conn != null && L.verbose()) L.d("Satori events disconnected (total " + conns.size() + ")");
        }
    }

    boolean authOk(Map<String, String> headers, String query) {
        if (cfg.token == null || cfg.token.isEmpty()) return true;
        String given = null;
        String auth = headers.get("authorization");
        if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) given = auth.substring(7).trim();
        if (given == null && query != null) {
            for (String part : query.split("&")) {
                int eq = part.indexOf('=');
                String k = eq < 0 ? part : part.substring(0, eq);
                String v = eq < 0 ? "" : part.substring(eq + 1);
                if ("access_token".equals(k)) {
                    try { given = URLDecoder.decode(v, "UTF-8"); } catch (Exception e) { given = v; }
                    break;
                }
            }
        }
        return given != null && given.equals(cfg.token);
    }

    private static void writeResult(OutputStream out, HttpResult r, boolean headOnly, boolean keepAlive)
            throws Exception {
        if (r.file != null) {
            out.write(headerBytes(r.status, r.contentType, r.fileLength, r.extraHeaders, true, keepAlive));
            if (!headOnly) copyRange(out, r.file, r.fileOffset, r.fileLength);
            out.flush();
            return;
        }
        byte[] header = headerBytes(r.status, r.contentType, r.body.length, r.extraHeaders, headOnly, keepAlive);
        boolean sendBody = !headOnly && r.body.length > 0;
        if (sendBody && r.body.length <= 8192) {
            // One write for small replies: header + body arrives in a single TCP segment.
            byte[] all = new byte[header.length + r.body.length];
            System.arraycopy(header, 0, all, 0, header.length);
            System.arraycopy(r.body, 0, all, header.length, r.body.length);
            out.write(all);
        } else {
            out.write(header);
            if (sendBody) out.write(r.body);
        }
        out.flush();
    }

    /** 文件里 [offset, offset+length) 按 64 KiB 一块写出。文件在写的途中变短就提前断开，对方看到长度不符。 */
    private static void copyRange(OutputStream out, File file, long offset, long length) throws Exception {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            raf.seek(offset);
            byte[] buf = new byte[64 * 1024];
            long left = length;
            while (left > 0) {
                int n = raf.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) throw new EOFException("file shrank while serving");
                out.write(buf, 0, n);
                left -= n;
            }
        }
    }

    /**
     * keep-alive 下把路由没读的请求体读掉。超过 {@code 8 MiB} 或 {@code 10s} 还没读完就放弃，
     * 让调用方关连接，避免一条坏请求把线程和连接一直占着。
     */
    private static boolean drain(InputStream in, long remaining) {
        try {
            long deadline = System.currentTimeMillis() + 10_000L;
            long budget = Math.min(remaining, 8L * 1024 * 1024);
            byte[] sink = new byte[64 * 1024];
            while (budget > 0 && System.currentTimeMillis() < deadline) {
                int n = in.read(sink, 0, (int) Math.min(sink.length, budget));
                if (n < 0) return false;
                budget -= n;
            }
            return remaining <= 8L * 1024 * 1024 && budget <= 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 应答已发出后收尾：先关写端让对方读到应答，再把还没读的请求体丢掉（限时限量），最后才关连接。
     * 直接 close 一个还有未读数据的 socket 会发 RST，对方可能连应答都读不到，只看见「发送失败」。
     */
    private static void lingerAndDrain(Socket s, InputStream in, long remaining) {
        try {
            s.shutdownOutput();
            s.setSoTimeout(2000);
            long deadline = System.currentTimeMillis() + 10_000L;
            long budget = Math.min(remaining, 512L * 1024 * 1024);
            byte[] sink = new byte[64 * 1024];
            while (budget > 0 && System.currentTimeMillis() < deadline) {
                int n = in.read(sink, 0, (int) Math.min(sink.length, budget));
                if (n < 0) break;
                budget -= n;
            }
        } catch (Throwable ignore) {
        }
    }

    /** 至多读 {@code limit} 字节的输入流，不关底层连接；{@link #remaining} 是还没被读走的字节数。 */
    private static final class LimitedInput extends InputStream {
        private final InputStream in;
        private long left;
        LimitedInput(InputStream in, long limit) { this.in = in; this.left = limit; }
        long remaining() { return left; }
        @Override public int read() throws IOException {
            if (left <= 0) return -1;
            int b = in.read();
            if (b >= 0) left--;
            return b;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (left <= 0) return -1;
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n > 0) left -= n;
            return n;
        }
    }

    private static byte[] headerBytes(int status, String type, long length,
                                      Map<String, String> extra, boolean headOnly, boolean keepAlive) {
        String reason;
        switch (status) {
            case 200: reason = "OK"; break;
            case 204: reason = "No Content"; break;
            case 206: reason = "Partial Content"; break;
            case 400: reason = "Bad Request"; break;
            case 401: reason = "Unauthorized"; break;
            case 403: reason = "Forbidden"; break;
            case 404: reason = "Not Found"; break;
            case 405: reason = "Method Not Allowed"; break;
            case 413: reason = "Payload Too Large"; break;
            case 416: reason = "Range Not Satisfiable"; break;
            case 429: reason = "Too Many Requests"; break;
            case 502: reason = "Bad Gateway"; break;
            case 503: reason = "Service Unavailable"; break;
            default: reason = status >= 500 ? "Server Error" : "Error"; break;
        }
        StringBuilder sb = new StringBuilder(160);
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n");
        sb.append(keepAlive ? "Connection: keep-alive\r\n" : "Connection: close\r\n");
        if (type != null) sb.append("Content-Type: ").append(type).append("\r\n");
        sb.append("Content-Length: ").append(length).append("\r\n");
        if (extra != null) {
            for (Map.Entry<String, String> e : extra.entrySet()) {
                sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        sb.append("\r\n");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * A tiny socket-buffer reader. The JDK's BufferedInputStream.read() is synchronized per byte,
     * and HTTP headers / WebSocket frame headers are read one byte at a time; pulling 16 KiB at a
     * time here removes that contention on every request and every event frame.
     */
    private static final class FastInput extends InputStream {
        private final InputStream in;
        private final byte[] buf = new byte[16 * 1024];
        private int pos;
        private int end;
        FastInput(InputStream in) { this.in = in; }
        private void fill() throws IOException {
            end = in.read(buf, 0, buf.length);
            pos = 0;
            if (end <= 0) end = 0;
        }
        @Override public int read() throws IOException {
            if (pos >= end) {
                fill();
                if (end <= 0) return -1;
            }
            return buf[pos++] & 0xff;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (len <= 0) return 0;
            if (pos < end) {
                int n = Math.min(len, end - pos);
                System.arraycopy(buf, pos, b, off, n);
                pos += n;
                return n;
            }
            if (len >= buf.length) return in.read(b, off, len);
            end = in.read(buf, 0, buf.length);
            pos = 0;
            if (end <= 0) { end = 0; return -1; }
            int n = Math.min(len, end);
            System.arraycopy(buf, 0, b, off, n);
            pos = n;
            return n;
        }
        @Override public void close() throws IOException { in.close(); }
        String readHttpHeaders(int max) throws IOException {
            if (pos >= end) fill();
            if (pos >= end) return null;
            // Fast path: the complete header block is already in our 16 KiB buffer.
            int start = pos;
            for (int i = pos; i + 3 < end; i++) {
                if (buf[i] == '\r' && buf[i + 1] == '\n' && buf[i + 2] == '\r' && buf[i + 3] == '\n') {
                    pos = i + 4;
                    return new String(buf, start, pos - start, StandardCharsets.ISO_8859_1);
                }
            }
            // Slow path: header spans reads or is unusually large; consume from the current pos.
            StringBuilder sb = new StringBuilder(1024);
            int prev = -1, state = 0;
            while (true) {
                int c = read();
                if (c < 0) break;
                sb.append((char) c);
                if (c == '\n' && prev == '\r') { state++; if (state == 2) break; }
                else if (c != '\r') state = 0;
                prev = c;
                if (sb.length() > max) break;
            }
            return sb.length() == 0 ? null : sb.toString();
        }
    }

    private static byte[] readFully(InputStream in, int n) throws Exception {
        if (n <= 0) return new byte[0];
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) break;
            off += r;
        }
        if (off == n) return buf;
        byte[] slim = new byte[off];
        System.arraycopy(buf, 0, slim, 0, off);
        return slim;
    }

    private void readFrames(InputStream in, WsConn conn) throws Exception {
        ByteArrayOutputStream frag = new ByteArrayOutputStream();
        int fragOpcode = 0;
        while (true) {
            int b0 = in.read();
            if (b0 < 0) break;
            int b1 = in.read();
            if (b1 < 0) break;
            boolean fin = (b0 & 0x80) != 0;
            int opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7F;
            if (len == 126) {
                len = ((long) readN(in) << 8) | readN(in);
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) len = (len << 8) | readN(in);
            }
            byte[] mask = new byte[4];
            if (masked) { for (int i = 0; i < 4; i++) mask[i] = (byte) readN(in); }
            if (len > 64L * 1024 * 1024) { L.w("Frame too large: " + len); break; }
            byte[] payload = new byte[(int) len];
            int off = 0;
            while (off < payload.length) {
                int r = in.read(payload, off, payload.length - off);
                if (r < 0) return;
                off += r;
            }
            if (masked) for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
            conn.noteInbound();

            switch (opcode) {
                case 0x0:
                    frag.write(payload);
                    if (fin) { deliver(conn, fragOpcode, frag.toByteArray()); frag.reset(); fragOpcode = 0; }
                    break;
                case 0x1:
                case 0x2:
                    if (fin) deliver(conn, opcode, payload);
                    else { fragOpcode = opcode; frag.reset(); frag.write(payload); }
                    break;
                case 0x8:
                    conn.sendClose();
                    return;
                case 0x9:
                    conn.sendPong(payload);
                    break;
                default:
                    break;
            }
        }
    }

    private void deliver(WsConn conn, int opcode, byte[] data) {
        if (opcode != 0x1) return;
        try {
            handler.onWsText(conn, new String(data, "UTF-8"));
        } catch (Throwable t) {
            L.e("ws handler", t);
        }
    }

    private int readN(InputStream in) throws Exception {
        int v = in.read();
        if (v < 0) throw new EOFException();
        return v;
    }
}

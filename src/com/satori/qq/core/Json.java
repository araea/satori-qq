package com.satori.qq.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collection;
import java.util.Iterator;
import java.util.Map;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONObject;

/** org.json 上的几个小零件：消息段、拷贝、反射导出、分页。 */
public final class Json {
    private Json() {}

    /** 内部消息段 {@code {type:"text", data:{text}}}。 */
    static JSONObject textSegment(String text) throws Exception {
        return new JSONObject().put("type", "text").put("data", new JSONObject().put("text", text));
    }

    static JSONArray textSegments(String text) throws Exception {
        return new JSONArray().put(textSegment(text));
    }

    static JSONObject copy(JSONObject src) throws Exception {
        JSONObject out = new JSONObject();
        if (src == null) return out;
        for (Iterator<?> keys = src.keys(); keys.hasNext(); ) {
            String key = String.valueOf(keys.next());
            out.put(key, src.get(key));
        }
        return out;
    }

    /** 客户端有没有传这个字符串键（传了空串也算没传）。 */
    static boolean blank(String s) { return s == null || s.trim().isEmpty(); }

    /** Reflect a kernel payload into JSON so read actions stay tolerant of QQ's field churn. */
    public static Object reflect(Object v) throws Exception { return reflect(v, 4, 50); }

    private static Object reflect(Object v, int depth, int listCap) throws Exception {
        if (v == null) return JSONObject.NULL;
        if (v instanceof String || v instanceof Number || v instanceof Boolean) return v;
        if (v instanceof byte[] bytes) return "bytes:" + bytes.length;
        if (v instanceof Character || v.getClass().isEnum() || depth <= 0) return String.valueOf(v);
        if (v instanceof Map<?, ?> map) {
            JSONObject o = new JSONObject();
            int n = 0;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (n++ >= 200) break;
                putQuiet(o, String.valueOf(e.getKey()), reflect(e.getValue(), depth - 1, listCap));
            }
            return o;
        }
        if (v instanceof Collection<?> items) {
            JSONArray a = new JSONArray();
            int n = 0;
            for (Object e : items) {
                if (n++ >= listCap) {
                    a.put("...");
                    break;
                }
                a.put(reflect(e, depth - 1, listCap));
            }
            return a;
        }
        JSONObject o = new JSONObject();
        for (Class<?> c = v.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    putQuiet(o, f.getName(), reflect(f.get(v), depth - 1, listCap));
                } catch (Throwable ignore) {
                    // 读不出来的字段就不导出
                }
            }
        }
        return o;
    }

    private static void putQuiet(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (Throwable ignore) {
            // 键值写不进去就跳过这一项
        }
    }

    /**
     * Satori {@code List}: `{data, next}`. A request that passes neither `next` nor `limit` keeps
     * the whole result set, which is what the earlier releases returned; a request that pages gets
     * an opaque offset token back. Callers that just want one page pass `limit`.
     */
    static JSONObject page(JSONArray all, JSONObject params, int defaultLimit) throws Exception {
        JSONArray data = all == null ? new JSONArray() : all;
        String token = params == null ? "" : params.optString("next", "");
        int limit = params == null ? 0 : params.optInt("limit", 0);
        if (limit <= 0 && token.isEmpty()) return new JSONObject().put("data", data);
        if (limit <= 0) limit = defaultLimit;
        long offset = 0;
        if (!token.isEmpty()) {
            // A malformed cursor must fail rather than quietly restart at page zero: clients
            // following `next` would otherwise repeat rows (or loop forever).
            if (!token.matches("[0-9]+")) throw ApiError.badRequest("invalid next token: " + token);
            try {
                offset = Long.parseLong(token);
            } catch (NumberFormatException e) {
                throw ApiError.badRequest("invalid next token: " + token);
            }
        }
        JSONArray slice = new JSONArray();
        for (long i = offset; i < data.length() && slice.length() < limit; i++) slice.put(data.opt((int) i));
        JSONObject out = new JSONObject().put("data", slice);
        long nextOffset = offset + slice.length();
        if (nextOffset < data.length()) out.put("next", String.valueOf(nextOffset));
        return out;
    }

    // ------------------------------------------------------------------ canonical JSON / digest
    /** 键排序、无空白的 UTF-8 规范 JSON，用于能力快照 digest（与宿主/Rust 实现一致）。 */
    public static String canonical(Object value) throws Exception {
        StringBuilder out = new StringBuilder(256);
        writeCanonical(out, value);
        return out.toString();
    }

    private static void writeCanonical(StringBuilder out, Object value) throws Exception {
        if (value == null || value == JSONObject.NULL) { out.append("null"); return; }
        if (value instanceof String s) { quoteCanonical(out, s); return; }
        if (value instanceof Boolean b) { out.append(b ? "true" : "false"); return; }
        if (value instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isFinite(d) && Math.floor(d) == d && Math.abs(d) <= 9007199254740991.0) {
                out.append((long) d);
            } else {
                out.append(n.toString());
            }
            return;
        }
        if (value instanceof JSONArray a) {
            out.append('[');
            for (int i = 0; i < a.length(); i++) {
                if (i > 0) out.append(',');
                writeCanonical(out, a.opt(i));
            }
            out.append(']');
            return;
        }
        if (value instanceof JSONObject o) {
            TreeSet<String> keys = new TreeSet<>();
            for (Iterator<?> it = o.keys(); it.hasNext(); ) keys.add(String.valueOf(it.next()));
            out.append('{');
            boolean first = true;
            for (String key : keys) {
                if (!first) out.append(',');
                first = false;
                quoteCanonical(out, key);
                out.append(':');
                writeCanonical(out, o.opt(key));
            }
            out.append('}');
            return;
        }
        quoteCanonical(out, String.valueOf(value));
    }

    private static void quoteCanonical(StringBuilder out, String s) {
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\b': out.append("\\b"); break;
                case '\f': out.append("\\f"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
            }
        }
        out.append('"');
    }

    public static String sha256Hex(String text) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder out = new StringBuilder(64);
        for (byte b : digest) out.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        return out.toString();
    }

    /** SHA-256 of a file, streamed; null on error. */
    public static String sha256File(File file) {
        if (file == null || !file.isFile()) return null;
        try (InputStream in = new FileInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            byte[] digest = md.digest();
            StringBuilder out = new StringBuilder(64);
            for (byte b : digest) out.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
            return out.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------ UTF-8 JSON writer

    /**
     * Serialize a JSON value straight to UTF-8 bytes, without the intermediate String/char[] that
     * JSONObject.toString() allocates. Large list responses (hundreds of KiB) and event frames are
     * the hot callers; escaping follows RFC 8259, so any JSON parser accepts the output.
     */
    public static byte[] bytes(Object value) {
        try {
            Bytes out = new Bytes(256);
            out.value(value);
            return out.toByteArray();
        } catch (Throwable t) {
            return String.valueOf(value).getBytes(StandardCharsets.UTF_8);
        }
    }

    private static final class Bytes {
        private static final char[] HEX = "0123456789abcdef".toCharArray();
        private byte[] buf;
        private int len;

        Bytes(int cap) { buf = new byte[Math.max(32, cap)]; }

        private void need(int n) {
            if (len + n <= buf.length) return;
            int cap = buf.length;
            while (cap < len + n) cap <<= 1;
            byte[] next = new byte[cap];
            System.arraycopy(buf, 0, next, 0, len);
            buf = next;
        }

        void ascii(char c) { need(1); buf[len++] = (byte) c; }

        void pair(char a, char b) { need(2); buf[len++] = (byte) a; buf[len++] = (byte) b; }

        void raw(byte[] b, int off, int n) {
            need(n);
            System.arraycopy(b, off, buf, len, n);
            len += n;
        }

        void raw(String s) {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c > 0x7f) {
                    byte[] utf = s.substring(i).getBytes(StandardCharsets.UTF_8);
                    raw(utf, 0, utf.length);
                    return;
                }
                ascii(c);
            }
        }

        void string(String s) {
            ascii('"');
            int n = s.length();
            for (int i = 0; i < n; i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"': pair('\\', '"'); break;
                    case '\\': pair('\\', '\\'); break;
                    case '\b': pair('\\', 'b'); break;
                    case '\f': pair('\\', 'f'); break;
                    case '\n': pair('\\', 'n'); break;
                    case '\r': pair('\\', 'r'); break;
                    case '\t': pair('\\', 't'); break;
                    default:
                        if (c < 0x20) {
                            ascii('\\'); ascii('u');
                            ascii(HEX[(c >> 12) & 15]); ascii(HEX[(c >> 8) & 15]);
                            ascii(HEX[(c >> 4) & 15]); ascii(HEX[c & 15]);
                        } else if (c < 0x80) {
                            ascii(c);
                        } else if (c < 0x800) {
                            need(2);
                            buf[len++] = (byte) (0xc0 | (c >> 6));
                            buf[len++] = (byte) (0x80 | (c & 0x3f));
                        } else if (Character.isHighSurrogate(c) && i + 1 < n
                                && Character.isLowSurrogate(s.charAt(i + 1))) {
                            int cp = Character.toCodePoint(c, s.charAt(++i));
                            need(4);
                            buf[len++] = (byte) (0xf0 | (cp >> 18));
                            buf[len++] = (byte) (0x80 | ((cp >> 12) & 0x3f));
                            buf[len++] = (byte) (0x80 | ((cp >> 6) & 0x3f));
                            buf[len++] = (byte) (0x80 | (cp & 0x3f));
                        } else {
                            need(3);
                            buf[len++] = (byte) (0xe0 | (c >> 12));
                            buf[len++] = (byte) (0x80 | ((c >> 6) & 0x3f));
                            buf[len++] = (byte) (0x80 | (c & 0x3f));
                        }
                        break;
                }
            }
            ascii('"');
        }

        void value(Object v) throws Exception {
            if (v == null || v == JSONObject.NULL) { raw("null"); return; }
            if (v instanceof String s) { string(s); return; }
            if (v instanceof JSONObject o) {
                ascii('{');
                boolean first = true;
                Iterator<?> keys = o.keys();
                while (keys.hasNext()) {
                    String key = String.valueOf(keys.next());
                    if (!o.has(key)) continue;
                    Object val = o.opt(key);
                    if (val == null) continue;
                    if (!first) ascii(',');
                    first = false;
                    string(key); ascii(':'); value(val);
                }
                ascii('}');
                return;
            }
            if (v instanceof JSONArray a) {
                ascii('[');
                int n = a.length();
                for (int i = 0; i < n; i++) {
                    if (i > 0) ascii(',');
                    value(a.opt(i));
                }
                ascii(']');
                return;
            }
            if (v instanceof Number || v instanceof Boolean) { raw(String.valueOf(v)); return; }
            if (v instanceof Character) { string(String.valueOf(v)); return; }
            string(String.valueOf(v));
        }

        byte[] toByteArray() {
            byte[] out = new byte[len];
            System.arraycopy(buf, 0, out, 0, len);
            return out;
        }
    }
}

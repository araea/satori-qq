package com.satori.qq.core;

import com.satori.qq.Paths;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.concurrent.ThreadLocalRandom;
import org.json.JSONObject;

/** Durable idempotency ledger (24h) for message.create; falls back to memory in JVM tests. */
final class IdempotencyStore {
    private static final long TTL_MS = 24L * 3600 * 1000;
    private static final int CAPACITY = 128;
    private final LinkedHashMap<String, JSONObject> memory = new LinkedHashMap<>();

    synchronized JSONObject get(String key) {
        if (key == null || key.isEmpty()) return null;
        File file = fileFor(key);
        if (file != null) {
            try {
                if (file.isFile()) {
                    long age = System.currentTimeMillis() - file.lastModified();
                    if (age > TTL_MS) { file.delete(); return null; }
                    JSONObject wrapper = new JSONObject(readFile(file));
                    long at = wrapper.optLong("at", 0);
                    if (at > 0 && System.currentTimeMillis() - at > TTL_MS) { file.delete(); return null; }
                    JSONObject outcome = wrapper.optJSONObject("outcome");
                    if (outcome != null) return outcome;
                }
            } catch (Throwable ignore) {}
        }
        JSONObject cached = memory.get(key);
        if (cached == null) return null;
        if (System.currentTimeMillis() - cached.optLong("_at", 0) > TTL_MS) { memory.remove(key); return null; }
        return cached.optJSONObject("outcome");
    }

    synchronized void put(String key, JSONObject outcome) {
        if (key == null || key.isEmpty() || outcome == null) return;
        JSONObject wrapper = new JSONObject();
        try {
            wrapper.put("at", System.currentTimeMillis()).put("outcome", outcome);
        } catch (Exception ignore) { return; }
        File file = fileFor(key);
        if (file != null) {
            try {
                File dir = file.getParentFile();
                if (dir != null && (dir.isDirectory() || dir.mkdirs())) {
                    File tmp = new File(dir, "." + file.getName() + ".tmp-" + Math.abs(ThreadLocalRandom.current().nextInt()));
                    try (OutputStream out = new FileOutputStream(tmp)) {
                        out.write(wrapper.toString().getBytes(StandardCharsets.UTF_8));
                    }
                    if (!tmp.renameTo(file)) tmp.delete();
                }
            } catch (Throwable ignore) {}
        } else {
            try { wrapper.put("_at", wrapper.optLong("at", 0)); } catch (Exception ignore) {}
            memory.remove(key);
            memory.put(key, wrapper);
            while (memory.size() > CAPACITY) memory.remove(memory.keySet().iterator().next());
        }
    }

    private static File fileFor(String key) {
        try {
            File dir = Paths.of("idem");
            if (dir != null) return new File(dir, sha256Hex(key) + ".json");
        } catch (Throwable ignore) {}
        return null;
    }

    private static String readFile(File file) throws Exception {
        try (InputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (out.size() + n > 512 * 1024) throw new IllegalArgumentException("idem entry too large");
                out.write(buf, 0, n);
            }
            return out.toString("UTF-8");
        }
    }

    static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(64);
            for (byte b : digest) out.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
            return out.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }
}

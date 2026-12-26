package com.satori.qq.core;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Durable index behind {@code internal:red/<uin>/_tmp/...} links.
 *
 * <p>The old registry was an in-memory map capped at 4000 entries with a counter starting at 1 on
 * every QQ launch. Two failures followed: a restart made every previously published link 404
 * ("unregistered"), and after a restart a new upload reused an old link id and silently rebound it
 * to a different file. This index keeps stable collision-free ids in a bounded LRU map and journals
 * every upsert to TSV files (snapshot + append log, compacted periodically). Surviving a process
 * restart only needs page-cache flush (no fsync per message).</p>
 */
public final class ResourceIndex {
    static final int CAPACITY = 16_384;
    private static final int COMPACT_LINES = 24_576;
    private static final long COMPACT_BYTES = 8L * 1024 * 1024;
    private static final AtomicLong SEQ =
            new AtomicLong(ThreadLocalRandom.current().nextInt(1_000_000));

    private final File dir;
    private final File snapshotFile;
    private final File journalFile;
    private final LinkedHashMap<String, MsgStore.Resource> map = new LinkedHashMap<>();
    private BufferedWriter writer;
    private long journalLines;
    private long journalBytes;


    /** In-memory only when dir is null (unit tests); otherwise loaded from disk immediately. */
    public ResourceIndex(File dir) {
        this.dir = dir;
        this.snapshotFile = dir == null ? null : new File(dir, "res-idx.snp");
        this.journalFile = dir == null ? null : new File(dir, "res-idx.log");
        if (dir != null) {
            try {
                if (!dir.isDirectory()) dir.mkdirs();
            } catch (Throwable ignored) {}
            loadAll();
        }
    }

    private synchronized void loadAll() {
        readFileInto(snapshotFile);
        readFileInto(journalFile);
        trimLocked();
        try {
            openWriterLocked(true);
        } catch (Exception ignored) {}
    }

    private void readFileInto(File file) {
        if (file == null || !file.isFile()) return;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty()) continue;
                MsgStore.Resource r = decode(line);
                if (r != null && r.id != null) map.put(r.id, r);
            }
        } catch (Exception ignored) {}
    }

    private void openWriterLocked(boolean append) throws Exception {
        if (journalFile == null) return;
        if (writer != null) {
            try { writer.close(); } catch (Exception ignored) {}
            writer = null;
        }
        writer = new BufferedWriter(new OutputStreamWriter(
                new FileOutputStream(journalFile, append), StandardCharsets.UTF_8));
        journalBytes = append ? journalFile.length() : 0;
        if (!append) journalLines = 0;
    }

    private void appendLocked(String line) {
        if (journalFile == null) return;
        try {
            if (writer == null) openWriterLocked(true);
            byte[] b = line.getBytes(StandardCharsets.UTF_8);
            writer.write(line);
            writer.newLine();
            writer.flush();
            journalLines++;
            journalBytes += b.length + 1;
            if (journalLines >= COMPACT_LINES || journalBytes >= COMPACT_BYTES) compactLocked();
        } catch (Exception ignored) {
            try { openWriterLocked(true); } catch (Exception ignored2) {}
        }
    }

    private void trimLocked() {
        if (map.size() <= CAPACITY) return;
        List<Map.Entry<String, MsgStore.Resource>> entries = new ArrayList<>(map.entrySet());
        entries.sort(Comparator.comparingLong(e -> e.getValue().learnedAt));
        int drop = entries.size() - CAPACITY;
        for (int i = 0; i < drop; i++) map.remove(entries.get(i).getKey());
        // Rebuild in learnedAt order so FIFO eviction stays deterministic.
        List<Map.Entry<String, MsgStore.Resource>> kept = new ArrayList<>(map.entrySet());
        kept.sort(Comparator.comparingLong(e -> e.getValue().learnedAt));
        map.clear();
        for (Map.Entry<String, MsgStore.Resource> e : kept) map.put(e.getKey(), e.getValue());
    }

    private void compactLocked() {
        if (snapshotFile == null) return;
        try {
            trimLocked();
            File tmp = new File(dir, "res-idx.snp.tmp");
            try (BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(tmp), StandardCharsets.UTF_8))) {
                for (MsgStore.Resource r : map.values()) {
                    bw.write(encode(r));
                    bw.newLine();
                }
                bw.flush();
            }
            if (!tmp.renameTo(snapshotFile)) {
                try (FileInputStream in = new FileInputStream(tmp);
                     FileOutputStream out = new FileOutputStream(snapshotFile)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                tmp.delete();
            }
            if (writer != null) {
                try { writer.close(); } catch (Exception ignored) {}
                writer = null;
            }
            openWriterLocked(false);
        } catch (Exception ignored) {}
    }

    public String put(String type, String preferredId, String path, String url, String name, long size) {
        return put(type, preferredId, path, url, name, size, "", "", "", 0);
    }

    public String put(String type, String preferredId, String path, String url, String name, long size,
                      String mime, String sha256, String ownerLogin, long expiresAtMs) {
        synchronized (this) {
            String safeType = sanitizeType(type);
            String id = resolveId(safeType, preferredId, path, url);
            MsgStore.Resource r = map.get(id);
            if (r == null) {
                r = new MsgStore.Resource();
                r.id = id;
                map.put(id, r);
            }
            r.type = type == null || type.isEmpty() ? "file" : type;
            if (path != null && !path.isEmpty()) r.path = path;
            if (url != null && !url.isEmpty()) r.url = url;
            if (name != null && !name.isEmpty()) r.name = name;
            if (size > 0) r.size = size;
            if (mime != null && !mime.isEmpty()) r.mime = mime;
            if (sha256 != null && !sha256.isEmpty()) r.sha256 = sha256;
            if (ownerLogin != null && !ownerLogin.isEmpty()) r.ownerLogin = ownerLogin;
            if (expiresAtMs > 0) r.expiresAtMs = expiresAtMs;
            r.learnedAt = System.currentTimeMillis();
            trimLocked();
            appendLocked(encode(r));
            return id;
        }
    }

    /** Remove expired entries; returns the removed resources so the caller can delete owned files. */
    public synchronized List<MsgStore.Resource> expire(long now) {
        List<MsgStore.Resource> expired = new ArrayList<>();
        Iterator<Map.Entry<String, MsgStore.Resource>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            MsgStore.Resource r = it.next().getValue();
            if (r != null && r.expiresAtMs > 0 && r.expiresAtMs <= now) {
                expired.add(r);
                it.remove();
            }
        }
        if (!expired.isEmpty()) compactLocked();
        return expired;
    }

    public MsgStore.Resource get(String id) {
        if (id == null) return null;
        synchronized (this) {
            return map.get(id.trim());
        }
    }

    public void save(MsgStore.Resource r) {
        if (r == null || r.id == null) return;
        synchronized (this) {
            if (map.containsKey(r.id) || map.size() < CAPACITY) map.put(r.id, r);
            appendLocked(encode(r));
        }
    }

    public void attachContext(String id, int chatType, String peerUid,
                              long msgId, long elementId, long fileModelId) {
        if (id == null) return;
        synchronized (this) {
            MsgStore.Resource r = map.get(id.trim());
            if (r == null) return;
            r.chatType = chatType;
            r.peerUid = peerUid == null ? "" : peerUid;
            r.msgId = msgId;
            r.elementId = elementId;
            r.fileModelId = fileModelId;
            r.learnedAt = System.currentTimeMillis();
            appendLocked(encode(r));
        }
    }

    /** Account switch: previous account's resource handles must never resolve for the new account. */
    public void clear() {
        synchronized (this) {
            map.clear();
            compactLocked();
        }
    }

    /**
     * Local files that must survive the hourly temp janitor: uploaded files with no remote URL
     * (their only copy) plus anything learned in the last 12 hours. Bounded so disk stays capped.
     */
    public Set<String> protectedPaths() {
        synchronized (this) {
            Set<String> out = new HashSet<>();
            long now = System.currentTimeMillis();
            // expired entries are returned by expire(); never protect them forever.
            long recentCutoff = now - 12L * 3600L * 1000L;
            long budget = 512L * 1024 * 1024;
            List<MsgStore.Resource> newest = new ArrayList<>(map.values());
            newest.sort((a, b) -> Long.compare(b.learnedAt, a.learnedAt));
            int protectedUploads = 0;
            for (MsgStore.Resource r : newest) {
                if (r.path == null || r.path.isEmpty()) continue;
                boolean noUrl = r.url == null || r.url.isEmpty();
                File f = new File(r.path);
                if (!f.isFile()) continue;
                if (r.expiresAtMs > 0 && r.expiresAtMs <= now) continue;
                if (r.learnedAt >= recentCutoff || (noUrl && protectedUploads < 2048 && budget >= f.length())) {
                    out.add(f.getAbsolutePath());
                    if (noUrl) { protectedUploads++; budget -= Math.max(0, f.length()); }
                }
            }
            return out;
        }
    }

    private static String resolveId(String safeType, String preferredId, String path, String url) {
        if (MsgStore.jsonSafeResourceId(preferredId)) return preferredId.trim();
        String prefix = "satori-res:" + safeType + ":";
        if (preferredId != null && !preferredId.isEmpty()) {
            // Non-ASCII filenames (e.g. Chinese .gif names) become a stable ASCII content-hash id.
            String basis = preferredId + "|" + (url == null ? "" : url) + "|" + (path == null ? "" : path);
            return prefix + hexHash(basis);
        }
        long stamp = System.currentTimeMillis();
        long seq = SEQ.getAndIncrement();
        return prefix + Long.toString(stamp, 36) + "-" + Long.toString(seq, 36);
    }

    static String hexHash(String s) {
        long h1 = 0xcbf29ce484222325L;
        long h2 = 0x9e3779b97f4a7c15L;
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        for (byte value : b) {
            h1 ^= (value & 0xffL);
            h1 *= 0x100000001b3L;
            h2 = (h2 ^ (value & 0xffL)) * 0x9e3779b185ebca87L;
            h2 ^= h2 >>> 27;
        }
        return Long.toHexString(h1) + Long.toHexString(h2);
    }

    private static String sanitizeType(String type) {
        if (type == null || type.isEmpty()) return "file";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < type.length() && sb.length() < 16; i++) {
            char c = type.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) sb.append(c);
        }
        return sb.length() == 0 ? "file" : sb.toString();
    }

    static String esc(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '\t': sb.append("\\t"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                default: sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String[] splitEscaped(String line) {
        List<String> parts = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean slash = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (slash) {
                switch (c) {
                    case 't': cur.append('\t'); break;
                    case 'n': cur.append('\n'); break;
                    case 'r': cur.append('\r'); break;
                    default: cur.append(c);
                }
                slash = false;
            } else if (c == '\\') {
                slash = true;
            } else if (c == '\t') {
                parts.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        if (slash) cur.append('\\');
        parts.add(cur.toString());
        return parts.toArray(new String[0]);
    }

    static String encode(MsgStore.Resource r) {
        return String.join("\t",
                esc(r.id), esc(r.type), esc(r.path), esc(r.url), esc(r.name),
                Long.toString(r.size), Long.toString(r.learnedAt), Integer.toString(r.chatType),
                esc(r.peerUid), Long.toString(r.msgId), Long.toString(r.elementId), Long.toString(r.fileModelId),
                esc(r.mime), esc(r.sha256), esc(r.ownerLogin), Long.toString(r.expiresAtMs));
    }

    static MsgStore.Resource decode(String line) {
        String[] p = splitEscaped(line);
        if (p.length < 12 || p[0].isEmpty()) return null;
        MsgStore.Resource r = new MsgStore.Resource();
        r.id = p[0];
        r.type = p[1].isEmpty() ? "file" : p[1];
        r.path = p[2];
        r.url = p[3];
        r.name = p[4];
        r.size = parseLongSafe(p[5]);
        r.learnedAt = parseLongSafe(p[6]);
        r.chatType = (int) parseLongSafe(p[7]);
        r.peerUid = p[8];
        r.msgId = parseLongSafe(p[9]);
        r.elementId = parseLongSafe(p[10]);
        r.fileModelId = parseLongSafe(p[11]);
        if (p.length >= 16) {
            r.mime = p[12];
            r.sha256 = p[13];
            r.ownerLogin = p[14];
            r.expiresAtMs = parseLongSafe(p[15]);
        }
        return r;
    }

    private static long parseLongSafe(String s) {
        try { return Long.parseLong(s); } catch (Throwable t) { return 0; }
    }

}

package com.satori.qq.core;

import com.satori.qq.Paths;
import com.satori.qq.xp.Xp;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 痕迹自检：把「宿主自己也能看见的模块痕迹」列出来。
 *
 * <p>不隐藏任何东西，也不改写 {@code /proc}——那种做法本身就是一个更明显的钩子。这里只回答
 * 一个问题：QQ 在自己的进程与数据目录里，还能不能按 {@code satori} / {@code zygisk} /
 * {@code magisk} 这类名字扫到我们。扫描面是：</p>
 *
 * <ul>
 *   <li>{@code /proc/self/maps}：路径里带模块/注入框架名字的映射，以及 RWX 页数；</li>
 *   <li>{@code /proc/self/task/<tid>/comm}：线程名（模块线程一律用 JVM 池名）；</li>
 *   <li>{@code /proc/self/environ}：环境变量名/值；</li>
 *   <li>宿主的 {@code files/} 与 {@code files/.svc/}：落盘文件名；</li>
 *   <li>native 侧：自身 ELF 段是否收敛、最近的启动记录、hidden API 豁免清单。</li>
 * </ul>
 *
 * <p>{@code clean} 为 true 表示上面四处名字扫描都没有命中。Java 线程栈里出现模块类名是
 * 进程内实现方式决定的（任何在宿主进程里跑 Java 的模块都一样），单独列在
 * {@code threads.java_frames} 里，不参与 {@code clean} 判定。</p>
 */
final class Stealth {
    private static final String[] TOKENS = {
        "satori", "zygisk", "magisk", "lsposed", "xposed", "riru", "shamiko", "frida", "/data/adb",
    };
    private static final int MAX_FINDINGS = 12;
    private static final long CACHE_MS = 60_000;

    private static JSONObject cached;
    private static long cachedAtMs;

    private Stealth() {
    }

    /** 完整快照（5 秒缓存；healthz 与 internal/stealth 共用）。 */
    static synchronized JSONObject snapshot() throws Exception {
        final long now = System.currentTimeMillis();
        if (cached != null && now - cachedAtMs < CACHE_MS) return cached;
        JSONObject out = new JSONObject();
        try {
            JSONObject maps = maps();
            JSONObject threads = threads();
            JSONObject env = env();
            JSONObject files = files();
            JSONObject nativeInfo = nativeInfo();
            out.put("schema", 1);
            out.put("maps", maps);
            out.put("threads", threads);
            out.put("env", env);
            out.put("files", files);
            out.put("native", nativeInfo);
            out.put("tracer_pid", tracerPid());
            out.put("traced", out.optInt("tracer_pid", 0) > 0);
            out.put("clean", maps.optInt("findings", 0) == 0
                    && threads.optInt("findings", 0) == 0
                    && env.optInt("findings", 0) == 0
                    && files.optInt("findings", 0) == 0);
        } catch (Throwable t) {
            out.put("error", String.valueOf(t));
            out.put("clean", false);
        }
        cached = out;
        cachedAtMs = now;
        return out;
    }

    /** 给 /healthz 用的短摘要，不返回明细。 */
    static JSONObject summary() throws Exception {
        JSONObject s = snapshot();
        JSONObject out = new JSONObject();
        try {
            out.put("clean", s.optBoolean("clean", false));
            JSONObject maps = s.optJSONObject("maps");
            JSONObject threads = s.optJSONObject("threads");
            JSONObject files = s.optJSONObject("files");
            JSONObject env = s.optJSONObject("env");
            JSONObject nativeInfo = s.optJSONObject("native");
            out.put("maps_findings", maps == null ? -1 : maps.optInt("findings", -1));
            out.put("threads_findings", threads == null ? -1 : threads.optInt("findings", -1));
            out.put("files_findings", files == null ? -1 : files.optInt("findings", -1));
            out.put("env_findings", env == null ? -1 : env.optInt("findings", -1));
            out.put("rwx", maps == null ? -1 : maps.optInt("rwx", -1));
            out.put("java_frames", threads == null ? -1 : threads.optInt("java_frames", -1));
            JSONObject sealed = nativeInfo == null ? null : nativeInfo.optJSONObject("sealed");
            out.put("sealed", sealed == null ? 0 : sealed.optInt("sealed", 0));
            JSONArray hidden = nativeInfo == null ? null : nativeInfo.optJSONArray("hidden_api");
            out.put("hidden_api", hidden == null ? 0 : hidden.length());
        } catch (Throwable t) {
            out.put("error", String.valueOf(t));
        }
        return out;
    }

    // ------------------------------------------------------------------ maps

    private static JSONObject maps() throws Exception {
        JSONObject out = new JSONObject();
        JSONArray suspicious = new JSONArray();
        int entries = 0;
        int rwx = 0;
        int execAnon = 0;
        int findings = 0;
        for (String line : lines("/proc/self/maps")) {
            if (line.isEmpty()) continue;
            ++entries;
            String[] parts = line.split("\\s+", 6);
            String perms = parts.length > 1 ? parts[1] : "";
            String path = parts.length > 5 ? parts[5] : "";
            boolean writable = perms.contains("w");
            boolean executable = perms.contains("x");
            if (writable && executable) ++rwx;
            if (executable && path.isEmpty()) ++execAnon;
            if (!containsToken(path)) continue;
            if (findings < MAX_FINDINGS) suspicious.put(line.trim());
            ++findings;
        }
        out.put("entries", entries);
        out.put("rwx", rwx);
        out.put("exec_anon", execAnon);
        out.put("suspicious", suspicious);
        out.put("findings", findings);
        return out;
    }

    // ------------------------------------------------------------------ threads

    private static JSONObject threads() throws Exception {
        JSONObject out = new JSONObject();
        JSONArray suspicious = new JSONArray();
        int count = 0;
        int findings = 0;
        String[] tids = new File("/proc/self/task").list();
        if (tids != null) {
            for (String tid : tids) {
                String name = readText("/proc/self/task/" + tid + "/comm", 96).trim();
                if (name.isEmpty()) continue;
                ++count;
                if (!containsToken(name)) continue;
                if (findings < MAX_FINDINGS) suspicious.put("tid " + tid + " " + name);
                ++findings;
            }
        }
        out.put("count", count);
        out.put("suspicious", suspicious);
        out.put("findings", findings);

        // 进程内 Java 实现无法避免自己的类名出现在别人线程的栈里；列出来，供判断检测器
        // 是否可能在采样时刚好抓到。
        JSONArray frames = new JSONArray();
        int moduleThreads = 0;
        try {
            for (Map.Entry<Thread, StackTraceElement[]> entry : Thread.getAllStackTraces().entrySet()) {
                if (entry.getKey() == Thread.currentThread()) continue;
                boolean hit = false;
                for (StackTraceElement element : entry.getValue()) {
                    String cls = element.getClassName();
                    if (cls.startsWith("com.satori.")) {
                        if (frames.length() < 6) {
                            frames.put(entry.getKey().getName() + " -> " + cls + "." + element.getMethodName());
                        }
                        hit = true;
                        break;
                    }
                }
                if (hit) ++moduleThreads;
            }
        } catch (Throwable ignore) {
            // SecurityException 或别的运行时限制：当成没有可报告的内容。
        }
        out.put("java_frames", moduleThreads);
        out.put("java_frame_samples", frames);
        return out;
    }

    // ------------------------------------------------------------------ env

    private static JSONObject env() throws Exception {
        JSONObject out = new JSONObject();
        JSONArray suspicious = new JSONArray();
        int count = 0;
        int findings = 0;
        byte[] raw = readBytes("/proc/self/environ", 65536);
        if (raw != null) {
            int start = 0;
            for (int i = 0; i <= raw.length; ++i) {
                if (i != raw.length && raw[i] != 0) continue;
                if (i > start) {
                    String entry = new String(raw, start, i - start, StandardCharsets.UTF_8);
                    ++count;
                    if (containsToken(entry)) {
                        int eq = entry.indexOf('=');
                        String name = eq > 0 ? entry.substring(0, eq) : entry;
                        if (findings < MAX_FINDINGS) suspicious.put(name.length() > 100 ? name.substring(0, 100) : name);
                        ++findings;
                    }
                }
                start = i + 1;
            }
        }
        out.put("count", count);
        out.put("suspicious", suspicious);
        out.put("findings", findings);
        return out;
    }

    // ------------------------------------------------------------------ files

    private static JSONObject files() throws Exception {
        JSONObject out = new JSONObject();
        JSONArray suspicious = new JSONArray();
        int findings = 0;
        File data = Paths.dir().getParentFile(); // .../files
        findings += scan(data, suspicious, findings);
        findings += scan(Paths.dir(), suspicious, findings);
        out.put("store", Paths.dir().getAbsolutePath());
        out.put("suspicious", suspicious);
        out.put("findings", findings);
        return out;
    }

    private static int scan(File dir, JSONArray suspicious, int already) throws Exception {
        if (dir == null) return 0;
        String[] names = dir.list();
        if (names == null) return 0;
        int findings = 0;
        for (String name : names) {
            if (!containsToken(name)) continue;
            if (already + findings < MAX_FINDINGS) {
                suspicious.put(new File(dir, name).getAbsolutePath());
            }
            ++findings;
        }
        return findings;
    }

    // ------------------------------------------------------------------ native / proc

    private static JSONObject nativeInfo() throws Exception {
        JSONObject out = Xp.stealthInfo();
        try {
            // native 侧给的是逗号分隔的字符串；这里换成数组，客户端不用再切一次。
            String hidden = out.optString("hidden_api", "");
            JSONArray list = new JSONArray();
            if (!hidden.isEmpty()) {
                for (String part : hidden.split(",")) {
                    if (!part.isEmpty()) list.put(part);
                }
            }
            out.put("hidden_api", list);
        } catch (Throwable t) {
            try {
                out.put("hidden_api", new JSONArray());
            } catch (Throwable ignore) {
                // ignore
            }
        }
        return out;
    }

    private static int tracerPid() {
        String status = readText("/proc/self/status", 8192);
        for (String line : status.split("\n")) {
            if (!line.startsWith("TracerPid:")) continue;
            try {
                return Integer.parseInt(line.substring("TracerPid:".length()).trim());
            } catch (Throwable ignore) {
                return -1;
            }
        }
        return -1;
    }

    // ------------------------------------------------------------------ io

    private static List<String> lines(String path) throws Exception {
        List<String> out = new ArrayList<>();
        String text = readText(path, 8 * 1024 * 1024);
        if (text.isEmpty()) return out;
        for (String line : text.split("\n")) {
            if (!line.isEmpty()) out.add(line);
        }
        return out;
    }

    private static String readText(String path, int max) {
        byte[] bytes = readBytes(path, max);
        return bytes == null ? "" : new String(bytes, StandardCharsets.UTF_8);
    }

    private static byte[] readBytes(String path, int max) {
        try (FileInputStream in = new FileInputStream(path)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while (out.size() < max && (n = in.read(buffer)) > 0) {
                out.write(buffer, 0, Math.min(n, max - out.size()));
            }
            return out.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean containsToken(String text) {
        if (text == null || text.isEmpty()) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        for (String token : TOKENS) {
            if (lower.contains(token)) return true;
        }
        return false;
    }
}

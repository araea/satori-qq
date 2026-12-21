package com.satori.qq.core;

import com.satori.qq.L;
import com.satori.qq.Paths;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 记住上一次跑在哪个 QQ 版本上。QQ 升级后第一次自检就能说出「从哪版升到哪版、断了哪几处」，
 * 不必等哪个动作超时了才发现。
 *
 * <p>记录在模块数据目录的 {@code qq-version.json}：{@code version}（当前）、{@code previous}、
 * {@code changed_at}，以及升级后第一次自检的结论。healthz 在升级后 7 天内带出 {@code qq_upgrade}。
 */
final class QqUpgrade {
    private static final String FILE = "qq-version.json";
    private static final long SHOW_MS = 7L * 24 * 3600 * 1000;

    private final File store;
    private volatile JSONObject state;

    QqUpgrade() {
        this(Paths.of(FILE));
    }

    QqUpgrade(File store) {
        this.store = store;
        this.state = load();
    }

    /** 同名不同构建也算升级。旧记录没有构建号，首次补全时不虚报一次升级。 */
    synchronized void observe(String version, long code, JSONObject compat) {
        if (version == null || version.isEmpty() || compat == null || compat.has("error")) return;
        JSONObject old = state;
        String known = old.optString("version", "");
        long before = old.optLong("code", 0);
        boolean changed = !version.equals(known) || (code > 0 && before > 0 && code != before);
        if (!changed && code <= 0) code = before;
        try {
            JSONArray missing = compat.optJSONArray("missing");
            if (missing == null) missing = new JSONArray();
            if (!changed && code == before
                    && old.optBoolean("compat_ok") == compat.optBoolean("ok")
                    && old.optInt("compat_passed") == compat.optInt("passed")
                    && old.optInt("compat_total") == compat.optInt("total")
                    && missing.toString().equals(old.optString("missing"))) return;

            // recent() 可能正读旧快照。构造完整的新快照后再替换，保留首次检测到升级的时间。
            JSONObject next = new JSONObject()
                    .put("version", version).put("code", code)
                    .put("previous", changed ? known : old.optString("previous"))
                    .put("previous_code", changed ? before : old.optLong("previous_code"))
                    .put("changed_at", changed ? System.currentTimeMillis() : old.optLong("changed_at"))
                    .put("compat_ok", compat.optBoolean("ok"))
                    .put("compat_passed", compat.optInt("passed"))
                    .put("compat_total", compat.optInt("total"))
                    .put("missing", missing);
            save(next);
            state = next;
            if (changed && !known.isEmpty()) {
                L.i("QQ 版本 " + known + " (" + before + ") → " + version + " (" + code + ")，内核接口面 "
                        + compat.optInt("passed") + "/" + compat.optInt("total"));
            }
        } catch (Throwable t) {
            L.e("qq-version record", t);
        }
    }

    /** 升级后 7 天内给 healthz 的一段；首次安装（没有 previous）与过了期都返回 null。 */
    JSONObject recent() {
        JSONObject s = state;
        if (s.optString("previous", "").isEmpty()) return null;
        if (System.currentTimeMillis() - s.optLong("changed_at", 0) > SHOW_MS) return null;
        try {
            JSONArray missing = s.optJSONArray("missing");
            return new JSONObject().put("from", s.optString("previous")).put("to", s.optString("version"))
                    .put("from_code", s.optLong("previous_code")).put("to_code", s.optLong("code"))
                    .put("at", s.optLong("changed_at")).put("compat_ok", s.optBoolean("compat_ok"))
                    .put("missing", missing == null ? 0 : missing.length());
        } catch (Exception e) {
            return null;
        }
    }

    private JSONObject load() {
        try {
            if (store != null && store.isFile()) {
                return new JSONObject(new String(Files.readAllBytes(store.toPath()), StandardCharsets.UTF_8));
            }
        } catch (Throwable t) {
            L.e("qq-version load", t);
        }
        return new JSONObject();
    }

    private void save(JSONObject s) throws Exception {
        if (store == null) return;
        File parent = store.getParentFile();
        if (parent != null) parent.mkdirs();
        File tmp = new File(store.getPath() + ".tmp");
        Files.write(tmp.toPath(), s.toString().getBytes(StandardCharsets.UTF_8));
        if (!tmp.renameTo(store)) throw new IllegalStateException("rename failed");
    }
}

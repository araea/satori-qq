package com.satori.qq.core;

import java.io.File;
import java.nio.file.Files;
import org.json.JSONArray;
import org.json.JSONObject;

public final class QqUpgradeTest {
    public static void main(String[] args) throws Exception {
        File file = File.createTempFile("qq-version", ".json");
        try {
            Files.writeString(file.toPath(), "{\"version\":\"9.5.0\"}");
            QqUpgrade record = new QqUpgrade(file);
            JSONObject ok = new JSONObject().put("ok", true).put("passed", 266).put("total", 266);
            record.observe("9.5.0", 17388, ok);
            check(record.recent() == null, "legacy record is backfilled silently");
            record = new QqUpgrade(file);
            record.observe("9.5.0", 17430, ok);
            JSONObject change = record.recent();
            check(change.getLong("from_code") == 17388 && change.getLong("to_code") == 17430, "same-name upgrade");
            record.observe("9.5.0", 0, new JSONObject().put("missing", new JSONArray().put("field")));
            JSONObject refreshed = new QqUpgrade(file).recent();
            check(refreshed.getLong("at") == change.getLong("at") && refreshed.getLong("to_code") == 17430,
                    "unknown code cannot erase upgrade");
            check(!refreshed.getBoolean("compat_ok") && refreshed.getInt("missing") == 1, "refresh result");
            record.observe("9.5.1", 17500, new JSONObject().put("error", "transient"));
            check(record.recent().getLong("to_code") == 17430, "failed audit skipped");
            record.observe("9.5.5", 17558, ok);
            check(record.recent().getString("from").equals("9.5.0") && record.recent().getLong("from_code") == 17430,
                    "regular upgrade");
            JSONObject saved = new QqUpgrade(file).recent();
            check(saved.getString("to").equals("9.5.5") && saved.getLong("to_code") == 17558
                    && saved.getBoolean("compat_ok") && saved.getInt("missing") == 0, "new build after restart");
        } finally {
            Files.deleteIfExists(file.toPath());
        }
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
    }
}

package com.satori.qq.core;

import org.json.JSONArray;
import org.json.JSONObject;

/** 历史页的纯文本兜底不得覆盖已有消息段（0.64.0 混排消息只剩文字的回退）。 */
public final class HistoryItemTest {
    static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Exception {
        JSONObject mixed = new JSONObject();
        JSONArray segs = new JSONArray()
                .put(new JSONObject().put("type", "text").put("data", new JSONObject().put("text", "T2")))
                .put(new JSONObject().put("type", "image").put("data", new JSONObject().put("file", "42e8.image")));
        mixed.put("message", segs).put("raw_message", "T2[CQ:image,file=42e8.image]");
        History.mergePlainText(mixed, "T2");
        check(mixed.getJSONArray("message").length() == 2, "mixed segments kept");
        JSONObject kept = mixed.getJSONArray("message").getJSONObject(1);
        check("image".equals(kept.getString("type")), "image segment kept");
        check(mixed.getString("raw_message").contains("[CQ:image"), "raw CQ kept");

        JSONObject empty = new JSONObject().put("raw_message", "").put("message", new JSONArray());
        History.mergePlainText(empty, "plain text");
        check(empty.getString("raw_message").equals("plain text"), "raw fallback");
        check(empty.getJSONArray("message").length() == 1, "message fallback");

        JSONObject noSegs = new JSONObject();
        History.mergePlainText(noSegs, "only text");
        check(noSegs.getJSONArray("message").length() == 1, "missing message filled");

        History.mergePlainText(noSegs, null);
        check(noSegs.getJSONArray("message").length() == 1, "null text ignored");
    }
}

package com.satori.qq.qq;

import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Compat 的匹配逻辑。真机上的类来自 QQ 的 ClassLoader，这里用等价的本地形状验证判定口径：
 * 服务返回值、重载的参数类型与顺序、继承的字段以及回调的实际载荷均要匹配。
 */
public final class CompatTest {
    interface Callback {
        void onResult(int code, String msg);
    }

    interface PayloadCallback {
        void onResult(List<String> rows);
    }

    interface ExtraArgsCallback {
        void onResult(int code, String msg, List<String> rows, boolean done);
    }

    interface NotACallback {
        void handle(int code, String msg);
    }

    interface ReorderedCallback {
        void onResult(String msg, int code);
    }

    interface WrongPayload {
        void onResult(int code);
    }

    interface Session {
        Derived getGroupService();
    }

    static class Base {
        public long groupCode;
        void baseOnly(int a, int b) {}
        public void byId(long group, String id) {}
    }

    static class Derived extends Base {
        void open(int a, int b, int c) {}
        void open(int a) {}
    }

    public static void main(String[] args) {
        check(Compat.hasMethod(Derived.class, "open", 3), "3 参方法");
        check(Compat.hasMethod(Derived.class, "open", 1), "重载按个数区分");
        check(!Compat.hasMethod(Derived.class, "open", 2), "没有 2 参重载");
        check(Compat.hasMethod(Derived.class, "baseOnly", 2), "父类方法也算");
        Ref ref = new Ref(CompatTest.class.getClassLoader());
        check(Compat.hasService(Session.class, "getGroupService", Base.class), "服务子类");
        check(!Compat.hasService(Session.class, "getGroupService", List.class), "同名方法返回了别的服务");
        check(!Compat.hasService(Session.class, "missing", Base.class), "缺少服务入口");
        check(Compat.hasSignature(ref, Derived.class, new String[]{"Derived", "byId", "long", "String"}),
                "继承服务方法");
        check(!Compat.hasSignature(ref, Derived.class, new String[]{"Derived", "byId", "String", "long"}),
                "同名同参数数目，顺序错误");
        check(!Compat.hasSignature(ref, Derived.class, new String[]{"Derived", "byId", "int", "String"}),
                "宽度改变");
        check(!Compat.hasSignature(ref, Derived.class, new String[]{"Derived", "byId", "long", "IMissingCallback"}),
                "参数类型不存在");

        check(Compat.hasField(Derived.class, "groupCode"), "父类字段也算");
        check(!Compat.hasField(Derived.class, "missingField"), "不存在的字段");

        check(Compat.hasCallback(Callback.class, 2, true), "(int, String) 形状");
        check(!Compat.hasCallback(Callback.class, 3, true), "只有 2 个参数，不到 3");
        check(Compat.hasCallback(PayloadCallback.class, 1, false), "纯载荷形状");
        check(!Compat.hasCallback(PayloadCallback.class, 2, false), "纯载荷不是 2 参");
        // 内核回调常多带参数：只要求「至少」时应当命中。
        check(Compat.hasCallback(ExtraArgsCallback.class, 2, true), "4 参回调满足 >=2");
        check(!Compat.hasCallback(ExtraArgsCallback.class, 2, false), "精确 2 参不命中 4 参回调");
        check(!Compat.hasCallback(NotACallback.class, 2, true), "非 on* 不算回调");
        check(!Compat.hasCallback(ReorderedCallback.class, 2, true), "回调的 code 和 msg 不能互换");
        check(!Compat.hasCallback(WrongPayload.class, 1, false), "纯载荷回调不能只回状态码");

        // 隔离其他测试提供的 mqq.app.Foreground 桩，失败时每个检查分组都要计入总数。
        try {
            JSONObject audit = Compat.audit(new Ref(new ClassLoader(null) {}), "9.5.5");
            check(!audit.getBoolean("ok") && audit.getJSONArray("missing").length() > 0, "缺失均可见");
            int total = 0;
            for (String name : List.of("types", "services", "structs", "callbacks", "qq_side", "methods",
                    "lifecycle", "pskey")) total += audit.getJSONObject(name).getInt("total");
            eq(audit.getInt("total"), total, "自检总数");
            eq(audit.getInt("passed"), 0, "空环境通过项");
        } catch (Exception e) {
            throw new AssertionError(e);
        }

        // 观测表：同 label 累加，三种结果分开计。
        Compat.observe("unit-test-label", "ok");
        Compat.observe("unit-test-label", "timeout");
        Compat.observe("unit-test-label", "failed");
        Compat.observe("unit-test-label", "ok");
        try {
            boolean seen = false;
            JSONArray rows = Compat.observed().getJSONArray("calls");
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.getJSONObject(i);
                if (!"unit-test-label".equals(row.optString("label"))) continue;
                seen = true;
                eq(row.optLong("ok"), 2L, "ok 计数");
                eq(row.optLong("timeout"), 1L, "timeout 计数");
                eq(row.optLong("failed"), 1L, "failed 计数");
            }
            check(seen, "观测表里有刚写进去的 label");
        } catch (Exception e) {
            throw new AssertionError("observed(): " + e);
        }

        // 空 label 也不该抛。
        Compat.observe("", "ok");
        check(true, "空 label 不抛");
        System.out.println("CompatTest OK");
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
    }

    private static void eq(long actual, long wanted, String label) {
        if (actual != wanted) throw new AssertionError(label + ": " + actual + " != " + wanted);
    }

    private CompatTest() {}
}

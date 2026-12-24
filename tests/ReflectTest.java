package com.satori.qq;

import com.satori.qq.xp.Reflect;

/** Reflect 的实参类型推断：Class 实参必须按 Class 类型去匹配形参，不能当成类型提示。 */
public final class ReflectTest {

    /** 模拟 QQ 的 IKernelLoginService.getLoginService()：接口上的静态入口。 */
    private interface StaticEntry {
        static String getLoginService() { return "login"; }
    }

    private static final class Target {
        public String pick(Class<?> type, String tag) { return type.getName() + ":" + tag; }
        public String one(Class<?> type) { return type.getName(); }
        public int boxed(int v) { return v; }
        public String peekAppRuntime() { return "runtime"; }
        public void broken() { throw new IllegalStateException("host failed"); }
    }

    public static void main(String[] args) {
        Target t = new Target();
        String got = (String) Reflect.callMethod(t, "pick", String.class, "x");
        check("java.lang.String:x".equals(got), "Class 实参按 Class 形参匹配: " + got);
        String one = (String) Reflect.callMethod(t, "one", Integer.class);
        check("java.lang.Integer".equals(one), "单参重载: " + one);
        Integer boxed = (Integer) Reflect.callMethod(t, "boxed", 7);
        check(boxed == 7, "装箱值按原始类型匹配: " + boxed);
        String login = (String) Reflect.callStaticMethod(StaticEntry.class, "getLoginService");
        check("login".equals(login), "接口静态方法可解析: " + login);
        check("runtime".equals(Reflect.callOptionalMethod0(t, "peekAppRuntime")), "真实宿主");
        Object proxy = new Object();
        check(Reflect.callOptionalMethod0(proxy, "peekAppRuntime") == null, "代理没有可选方法");
        check(Reflect.mismatches().isEmpty(), "可选探测不污染签名错误");
        try {
            Reflect.callOptionalMethod0(t, "broken");
            throw new AssertionError("吞掉了宿主异常");
        } catch (IllegalStateException expected) {
            check("host failed".equals(expected.getMessage()), "异常原样传回");
        }
        try {
            Reflect.callMethod0(proxy, "peekAppRuntime");
            throw new AssertionError("缺少必需方法");
        } catch (NoSuchMethodError expected) {
            check(Reflect.mismatches().size() == 1, "必需调用继续记录签名错误");
        }
        System.out.println("   ok   ReflectTest");
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }
}

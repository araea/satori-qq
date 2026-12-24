package com.satori.qq.qq;

import java.lang.reflect.Proxy;
import java.util.Arrays;
import org.json.JSONObject;

/** Android ART + 真实 APK 接口。只构造本地模拟服务，不启动 QQ 或调用它的网络服务。 */
public final class CompatDevice {
    private static final String NS = "com.tencent.qqnt.kernel.nativeinterface.";

    public static void main(String[] args) {
        try {
            run(args[0]);
        } catch (Throwable failure) {
            failure.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static void run(String apk) throws Exception {
        ClassLoader loader = CompatDevice.class.getClassLoader();
        Ref ref = new Ref(loader);
        long[] times = new long[41];
        for (int i = -5; i < times.length; i++) {
            long start = System.nanoTime();
            JSONObject report = Compat.audit(ref, apk);
            long ns = System.nanoTime() - start;
            if (i == -5) System.out.println(report + " cold_ms=" + ns / 1e6);
            if (!report.getBoolean("ok")) throw new AssertionError(report.getJSONArray("missing"));
            if (i >= 0) times[i] = ns;
        }
        Arrays.sort(times);
        System.out.println("audit n=41 p50_ms=" + times[20] / 1e6 + " p95_ms=" + times[38] / 1e6);
        checkGroupJoin(loader);
    }

    // 用 QQ 自己声明的接口约束参数类型。若调用方传错回调，反射找不到方法，根本到不了模拟服务。
    private static void checkGroupJoin(ClassLoader loader) throws Exception {
        QQClient qq = new QQClient(loader, false);
        Ref ref = qq.ref;
        Object service = Proxy.newProxyInstance(loader, new Class<?>[]{ref.cls(NS + "IKernelGroupService")},
                (proxy, method, args) -> {
                    if (!method.getName().equals("reqToJoinGroup")) throw new AssertionError(method);
                    if (ref.getLong(args[0], "groupCode") != 123L
                            || !"probe".equals(ref.get(args[0], "applyMsg"))) throw new AssertionError("join request");
                    ref.call(args[1], "onResult", 17, "simulated");
                    return null;
                });
        Object session = Proxy.newProxyInstance(loader, new Class<?>[]{ref.cls(NS + "IQQNTWrapperSession")},
                (proxy, method, args) -> {
                    if (!method.getName().equals("getGroupService")) throw new AssertionError(method);
                    return service;
                });
        ref.set(qq, "session", session);
        JSONObject params = new JSONObject().put("guild_id", "123").put("apply_msg", "probe");
        ExtraSvc.Result r = (ExtraSvc.Result) ExtraSvc.find("group_join").fn.run(qq.extra(), params);
        if (r.code != 17 || !"simulated".equals(r.msg)) throw new AssertionError(r.describe());
        System.out.println("group_join simulated callback OK");
    }

    private CompatDevice() {}
}

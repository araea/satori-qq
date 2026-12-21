package com.satori.qq.xp;

import org.json.JSONObject;

/**
 * 本进程的运行环境：宿主（QQ）的 classloader，以及到 native 侧那几个 JNI 入口。
 *
 * <p>0.23.0 起模块不再带 ART hook 引擎，这里也就没有「hook 运行时」这回事了：native 只暴露
 * 一个能力——把 QQNT 的 {@code native_onSendSSOReply} 换成自己的实现（纯 {@code RegisterNatives}，
 * 不改 ArtMethod）。
 *
 * <p>状态是每进程一份：内嵌在 .so 里的 dex 由 native 在注入时各自加载，native 侧在建好
 * 这个类之后自己 {@code RegisterNatives}。
 */
public final class Xp {

    private static volatile ClassLoader hostLoader;
    private static volatile String processName;
    private static volatile boolean ready;

    private Xp() {}

    /** 由 {@code Boot} 在拿到 QQ 的 Application 之后调用一次。 */
    public static void attach(ClassLoader host, String process) {
        hostLoader = host;
        processName = process;
        ready = true;
    }

    /** 框架不在场时（模块自己的 UI 进程）为 false。 */
    public static boolean attached() {
        return ready;
    }

    /** 宿主 classloader：查 QQ 的混淆类时用它。 */
    public static ClassLoader host() {
        return hostLoader;
    }

    public static String process() {
        return processName;
    }

    // 注意：这里没有 System.loadLibrary。模块的 .so 是 Zygisk Next 从模块目录直接加载的，
    // 不在应用的库搜索路径里；native 侧在建好这个类之后自己 RegisterNatives。

    /**
     * 把 QQNT 的 {@code IQQNTWrapperSession$CppProxy.native_onSendSSOReply} 换成模块自己的实现，
     * 之后每条 SSO 回包都会先交给 {@code PacketSvc.onNativeSsoReply}。幂等。
     *
     * @param loader 模块自己的 classloader（{@code PacketSvc.class.getClassLoader()}），用来找
     *               模块自己的回调类。
     * @param qqLoader QQ 真正的 classloader（{@code Ref.cl}）；RFix/Tinker 机型上它可能是子加载器，
     *                 必须用它与运行时同一份 {@code IQQNTWrapperSession$CppProxy} 才能换上原生入口。
     * @return 装上返回 true；QQ 那边接口变了/取不到原函数指针时返回 false（裸 SSO 相关的功能
     *         —— 合并转发、部分群管理 —— 会报不可用，其余照常）。
     */
    public static native boolean nativeInstallSsoHook(ClassLoader loader, ClassLoader qqLoader);

    /**
     * native 侧对这次 SSO 回包替换的说明：装上了会写 {@code installed slot=N orig=... in xxx.so}，
     * 失败写失败原因。healthz 用它，不用翻 logcat。
     */
    public static native String nativeSsoHookInfo();

    /** healthz 用：拿不到 native 说明（模块自己的进程里没注册）时给个短串。 */
    public static String ssoHookInfo() {
        try {
            String s = nativeSsoHookInfo();
            return s == null ? "unknown" : s;
        } catch (Throwable t) {
            return "unavailable";
        }
    }

    /**
     * native 侧的痕迹自检：自身 ELF 段收敛、最近的启动记录（内存环）、hidden API 豁免清单。
     * 解析失败或模块自己的进程里没注册时返回带 {@code error} 的对象。
     */
    public static JSONObject stealthInfo() {
        JSONObject out = new JSONObject();
        try {
            String text = nativeStealthInfo();
            if (text != null && !text.isEmpty()) return new JSONObject(text);
            out.put("error", "unavailable");
        } catch (Throwable t) {
            try {
                out.put("error", String.valueOf(t));
            } catch (Throwable ignore) {
                // ignore
            }
        }
        return out;
    }

    /** native 侧读出的 hidden API 豁免清单；空串表示没有（正常）。 */
    public static String hiddenApiExemptions() {
        try {
            String s = nativeHiddenApiExemptions();
            return s == null ? "" : s;
        } catch (Throwable t) {
            return "";
        }
    }

    public static native String nativeStealthInfo();

    public static native String nativeHiddenApiExemptions();
}

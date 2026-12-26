package com.satori.qq;

import android.app.Application;
import com.satori.qq.core.MsgStore;
import com.satori.qq.core.SatoriHub;
import com.satori.qq.qq.EnvProbe;
import com.satori.qq.qq.Keepalive;
import com.satori.qq.qq.QQClient;
import com.satori.qq.xp.Xp;

/**
 * 桥接入口（0.22.0 起由 {@link Boot} 从 Zygisk 注入路径调进来，不再由 libxposed 框架回调）。
 *
 * <p>每个 QQ 进程都会走到这里：主进程起 Satori 桥接，其余进程（:MSF 等）什么都不做——
 * 需要内核会话与回包钩子的只有主进程。
 */
public final class Main {

    private static final String QQ_PKG = "com.tencent.mobileqq";
    private static volatile boolean started = false;

    private Main() {}

    /**
     * QQ 的 Application 建好之后调用一次。
     *
     * @param host    QQ 的 classloader（查它的混淆类要用）
     * @param process 进程名，主进程就是包名本身
     * @param config  模块目录里 config.json 的原文（native 读出）；没有时为 null
     */
    public static void onHostReady(ClassLoader host, String process, String config, Application app) {
        if (started) return;
        started = true;

        boolean mainProcess = QQ_PKG.equals(process);
        try {
            if (!mainProcess) {
                L.i("bridge skipped in process " + process);
                return;
            }
            try {
                Paths.ensure();
                Stage.set("boot");
            } catch (Throwable ignore) {}
            Cfg cfg = Cfg.load(config);
            L.configure(cfg.verboseLogs);
            // 痕迹层：旧开关先搬进 files/.svc，再删掉 files/ 下所有带模块名的旧条目。
            // 清理失败绝不能挡住桥接启动：它是收尾工作，不是前置条件。
            try {
                Paths.prepare();
            } catch (Throwable t) {
                L.e("footprint cleanup failed", t);
            }
            if (!Xp.attached()) {
                L.e("hook runtime not attached in " + process, null);
                return;
            }

            EnvProbe.hold(host);
            Keepalive.setEnabled(cfg.enabled);
            L.i("bridge loading in process " + process);
            MsgStore store = new MsgStore(Paths.dir());
            QQClient qq = new QQClient(host, true, app);
            SatoriHub hub = new SatoriHub(cfg, qq, store);
            hub.start();
            Stage.set("started");
            // Optional bookkeeping must never stand between QQ startup and the listener.
            Thread activity = new Thread(() -> {
                try { qq.installActivityState(); } catch (Throwable t) { L.e("activity state init", t); }
            }, "pool-4-thread-5");
            activity.setDaemon(true);
            activity.start();
            qq.installHooks();
            L.i("bridge initialization scheduled");
        } catch (Throwable t) {
            L.e("bridge failed to start", t);
            Stage.set("failed:" + t.getClass().getSimpleName());
        }
    }
}

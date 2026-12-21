package com.satori.qq;

import android.os.Process;
import java.io.File;
import java.io.FileOutputStream;

/**
 * 启动阶段的最小落盘标记（{@code files/.svc/stage}）。
 *
 * <p>端口没有响应时，管理页拿不到 {@code /healthz}，也就看不到内核日志的环形缓冲。这里只记
 * 「当前 pid 走到了哪一步」，没有账号、令牌或消息内容，文件名也不带模块名；管理页用它一眼分清
 * 「模块没注入」「桥接没启动」「端口绑定失败」还是「服务在跑但健康检查地址不对」。
 */
public final class Stage {
    private Stage() {}

    public static void set(String step) {
        try {
            String clean = step == null ? "" : step.replace('\r', ' ').replace('\n', ' ').trim();
            if (clean.length() > 180) clean = clean.substring(0, 180);
            String text = "pid=" + Process.myPid() + " step=" + clean + "\n";
            byte[] bytes = text.getBytes("UTF-8");
            File tmp = Paths.of(".stage.tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(bytes);
            }
            if (!tmp.renameTo(Paths.of("stage"))) {
                try (FileOutputStream out = new FileOutputStream(Paths.of("stage"))) {
                    out.write(bytes);
                }
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        } catch (Throwable ignore) {
            // Diagnostics must never affect startup.
        }
    }
}

package com.satori.qq.qq;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.PowerManager;
import com.satori.qq.L;

/**
 * 知弦自动持有的 CPU / Wi-Fi 唤醒锁。
 *
 * <p>进程活着不等于 CPU 醒着：设备进 Doze 之后 QQ 的进程照样会被停掉，足以让 Satori 的
 * websocket 卡住几分钟；QQ 内核在 {@code sendMsg} 期间还会内联上传媒体，息屏后停掉的 CPU
 * 与无线电会让上传超时（"rich media transfer failed"），而纯文字仍能走已经建立的 MSF 连接。
 * 所以只要模块开启、服务在运行，这里就自动持有一把 {@code PARTIAL_WAKE_LOCK} 和一把
 * best-effort 的高性能 Wi-Fi 锁；模块关闭时一起释放。没有通知按钮、没有手动开关——与知言
 * （satori-wx）的行为一致。
 *
 * <p>它跑在 QQ 进程里、用 QQ 的身份，所以不需要模块自己的权限（QQ 已经持有
 * {@code WAKE_LOCK}）。锁的 tag 取宿主风格的 {@code svc:hold}，不带模块名：这个 tag 在
 * {@code dumpsys power} 里看得到。
 *
 * <p>The Wi-Fi lock asks for {@code WIFI_MODE_FULL_HIGH_PERF} on every API level, deprecation
 * notwithstanding: it is the only mode {@code WifiLockManager} ever maps to "power save off" with
 * the screen off, whereas {@code WIFI_MODE_FULL_LOW_LATENCY} is activated only while the screen is
 * on and the holder is foreground. Be clear about what this buys, though — Android 14+ remaps a
 * high-perf request to low latency (config_wifiHighPerfLockDeprecated), so on a current ROM the
 * lock alone does <em>not</em> keep the radio out of screen-off power save; measured on this
 * device, screen-off RTT to the AP goes 4ms → 27ms avg / 48ms peak either way. What the held lock
 * does give is a lock for {@code cmd wifi force-hi-perf-mode enabled} to act on — with no lock
 * acquired at all, {@code getStrongestLockMode()} short-circuits to NO_LOCKS_HELD and the forced
 * mode never applies. Defeating screen-off power save outright is a device-side decision, not
 * something an app on Android 14+ can take on its own.
 */
public final class WakeLockCtl {
    /** Host-style tag: visible in dumpsys power / wakeup_sources, must not name the module. */
    private static final String LOCK_TAG = "svc:hold";

    private final Context ctx;
    private final Object lock = new Object();
    private PowerManager.WakeLock cpu;
    private WifiManager.WifiLock wifi;
    /** What the module wants; the OS state below is what it actually got. */
    private boolean wanted;
    private boolean loggedHeld;

    public WakeLockCtl(Context ctx) {
        this.ctx = ctx;
    }

    /** Ask for (or let go of) both locks. Idempotent; safe to call from every monitor tick. */
    public void hold(boolean on) {
        synchronized (lock) {
            wanted = on;
            apply();
        }
    }

    /** Drop every lock. Used when the master switch turns the module off. */
    public void off() {
        hold(false);
    }

    /** Reports what the OS actually holds, not what we asked for — a silently dropped lock shows. */
    public String diag() {
        synchronized (lock) {
            return (wanted ? "auto" : "off") + "/"
                    + (isCpuHeld() ? "cpu=held" : "cpu=idle") + "/"
                    + (wifiHeld() ? "wifi=held" : "wifi=idle");
        }
    }

    private void apply() {
        if (wanted) {
            acquireCpu();
            acquireWifi();
        } else {
            releaseCpu();
            releaseWifi();
        }
        boolean nowHeld = isCpuHeld() || wifiHeld();
        if (nowHeld != loggedHeld) {
            loggedHeld = nowHeld;
            L.i(nowHeld ? "wakelock: auto hold acquired " + diagLocked() : "wakelock: released");
        }
    }

    private void acquireCpu() {
        try {
            if (cpu == null) {
                PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
                if (pm == null) return;
                cpu = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, LOCK_TAG);
                cpu.setReferenceCounted(false);
            }
            if (!cpu.isHeld()) cpu.acquire();
        } catch (Throwable t) {
            L.e("wakelock: acquire cpu", t);
        }
    }

    private void acquireWifi() {
        try {
            if (wifi == null) {
                WifiManager wm = (WifiManager) ctx.getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wm == null) return;
                // HIGH_PERF, not LOW_LATENCY: a low-latency lock is only activated while the
                // screen is ON and the holder is foreground, which is never when it matters here.
                // Android 14+ remaps this request to low latency anyway (see the class javadoc);
                // asking for high perf still costs nothing and is what older ROMs honour.
                wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, LOCK_TAG);
                wifi.setReferenceCounted(false);
            }
            if (!wifi.isHeld()) wifi.acquire();
        } catch (Throwable t) {
            L.e("wakelock: acquire wifi", t);
        }
    }

    private void releaseCpu() {
        try {
            if (cpu != null && cpu.isHeld()) cpu.release();
        } catch (Throwable t) {
            L.e("wakelock: release cpu", t);
        }
    }

    private void releaseWifi() {
        try {
            if (wifi != null && wifi.isHeld()) wifi.release();
        } catch (Throwable t) {
            L.e("wakelock: release wifi", t);
        }
    }

    private boolean isCpuHeld() {
        try {
            return cpu != null && cpu.isHeld();
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean wifiHeld() {
        try {
            return wifi != null && wifi.isHeld();
        } catch (Throwable t) {
            return false;
        }
    }

    private String diagLocked() {
        return (isCpuHeld() ? "cpu=held" : "cpu=idle") + "/" + (wifiHeld() ? "wifi=held" : "wifi=idle");
    }
}

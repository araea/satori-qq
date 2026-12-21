package com.satori.qq.core;

import android.app.Activity;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import com.satori.qq.L;
import com.satori.qq.qq.ActivityState;
import java.util.Calendar;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Set;

/**
 * 知弦的常驻状态通知：在 QQ 自己的进程里、用 QQ 自己的 Context 与通知权限发布，模块不声明
 * 任何权限。一个低重要性、无声的渠道承载一条 ongoing 条目，内容只随状态变化重绘，在线时长交给
 * 系统的 chronometer 走，因此不随秒数重绘。
 *
 * <p>与知言（satori-wx）保持同一套设计：同一组标题 / 正文 / 大文本布局、同一种系统计时器、
 * 同一个「点按回到宿主」行为，并且都没有任何操作按钮——唤醒锁由模块自己管理，不再需要用户点击。
 *
 * <p>QQ 回到前台时会把自己名下的通知清掉（{@code SplashActivity} 与通知模块的
 * {@code cancelAllNotification} 都会做这件事）。模块不带 ART hook，不能拦下这次 cancel；这里改为
 * 在宿主每个 Activity 恢复时立刻补一条，并在宿主处于前台期间用 200 ms 的轻量看护循环把补发延迟
 * 压到一次呼吸以内。后台时只在内容变化或低频自检时动，不轮询。
 */
public final class StatusNotice {
    // 渠道 id 是宿主能枚举的名字（dumpsys / 通知设置里看得到），不带模块名；显示名仍是
    // 「知弦服务状态」。v2 是新 id：旧渠道可能被用户或 ROM 改成了有声音的设置，换个干净的 id
    // 才能保证常驻条目永远静音；旧 id 在第一次发布时删掉，不在设置里留垃圾。
    private static final String CHANNEL_ID = "svc_status_v2";
    private static final String CHANNEL_FALLBACK = "svc_status_v2b";
    private static final String CHANNEL_NAME = "知弦服务状态";
    private static final String CHANNEL_DESCRIPTION = "知弦 Satori QQ 服务的运行状态";
    private static final String[] LEGACY_CHANNELS = {
            "svc_status_channel", "service_status_channel", "service_status_channel_2",
    };
    // 稳定 id：每次更新都覆盖同一条，重启进程后也还是它。
    public static final int NOTIFY_ID = 0x5A710001;
    private static final int REQ_OPEN_APP = 0x5A710003;

    private static final int COLOR_ONLINE = 0xFF5D438B;   // expressive iris brand primary
    private static final int COLOR_WAIT = 0xFF775A0B;     // readable amber
    private static final int COLOR_DEGRADED = 0xFFBA1A1A; // Material error role

    /** 宿主在前台时补发通知看的间隔：一次 binder 调用，足以把「打开 QQ 就没」压到看不见。 */
    private static final long FOREGROUND_ALIVE_MS = 200L;
    /** 宿主在后台时检查条目还在不在的间隔。QQ 清通知发生在前台切换，5 秒足够。 */
    private static final long ALIVE_CHECK_MS = 5000L;
    /** 同一条内容重复发布的起步间隔；连续被清掉时指数退避，避免和宿主互相刷。 */
    private static final long MIN_REPOST_MS = 250L;
    private static final long MAX_REPOST_MS = 8000L;
    /** 距上次发布不足这么久又被清掉，算一次「被清」，用于退避。 */
    private static final long QUIET_MS = 2500L;

    private final Context ctx;
    private final NotificationManager nm;
    private final Handler handler;
    private final Application.ActivityLifecycleCallbacks lifecycle;
    private enum Channel { NOT_CHECKED, READY, MISSING, BLOCKED }
    private volatile Channel channel = Channel.NOT_CHECKED;
    private volatile String activeChannel = CHANNEL_ID;
    private volatile boolean active;
    private volatile boolean foreground;
    /** Activities currently resumed, by identity: a destroyed activity must not keep the app "foreground". */
    private final Set<Activity> resumed = Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean legacyCleaned;
    private boolean watchScheduled;

    private volatile String lastInputKey = "";
    private String lastKey = "";
    private View lastView;
    private Notification lastNotification;
    private String builtChannel = "";
    private long lastAttemptAt = -MAX_REPOST_MS;
    private long lastPostedAt;
    private long lastAliveCheckMs;
    private int misses;
    private boolean missingSincePost;
    private volatile long repostCount;
    private volatile PendingIntent openApp;
    private boolean openAppTried;

    public StatusNotice(Context ctx) {
        this.ctx = ctx;
        NotificationManager m = null;
        Handler h = null;
        try {
            if (ctx != null) m = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        } catch (Throwable t) {
            L.e("notice: no NotificationManager", t);
        }
        try {
            h = new Handler(Looper.getMainLooper());
        } catch (Throwable t) {
            L.e("notice: no main looper", t);
        }
        this.nm = m;
        this.handler = h;
        this.lifecycle = new Foreground();
        registerLifecycle();
    }

    public boolean available() { return nm != null; }

    /** Diagnostic string for /healthz: whether the OS currently accepts our posts. */
    public String diag() {
        if (nm == null) return "no-nm";
        boolean en;
        try { en = nm.areNotificationsEnabled(); } catch (Throwable t) { en = true; }
        Boolean alive = en && !lastKey.isEmpty() ? stillPosted() : Boolean.FALSE;
        String posted = alive == Boolean.TRUE ? "yes"
                : alive == null && lastPostedAt > 0 ? "unknown" : "no";
        return (en ? "enabled" : "disabled") + "/posted=" + posted
                + "/chan=" + channel + "/fg=" + (foreground ? "1" : "0") + "/repairs=" + repostCount;
    }

    /**
     * Decide whether this tick should (re)post the entry. Pure so the regression test can pin the
     * QQ-foreground case: the content key never changes there, and only {@code alive=false}
     * (the entry was cleared) may drive a re-post.
     *
     * @param changed content differs from what was last posted
     * @param enabled notifications are enabled for the host package
     * @param cached  something has been posted before
     * @param alive   our entry is still in the shade
     * @param sinceMs milliseconds since the last post
     * @param minGapMs throttle for identical re-posts
     */
    static boolean shouldPost(boolean changed, boolean enabled, boolean cached,
                              boolean alive, long sinceMs, long minGapMs) {
        if (!enabled) return false;
        if (changed) return true;
        return cached && !alive && sinceMs >= minGapMs;
    }

    /** "上线于 03:41", with the date when it was not today. Same wording as satori-wx. */
    static String sinceText(long sinceMs, long nowMs) {
        if (sinceMs <= 0) return "";
        Calendar then = Calendar.getInstance();
        Calendar today = Calendar.getInstance();
        then.setTimeInMillis(sinceMs);
        today.setTimeInMillis(nowMs);
        String clock = String.format(Locale.ROOT, "%02d:%02d",
                then.get(Calendar.HOUR_OF_DAY), then.get(Calendar.MINUTE));
        if (then.get(Calendar.YEAR) == today.get(Calendar.YEAR)
                && then.get(Calendar.DAY_OF_YEAR) == today.get(Calendar.DAY_OF_YEAR)) {
            return "上线于 " + clock;
        }
        return String.format(Locale.ROOT, "上线于 %d-%d %s",
                then.get(Calendar.MONTH) + 1, then.get(Calendar.DAY_OF_MONTH), clock);
    }

    private void registerLifecycle() {
        if (!(ctx instanceof Application app)) return;
        try {
            app.registerActivityLifecycleCallbacks(lifecycle);
        } catch (Throwable t) {
            L.e("notice: lifecycle", t);
        }
    }

    /**
     * Re-created before every post, not once per process: some ROMs may remove the channel.
     * A channel disabled by the user is respected; if the primary id cannot be created at all
     * (a ROM that keeps a deleted id tombstoned), the fallback id is used.
     */
    private boolean ensureChannel() {
        channel = Channel.MISSING;
        if (nm == null) return false;
        cleanLegacyChannels();
        for (String id : new String[]{CHANNEL_ID, CHANNEL_FALLBACK}) {
            try {
                NotificationChannel ch = new NotificationChannel(
                        id, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW);
                ch.setDescription(CHANNEL_DESCRIPTION);
                ch.setShowBadge(false);
                ch.setSound(null, null);
                ch.enableVibration(false);
                ch.enableLights(false);
                ch.setBypassDnd(false);
                nm.createNotificationChannel(ch);
                NotificationChannel existing = nm.getNotificationChannel(id);
                if (existing == null) continue;
                if (existing.getImportance() == NotificationManager.IMPORTANCE_NONE) {
                    channel = Channel.BLOCKED; // respect the user's channel setting
                    activeChannel = id;
                    return false;
                }
                channel = Channel.READY;
                activeChannel = id;
                return true;
            } catch (Throwable t) {
                L.e("notice: create channel " + id, t);
            }
        }
        activeChannel = CHANNEL_ID;
        return false;
    }

    private void cleanLegacyChannels() {
        if (legacyCleaned || nm == null) return;
        legacyCleaned = true;
        for (String id : LEGACY_CHANNELS) {
            try {
                nm.deleteNotificationChannel(id);
            } catch (Throwable ignore) {
                // A channel that never existed is not an error.
            }
        }
    }

    private static final class View {
        String title, text, big, key;
        int color;
        boolean timer;
        long since;
    }

    private View render(boolean online, boolean listening, String uin, String nick,
                        int port, int connections, long onlineSinceMs) {
        View v = new View();
        if (online && listening) {
            v.title = "知弦 · 运行中";
            v.text = connections == 0 ? "等待客户端连接 · 端口 " + port
                    : "已连接 " + connections + " 个客户端 · 端口 " + port;
            StringBuilder big = new StringBuilder();
            if (uin != null && !uin.isEmpty()) {
                big.append("QQ ").append(uin);
                if (nick != null && !nick.isEmpty()) big.append(" (").append(nick).append(')');
                big.append('\n');
            }
            big.append(v.text);
            if (onlineSinceMs > 0) {
                v.timer = true;
                v.since = onlineSinceMs;
                big.append('\n').append(sinceText(onlineSinceMs, System.currentTimeMillis()));
            }
            v.big = big.toString();
            v.color = COLOR_ONLINE;
        } else if (!online) {
            v.title = "知弦 · 等待登录";
            v.text = listening ? "打开 QQ 登录，即可连接服务" : "等待 QQ 登录与本地服务启动";
            v.big = v.text;
            v.color = COLOR_WAIT;
        } else {
            v.title = "知弦 · 服务异常";
            v.text = "本地端口 " + port + " 未监听";
            v.big = v.text + "\n重新打开 QQ 通常可以恢复";
            v.color = COLOR_DEGRADED;
        }
        v.key = v.title + '|' + v.big + '|' + v.color + '|' + v.since + '|' + (v.timer ? 1 : 0);
        return v;
    }

    private Notification notif(View v) {
        Notification.Builder b = new Notification.Builder(ctx, activeChannel)
                .setSmallIcon(StatusIcon.get())
                .setContentTitle(v.title)
                .setContentText(v.text)
                .setStyle(new Notification.BigTextStyle().bigText(v.big))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(v.timer)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setLocalOnly(true)
                .setColor(v.color);
        if (v.timer) {
            b.setWhen(v.since);
            b.setUsesChronometer(true);
        }
        PendingIntent open = openAppIntent();
        if (open != null) b.setContentIntent(open);
        Notification n = b.build();
        // Builder.setFlag(int, boolean) is API 30; patch the built flags so minSdk 26 keeps NO_CLEAR.
        n.flags |= Notification.FLAG_NO_CLEAR;
        return n;
    }

    /**
     * PendingIntent that brings QQ to the front when the entry is tapped.
     *
     * <p>An implicit MAIN/LAUNCHER intent scoped to the host package: it survives QQ renaming its
     * launcher activity (the explicit component is resolved by the system at send time) and costs no
     * package-manager query. The launcher intent already carries {@code FLAG_ACTIVITY_NEW_TASK},
     * which reuses the running task instead of stacking a second one.
     */
    private PendingIntent openAppIntent() {
        PendingIntent cached = openApp;
        if (cached != null || openAppTried) return cached;
        openAppTried = true;
        try {
            if (ctx == null) return null;
            Intent it = new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setPackage(ctx.getPackageName())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_IMMUTABLE;
            openApp = PendingIntent.getActivity(ctx, REQ_OPEN_APP, it, flags);
            return openApp;
        } catch (Throwable t) {
            L.e("notice: open app intent", t);
            return null;
        }
    }

    /**
     * Refresh the resident notification with the latest service state.
     *
     * <p>Cheap to call every tick: identical inputs do not even re-render, and an unchanged entry is
     * only checked (and, if QQ cleared it, reposted) on the low-frequency schedule — except while
     * QQ is in the foreground, where the watchdog already owns that check.
     */
    public synchronized void update(boolean online, boolean listening, String uin, String nick,
                                    int port, int connections, long onlineSinceMs) {
        if (nm == null) return;
        active = true;
        if (foreground) startWatch();
        // The day bucket is part of the input: at midnight "上线于 03:41" has to gain its date.
        long day = online && onlineSinceMs > 0 ? System.currentTimeMillis() / 86_400_000L : 0;
        String input = online + "|" + listening + "|" + uin + "|" + nick + "|" + port
                + "|" + connections + "|" + onlineSinceMs + "|" + day;
        long now = SystemClock.elapsedRealtime();
        View v = lastView;
        if (!input.equals(lastInputKey) || v == null) {
            lastInputKey = input;
            v = render(online, listening, uin, nick, port, connections, onlineSinceMs);
            lastView = v;
        }
        boolean contentChanged = !v.key.equals(lastKey);
        if (contentChanged) {
            misses = 0;
            missingSincePost = false;
            post(v, true);
            return;
        }
        if (foreground) return; // the watchdog owns the alive check while QQ is on screen
        if (now - lastAliveCheckMs < ALIVE_CHECK_MS) return;
        lastAliveCheckMs = now;
        Boolean alive = stillPosted();
        if (alive != Boolean.FALSE) {
            misses = 0;
            missingSincePost = false;
            return;
        }
        noteMissing(now);
        post(v, false);
    }

    /** Publish {@code v}. Caller holds the monitor lock. */
    private void post(View v, boolean contentChanged) {
        if (v == null || nm == null) return;
        boolean enabled;
        try { enabled = nm.areNotificationsEnabled(); } catch (Throwable t) { enabled = true; }
        long now = SystemClock.elapsedRealtime();
        long gap = repeatGap();
        if (!shouldPost(contentChanged, enabled, !lastKey.isEmpty(), false,
                now - lastAttemptAt, gap)) return;
        lastAttemptAt = now;
        lastAliveCheckMs = now;
        if (!ensureChannel()) return;
        try {
            Notification notification;
            if (!contentChanged && v.key.equals(lastKey) && activeChannel.equals(builtChannel)
                    && lastNotification != null) {
                notification = lastNotification; // reused verbatim: a repair costs no rebuild
            } else {
                notification = notif(v);
                builtChannel = activeChannel;
            }
            nm.notify(NOTIFY_ID, notification);
            lastNotification = notification;
            lastPostedAt = now;
            missingSincePost = false;
            if (!contentChanged) {
                repostCount++;
                L.i("notice: re-posted after removal (repairs=" + repostCount + ")");
            }
            lastKey = v.key;
        } catch (Throwable t) {
            L.e("notice: notify", t);
        }
    }

    /** One removal episode is one backoff step, not one per watchdog tick. */
    private void noteMissing(long now) {
        if (missingSincePost) return;
        missingSincePost = true;
        misses = now - lastPostedAt < QUIET_MS ? misses + 1 : 0;
    }

    private long repeatGap() {
        long gap = MIN_REPOST_MS << Math.min(misses, 5);
        return Math.min(gap, MAX_REPOST_MS);
    }

    /**
     * Whether our own entry is still posted. {@link NotificationManager#getActiveNotifications()}
     * only ever returns the calling app's notifications, so no listener permission is involved.
     * Some ROMs reject or break this query; then the answer is unknown (null) instead of a lie,
     * and the lifecycle-triggered repair plus a low-frequency verify-post keep the entry alive.
     */
    private Boolean stillPosted() {
        if (nm == null) return null;
        try {
            StatusBarNotification[] active = nm.getActiveNotifications();
            if (active == null) return null;
            String pkg = ctx == null ? null : ctx.getPackageName();
            for (StatusBarNotification sbn : active) {
                if (sbn == null || sbn.getId() != NOTIFY_ID) continue;
                if (pkg == null || pkg.equals(sbn.getPackageName())) return Boolean.TRUE;
            }
            return Boolean.FALSE;
        } catch (Throwable t) {
            return null;
        }
    }

    /** A cheap, main-thread-only self-check while the host is on screen. */
    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            boolean again = false;
            try {
                synchronized (StatusNotice.this) {
                    if (!active || !foreground) {
                        watchScheduled = false;
                        return;
                    }
                    long now = SystemClock.elapsedRealtime();
                    Boolean alive = stillPosted();
                    if (lastView != null && (alive == Boolean.FALSE
                            || (alive == null && lastPostedAt > 0 && now - lastPostedAt >= 60_000L))) {
                        noteMissing(now);
                        post(lastView, false);
                    } else if (alive == Boolean.TRUE) {
                        misses = 0;
                        missingSincePost = false;
                    }
                    lastAliveCheckMs = now;
                    again = true;
                }
            } catch (Throwable t) {
                L.e("notice watchdog", t);
                again = active && foreground;
            }
            if (again && handler != null) handler.postDelayed(this, FOREGROUND_ALIVE_MS);
        }
    };

    private synchronized void startWatch() {
        if (handler == null || watchScheduled || !active) return;
        watchScheduled = true;
        handler.post(watchdog);
    }

    private synchronized void stopWatch() {
        if (handler != null) handler.removeCallbacks(watchdog);
        watchScheduled = false;
    }

    private final Runnable repairShort = this::repairNow;
    private final Runnable repairLong = this::repairNow;

    /** Force a repair attempt when the system says the entry is gone (or cannot tell). */
    private void repairNow() {
        try {
            synchronized (StatusNotice.this) {
                if (!active || lastView == null) return;
                Boolean alive = stillPosted();
                if (alive == Boolean.TRUE) {
                    misses = 0;
                    missingSincePost = false;
                    return;
                }
                noteMissing(SystemClock.elapsedRealtime());
                post(lastView, false);
            }
        } catch (Throwable t) {
            L.e("notice repair", t);
        }
    }

    /**
     * Immediate repair after an Activity resumes — QQ clears its own notifications around this
     * point. Two delayed attempts cover both QQ's cancel timing and ROMs where
     * getActiveNotifications() cannot confirm the entry.
     */
    private void reassertSoon() {
        try {
            if (handler == null) return;
            handler.removeCallbacks(repairShort);
            handler.removeCallbacks(repairLong);
            handler.postDelayed(repairShort, 300L);
            handler.postDelayed(repairLong, 1000L);
        } catch (Throwable t) {
            L.e("notice repair schedule", t);
        }
    }

    /** QQ's own Activity callbacks: the only public signal that the host came to the front. */
    private final class Foreground implements Application.ActivityLifecycleCallbacks {
        @Override public void onActivityCreated(Activity activity, Bundle state) {
            noteOwner(activity);
        }
        @Override public void onActivityStarted(Activity activity) {
            noteOwner(activity);
        }
        @Override public void onActivityResumed(Activity activity) {
            try {
                noteOwner(activity);
                resumed.add(activity);
                updateForeground();
                reassertSoon();
            } catch (Throwable t) {
                L.e("notice resume", t);
            }
        }
        private void noteOwner(Activity activity) {
            try {
                ActivityState.noteLoader(activity.getClass().getClassLoader());
                ActivityState.noteApplication(activity.getApplication());
            } catch (Throwable ignore) {}
        }
        @Override public void onActivityPaused(Activity activity) {
            try {
                resumed.remove(activity);
                updateForeground();
            } catch (Throwable t) {
                L.e("notice pause", t);
            }
        }
        @Override public void onActivityStopped(Activity activity) {}
        @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
        @Override public void onActivityDestroyed(Activity activity) {
            // QQ destroys its splash activity without an onPause in some launches; without this the
            // app would stay "foreground" forever and the 200 ms watchdog would keep polling.
            try {
                resumed.remove(activity);
                updateForeground();
            } catch (Throwable t) {
                L.e("notice destroy", t);
            }
        }
        @Override public void onActivityPostResumed(Activity activity) {
            reassertSoon();
        }

        private void updateForeground() {
            boolean now = !resumed.isEmpty();
            if (now == foreground) return;
            foreground = now;
            if (now) startWatch(); else stopWatch();
        }
    }

    public synchronized void cancel() {
        active = false;
        lastKey = "";
        lastInputKey = "";
        lastView = null;
        lastNotification = null;
        builtChannel = "";
        lastAttemptAt = -MAX_REPOST_MS;
        lastPostedAt = 0;
        lastAliveCheckMs = 0;
        misses = 0;
        missingSincePost = false;
        stopWatch();
        if (handler != null) {
            handler.removeCallbacks(repairShort);
            handler.removeCallbacks(repairLong);
        }
        if (nm == null) return;
        try {
            nm.cancel(NOTIFY_ID);
        } catch (Throwable ignore) {}
    }
}

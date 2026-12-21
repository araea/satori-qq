package com.satori.qq.qq;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * 宿主当前真正前台可见的 Activity。
 *
 * <p>旧实现在每次探针里扫描 {@code ActivityManager.getAppTasks()} 的所有任务，只要任意一个任务的
 * 栈顶是 LoginActivity 就判「登录页在顶上」。任务列表里还留着历史/后台任务：用户登录成功后，
 * 某些 QQ 版本或 ROM 会把一个 LoginActivity 任务留在最近任务里，于是 online 永远为 false，
 * 服务明明已经监听端口，管理页却一直停在「等待登录」。
 *
 * <p>这里只认生命周期回调里真正 resumed 的 Activity。resumed 集合为空（应用在后台）不算登录页；
 * 被暂停、停止或销毁的 LoginActivity 也不会再拖住状态。回调在模块启动时注册一次，进程内共用。
 */
public final class ActivityState {

    private static final Object LOCK = new Object();
    private static final Set<Activity> RESUMED =
            Collections.newSetFromMap(new IdentityHashMap<>());
    private static final Set<Application> INSTALLED =
            Collections.newSetFromMap(new IdentityHashMap<>());
    private static final Set<Application> APPLICATIONS =
            Collections.newSetFromMap(new IdentityHashMap<>());
    private static final Set<ClassLoader> LOADERS =
            Collections.newSetFromMap(new IdentityHashMap<>());
    private static volatile boolean seenResume;
    private static volatile String topClass = "";
    private static volatile long updatedAtMs;

    private ActivityState() {}

    /**
     * Register once per Application instance. QQ's RFix proxy and the real MobileQQ
     * Application can both be handed in at different times; registering the same callbacks
     * on the real one later is cheap (the resumed set deduplicates by Activity identity),
     * while installing only on the early proxy would miss lifecycle events if RFix swaps
     * the Application in ActivityThread.
     */
    public static void install(Application app) {
        if (app == null) return;
        synchronized (LOCK) {
            if (INSTALLED.contains(app)) return;
            try {
                app.registerActivityLifecycleCallbacks(new Callbacks());
                INSTALLED.add(app);
            } catch (Throwable ignore) {
                // Some wrapped contexts reject the callback registration; the fallback probe
                // (MobileQQ.getResumeActivity) still answers the same question.
            }
        }
    }

    public static boolean registered() {
        synchronized (LOCK) {
            return !INSTALLED.isEmpty();
        }
    }

    public static boolean seenResume() {
        return seenResume;
    }

    /** Remember the Application / loader that actually owns QQ activities (RFix/Tinker child loaders). */
    public static void noteApplication(Application app) {
        if (app == null) return;
        synchronized (LOCK) {
            APPLICATIONS.add(app);
            ClassLoader loader = app.getClass().getClassLoader();
            if (loader != null) LOADERS.add(loader);
        }
    }

    public static List<Application> applications() {
        synchronized (LOCK) {
            return new ArrayList<>(APPLICATIONS);
        }
    }

    public static void noteLoader(ClassLoader loader) {
        if (loader == null) return;
        synchronized (LOCK) { LOADERS.add(loader); }
    }

    public static List<ClassLoader> loaders() {
        synchronized (LOCK) {
            return new ArrayList<>(LOADERS);
        }
    }

    /** True only while a LoginActivity is actually resumed in the foreground. */
    public static boolean loginVisible() {
        synchronized (LOCK) {
            for (Activity activity : RESUMED) {
                if (isLogin(activity.getClass().getName())) return true;
            }
        }
        return false;
    }

    public static boolean isLogin(String className) {
        if (className == null || className.isEmpty()) return false;
        return "com.tencent.mobileqq.activity.LoginActivity".equals(className)
                || className.endsWith(".LoginActivity");
    }

    /** Simple class name of the most recently resumed Activity, for diagnostics only. */
    public static String topClass() {
        String name = topClass;
        int dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot + 1) : name;
    }

    public static long updatedAtMs() {
        return updatedAtMs;
    }

    private static final class Callbacks implements Application.ActivityLifecycleCallbacks {
        @Override public void onActivityCreated(Activity activity, Bundle state) {
            note(activity);
        }
        @Override public void onActivityStarted(Activity activity) {
            note(activity);
        }
        @Override public void onActivityResumed(Activity activity) {
            try {
                note(activity);
                synchronized (LOCK) {
                    RESUMED.add(activity);
                    seenResume = true;
                    topClass = activity.getClass().getName();
                    updatedAtMs = System.currentTimeMillis();
                }
            } catch (Throwable ignore) {}
        }
        private void note(Activity activity) {
            try {
                noteLoader(activity.getClass().getClassLoader());
                noteApplication(activity.getApplication());
            } catch (Throwable ignore) {}
        }
        @Override public void onActivityPaused(Activity activity) {
            try {
                synchronized (LOCK) { RESUMED.remove(activity); }
            } catch (Throwable ignore) {}
        }
        @Override public void onActivityStopped(Activity activity) {
            try {
                synchronized (LOCK) { RESUMED.remove(activity); }
            } catch (Throwable ignore) {}
        }
        @Override public void onActivityDestroyed(Activity activity) {
            try {
                synchronized (LOCK) { RESUMED.remove(activity); }
            } catch (Throwable ignore) {}
        }
        @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
    }
}

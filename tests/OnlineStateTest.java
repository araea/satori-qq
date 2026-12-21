package com.satori.qq.qq;

import org.json.JSONObject;

/**
 * 在线判定的纯逻辑回归：
 * - 只把真正名为 LoginActivity 的界面当作登录页，其他 Activity / 历史任务不能拖住在线状态；
 * - presence 的分项现场能完整序列化，管理页和诊断报告据此区分「等待登录」与「内核会话未就绪」。
 */
public final class OnlineStateTest {
    public static void main(String[] args) throws Exception {
        check(ActivityState.isLogin("com.tencent.mobileqq.activity.LoginActivity"),
                "QQ's login activity is recognized");
        check(ActivityState.isLogin("com.other.LoginActivity"),
                "a LoginActivity from another package is still a login screen");
        check(!ActivityState.isLogin("com.tencent.mobileqq.activity.SplashActivity"),
                "the main QQ activity is not a login screen");
        check(!ActivityState.isLogin("com.tencent.mobileqq.activity.LoginActivityHelper"),
                "similarly named helper classes are not the login screen");
        check(!ActivityState.isLogin(null) && !ActivityState.isLogin(""),
                "missing class names are safe");

        JSONObject missing = new QQClient.Presence(false, "session-missing", false, false, false, false, false,
                "unknown", "SplashActivity", "").json();
        check(!missing.getBoolean("online"), "session missing is offline");
        check("session-missing".equals(missing.getString("reason")), "reason is preserved");
        check(!missing.getBoolean("session") && !missing.getBoolean("listener"), "sub-checks are serialized");

        JSONObject ready = new QQClient.Presence(true, "ready", true, true, true, false, true,
                "true", "SplashActivity", "").json();
        check(ready.getBoolean("online") && "ready".equals(ready.getString("reason")), "ready state");
        check(ready.getBoolean("session") && ready.getBoolean("msg_service")
                && ready.getBoolean("listener") && ready.getBoolean("account"), "all ready sub-checks");
        check("true".equals(ready.getString("runtime_login")), "runtime login flag is visible");

        JSONObject listener = new QQClient.Presence(false, "listener-missing", true, true, false, false, true,
                "unknown", "SplashActivity", "NoSuchMethodError: addKernelMsgListener").json();
        check("listener-missing".equals(listener.getString("reason")), "listener reason");
        check(listener.getString("listener_error").contains("addKernelMsgListener"), "listener error detail");
        System.out.println("OnlineStateTest OK");
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}

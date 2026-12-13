package com.satori.qq.core;

import java.util.Calendar;

/** Pure formatting logic for the resident status notification. No QQ/Android runtime touched. */
public final class StatusNoticeTest {
    public static void main(String[] args) {
        Calendar at = Calendar.getInstance();
        at.set(2026, Calendar.MAY, 20, 12, 0, 0);
        at.set(Calendar.MILLISECOND, 0);
        long now = at.getTimeInMillis();
        eq("", StatusNotice.sinceText(0, now));
        eq("上线于 09:00", StatusNotice.sinceText(now - 3 * 3600_000L, now));
        eq("上线于 5-19 06:00", StatusNotice.sinceText(now - 30 * 3600_000L, now));

        // 内容变了就发；内容没变但条目还在就不发（否则每秒 notify 一次）。
        yes("changed", StatusNotice.shouldPost(true, true, true, true, 10_000L, 250L));
        no("unchanged alive", StatusNotice.shouldPost(false, true, true, true, 10_000L, 250L));
        // QQ 回到前台清掉自家通知：内容没变，但条目没了，必须补发。
        yes("unchanged missing", StatusNotice.shouldPost(false, true, true, false, 10_000L, 250L));
        // 还没发过任何一条、内容也没变时不补发，等第一次 changed。
        no("nothing cached", StatusNotice.shouldPost(false, true, false, false, 10_000L, 250L));
        // 通知被禁用时不重发，等重新启用后由 missing 分支自愈。
        no("disabled", StatusNotice.shouldPost(false, false, true, false, 10_000L, 250L));
        no("disabled on first post", StatusNotice.shouldPost(true, false, false, false, 10_000L, 250L));
        // 同一条内容的重发有下限，避免系统反复吞掉时打成死循环。
        no("throttled", StatusNotice.shouldPost(false, true, true, false, 100L, 250L));
        yes("gap reached", StatusNotice.shouldPost(false, true, true, false, 250L, 250L));

        System.out.println("StatusNoticeTest OK");
    }

    private static void yes(String what, boolean got) {
        if (!got) throw new AssertionError("expected post for " + what);
    }

    private static void no(String what, boolean got) {
        if (got) throw new AssertionError("expected no post for " + what);
    }

    private static void eq(String want, String got) {
        if (!want.equals(got)) throw new AssertionError("want <" + want + "> got <" + got + ">");
    }
}

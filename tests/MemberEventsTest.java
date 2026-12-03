package com.satori.qq.core;

import org.json.JSONObject;

/** 即时灰条与慢成员列表回调必须共用成员事件去重；退群事件丢了也不能吞掉下一次进群。 */
public final class MemberEventsTest {
    private static final long GROUP = 280183116L, USER = 123456L;
    /** 第一次进群：2023-11-14 22:13:20 UTC，下面都按这个时刻往后数（秒）。 */
    private static final long JOINED = 1_700_000_000L;

    public static void main(String[] args) throws Exception {
        Events events = new Events(null, null, null, null, null, new Webhooks(null));

        // 同一次进群：灰条先到，成员表回调晚到（哪怕晚几个小时）只算一次。
        JSONObject tip = Notices.groupIncrease(1, JOINED, GROUP, USER, 0);
        check(events.firstMemberChange(tip, JOINED * 1000), "first immediate join");
        check(!events.firstMemberChange(tip, JOINED * 1000), "the same gray tip twice is suppressed");
        check(!events.firstMemberChange(Notices.groupIncrease(1, JOINED, GROUP, USER, 0), JOINED * 1000),
                "a separate callback object is still the same join");
        check(!events.firstMemberChange(Notices.groupIncrease(1, JOINED + 3600, GROUP, USER, 0), JOINED * 1000),
                "slow member-list callback hours later is still the same join");
        check(!events.firstMemberChange(Notices.groupIncrease(1, JOINED, GROUP, USER, 0), (JOINED + 60) * 1000),
                "joinTime within a minute of the tip is the same join");

        // 反过来，成员表回调先到，灰条后到。
        Events late = new Events(null, null, null, null, null, new Webhooks(null));
        check(late.firstMemberChange(Notices.groupIncrease(1, JOINED + 5, GROUP, USER, 1), JOINED * 1000),
                "member-list callback first");
        check(!late.firstMemberChange(Notices.groupIncrease(1, JOINED, GROUP, USER, 0), JOINED * 1000),
                "gray tip after the callback is suppressed");

        // 被踢了、退群那条没送到（回调没来、uid 换不成号码、离线期间错过）：再进群照常投递。
        check(events.firstMemberChange(Notices.groupIncrease(1, JOINED + 600, GROUP, USER, 0), (JOINED + 600) * 1000),
                "rejoin after a missed leave is a new event");
        check(events.firstMemberChange(Notices.groupIncrease(1, JOINED + 1200, GROUP, USER, 0), (JOINED + 1200) * 1000),
                "rejoin reported only by the member list is a new event");
        // 紧接着的重复（几条通知说的是同一次进群）仍然只算一次；过了一分钟才算新的一次。
        check(!events.firstMemberChange(Notices.groupIncrease(1, JOINED + 1230, GROUP, USER, 0), (JOINED + 1230) * 1000),
                "a join within a minute of the last one is merged");
        check(events.firstMemberChange(Notices.groupIncrease(1, JOINED + 1330, GROUP, USER, 0), (JOINED + 1330) * 1000),
                "a join more than a minute later is new");

        // 退群后重新进来：退群是新的一次，进群之后的离开也是新的。
        JSONObject removed = Notices.groupDecrease(1, JOINED + 2000, GROUP, USER, 0, false);
        check(events.firstMemberChange(removed, 0), "leave changes member state");
        check(!events.firstMemberChange(removed, 0), "duplicate leave is suppressed");
        check(!events.firstMemberChange(Notices.groupDecrease(1, JOINED + 2060, GROUP, USER, 1, true), 0),
                "member-list callback for the same leave is suppressed");
        check(events.firstMemberChange(Notices.groupIncrease(1, JOINED + 2100, GROUP, USER, 0), (JOINED + 2100) * 1000),
                "rejoin after a delivered leave is a new event");
        check(events.firstMemberChange(Notices.groupDecrease(1, JOINED + 2500, GROUP, USER, 1, true), 0),
                "leaving again after the rejoin is a new event");
        // 人已经走了，成员表才把刚才那次进群同步过来：不再冒出一条「进群」。
        check(!events.firstMemberChange(Notices.groupIncrease(1, JOINED + 3000, GROUP, USER, 0), (JOINED + 2100) * 1000),
                "late callback for a join before the last leave is suppressed");

        check(events.firstMemberChange(Notices.groupIncrease(1, JOINED + 3000, GROUP, 654321, 0), (JOINED + 3000) * 1000),
                "another member is independent");
        check(events.firstMemberChange(Notices.groupIncrease(1, JOINED + 3000, 101, USER, 0), (JOINED + 3000) * 1000),
                "another group is independent");

        // 认不出人的事件照常放行，也不占去重状态。
        check(events.firstMemberChange(Notices.groupIncrease(1, JOINED + 4000, GROUP, 0, 0), (JOINED + 4000) * 1000),
                "unresolved person passes through");
        check(events.firstMemberChange(Notices.groupDecrease(1, JOINED + 4100, GROUP, 0, 0, true), 0),
                "unresolved leave passes through");
        check(!events.firstMemberChange(Notices.groupIncrease(1, JOINED + 4200, GROUP, USER, 0), (JOINED + 2100) * 1000),
                "unresolved events did not disturb the state");

        // 进群时刻读不到（按现在算）：不会挡住真的一次进群。
        check(events.firstMemberChange(Notices.groupIncrease(1, JOINED + 5000, GROUP, USER, 0), 0),
                "unknown joinTime does not block a new join");
        System.out.println("MemberEventsTest OK");
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
    }
}

package com.satori.qq.core;

import com.satori.qq.qq.Ref;

/** 群成员的群聊等级优先取内核的 memberRealLevel，旧字段只作回落。 */
public final class MemberLevelTest {
    public static final class Member {
        public int memberLevel;
        public int memberRealLevel;
    }

    private static Member member(int legacy, int real) {
        Member m = new Member();
        m.memberLevel = legacy;
        m.memberRealLevel = real;
        return m;
    }

    public static void main(String[] args) {
        Ref ref = new Ref(null);
        check(Directory.chatLevelOf(ref, member(25, 26)) == 26, "real level wins over legacy level");
        check(Directory.chatLevelOf(ref, member(25, 0)) == 25, "legacy level is fallback when real is absent");
        check(Directory.chatLevelOf(ref, member(0, 0)) == 0, "no level stays zero");
        check(Directory.chatLevelOf(ref, null) == 0, "null member is safe");
        System.out.println("MemberLevelTest OK");
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
    }
}

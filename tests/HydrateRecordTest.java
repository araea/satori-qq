package com.satori.qq.qq;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** 历史页补齐判定：空壳记录与 9.5.5 混排消息走按 msgId 重取。 */
public final class HydrateRecordTest {
    static final class Rec {
        int msgType;
        int subMsgType;
        List<Object> elements;
    }

    static final class Text {
        String content = "hi";
    }

    static final class Elem {
        int elementType;
        Text textElement = new Text();
    }

    static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        QQClient qq = new QQClient(HydrateRecordTest.class.getClassLoader(), false);
        Elem text = new Elem();
        text.elementType = 1;
        Elem pic = new Elem();
        pic.elementType = 2;

        Rec empty = new Rec();
        check(qq.recordNeedsHydrate(empty), "empty record");

        Rec plain = new Rec();
        plain.msgType = 2;
        plain.subMsgType = 1;
        plain.elements = Collections.singletonList(text);
        check(!qq.recordNeedsHydrate(plain), "plain text stays");

        Rec image = new Rec();
        image.msgType = 2;
        image.subMsgType = 2;
        image.elements = Collections.singletonList(pic);
        check(!qq.recordNeedsHydrate(image), "pure image stays");

        Rec mixed = new Rec();
        mixed.msgType = 2;
        mixed.subMsgType = 3;
        mixed.elements = Arrays.asList(text, pic);
        check(qq.recordNeedsHydrate(mixed), "mixed text and media refetched");

        Rec quoted = new Rec();
        quoted.msgType = 9;
        quoted.subMsgType = 34;
        quoted.elements = Arrays.asList(text, pic);
        check(!qq.recordNeedsHydrate(quoted), "quote with image stays");
    }
}

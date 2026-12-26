package com.satori.qq.core;

import java.io.File;
import java.nio.file.Files;
import java.util.Set;

public final class ResourceIndexTest {
    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("res-index-test").toFile();
        try {
            ResourceIndex idx = new ResourceIndex(dir);
            String id1 = idx.put("image", "", "/tmp/one.jpg", "", "a.jpg", 10);
            String id2 = idx.put("image", "", "/tmp/two.jpg", "", "b.jpg", 20);
            if (!id1.startsWith("satori-res:image:") || id1.equals(id2)) throw new AssertionError("unique generated ids: " + id1 + " " + id2);
            String cn = idx.put("image", "表情 包.gif", "/tmp/cn.gif", "", "表情 包.gif", 30);
            if (!cn.startsWith("satori-res:image:") || !MsgStore.jsonSafeResourceId(cn)) throw new AssertionError("chinese preferredId -> safe ascii id");
            String cn2 = idx.put("image", "表情 包.gif", "/tmp/cn.gif", "", "表情 包.gif", 30);
            if (!cn.equals(cn2)) throw new AssertionError("non-ascii preferredId deterministic");

            idx.attachContext(id1, 2, "12345", 777L, 9L, 11L);
            Set<String> prot = idx.protectedPaths();
            if (!prot.isEmpty() && prot.contains("/nonexistent")) throw new AssertionError("nonexistent files not protected");

            // Simulate process restart: brand new instance over the same directory must see everything.
            ResourceIndex reloaded = new ResourceIndex(dir);
            MsgStore.Resource r1 = reloaded.get(id1);
            if (r1 == null || r1.msgId != 777L || r1.elementId != 9L || r1.chatType != 2) {
                throw new AssertionError("context survived restart: " + (r1 == null ? "null" : r1.msgId));
            }
            MsgStore.Resource rcn = reloaded.get(cn);
            if (rcn == null || rcn.size != 30 || !"表情 包.gif".equals(rcn.name)) {
                throw new AssertionError("utf8/escaped fields survived restart");
            }

            // IDs from before restart are never reused by new uploads after restart.
            String idAfter = reloaded.put("image", "", "/tmp/three.jpg", "", "c.jpg", 5);
            if (id1.equals(idAfter) || id2.equals(idAfter)) throw new AssertionError("post-restart id collision");

            // Escaped tabs/newlines round-trip (single writer at a time).
            String tabbed = reloaded.put("image", "k-tab", "/tmp/with\ttab\nline.jpg", "", "a\tb", 7);
            MsgStore.Resource tr = new ResourceIndex(dir).get(tabbed);
            if (tr == null || !"/tmp/with\ttab\nline.jpg".equals(tr.path) || !"a\tb".equals(tr.name)) {
                throw new AssertionError("escaped TSV round-trip got path=[" + (tr == null ? "null" : tr.path) + "] name=[" + (tr == null ? "null" : tr.name) + "] expected=[" + "/tmp/with\ttab\nline.jpg" + "]");
            }

            // clear() (account switch) wipes durable registry too.
            reloaded.clear();
            if (new ResourceIndex(dir).get(id1) != null) throw new AssertionError("clear wipes persistent index");

            // MsgStore wiring default in-memory, constructor with dir persistent.
            MsgStore s1 = new MsgStore(dir);
            String sid = s1.putResource("image", "", "/tmp/x.jpg", "https://e/x.jpg", "x.jpg", 9);
            s1.attachResourceContext(sid, 2, "99", 123L, 4L, 0L);
            MsgStore s2 = new MsgStore(dir);
            MsgStore.Resource back = s2.getResource(sid);
            if (back == null || back.msgId != 123L) throw new AssertionError("MsgStore persisted lookup");
            s2.clear();
            if (new MsgStore(dir).getResource(sid) != null) throw new AssertionError("MsgStore.clear clears durable resources");

            System.out.println("ResourceIndexTest OK");
        } finally {
            deleteTree(dir);
        }
    }

    private static void deleteTree(File f) {
        File[] ch = f.listFiles();
        if (ch != null) for (File c : ch) deleteTree(c);
        f.delete();
    }
}

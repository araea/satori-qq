package com.satori.qq.core;

import com.satori.qq.Cfg;
import com.satori.qq.net.WsConn;
import com.satori.qq.qq.QQClient;
import java.io.*;
import java.lang.reflect.*;
import java.net.Socket;
import java.util.*;
import java.util.concurrent.*;
import org.json.JSONObject;

/** Exercises the real hub publication/replay path without loading QQ or Android. */
public final class HubDeliveryTest {
    static WsConn connection(ByteArrayOutputStream out) throws Exception {
        Constructor<WsConn> c = WsConn.class.getDeclaredConstructor(Socket.class, OutputStream.class);
        c.setAccessible(true);
        return c.newInstance(new Socket(), out);
    }
    static List<JSONObject> packets(ByteArrayOutputStream out) throws Exception {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(out.toByteArray()));
        List<JSONObject> packets = new ArrayList<>();
        while (in.available() > 0) {
            in.readUnsignedByte();
            long length = in.readUnsignedByte();
            if (length == 126) length = in.readUnsignedShort();
            else if (length == 127) length = in.readLong();
            byte[] body = new byte[(int)length];
            in.readFully(body);
            packets.add(new JSONObject(new String(body, "UTF-8")));
        }
        return packets;
    }
    public static void main(String[] args) throws Exception {
        QQClient qq = new QQClient(HubDeliveryTest.class.getClassLoader(), false);
        Field self = QQClient.class.getDeclaredField("selfUin");
        self.setAccessible(true); self.set(qq, "10001");
        Cfg cfg = new Cfg(); cfg.token = "";
        SatoriHub hub = new SatoriHub(cfg, qq, new MsgStore());
        ByteArrayOutputStream live = new ByteArrayOutputStream();
        WsConn conn = connection(live);
        hub.onWsText(conn, "{\"op\":3}");
        conn.flush(2000);
        List<JSONObject> initial = packets(live);
        check(initial.size() == 1 && initial.get(0).getInt("op") == 4, "READY first");
        JSONObject readyBody = initial.get(0).getJSONObject("body");
        check(!readyBody.getJSONObject("platform_extension").getString("session_id").isEmpty(), "session identity");
        check("satori-link/v1".equals(readyBody.optString("contract")), "READY contract version");
        check("ready".equals(readyBody.optString("kind")) && readyBody.getJSONObject("payload").getBoolean("ready"), "READY payload shape");
        check(readyBody.optLong("sequence") > 0L && readyBody.optLong("timestamp_ms") > 0, "READY units");
        check(readyBody.getJSONObject("session").getLong("epoch") > 0, "READY session epoch");
        check(readyBody.getJSONObject("payload").getJSONObject("capabilities").getJSONArray("methods").length() > 20, "READY capabilities");
        check(readyBody.getJSONObject("payload").getJSONObject("capabilities").has("digest"), "READY capability snapshot digest");
        check(readyBody.getJSONObject("payload").getJSONObject("resume").getBoolean("accepted") == false, "fresh READY resumes nothing");
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<?>> work = new ArrayList<>();
        for (int n = 0; n < 4; n++) work.add(pool.submit(() -> {
            try {
                for (int i = 0; i < 50; i++) hub.events.emitSatori(new JSONObject().put("sn", 0).put("type", "internal"));
            } catch (Exception e) { throw new RuntimeException(e); }
        }));
        for (Future<?> f : work) f.get();
        pool.shutdown();
        conn.flush(2000);
        List<JSONObject> all = packets(live);
        check(all.size() == 201, "all events delivered once");
        long sn = 0;
        long sessionEpoch = all.get(1).getJSONObject("body").getJSONObject("session").getLong("epoch");
        for (int i = 1; i < all.size(); i++) {
            JSONObject body = all.get(i).getJSONObject("body");
            long next = body.getLong("sn");
            check(next > sn, "concurrent delivery stays ordered"); sn = next;
            check("satori-link/v1".equals(body.optString("contract")), "event contract version");
            check(body.getLong("sequence") == next, "event contract sequence");
            check(body.getJSONObject("session").getLong("epoch") == sessionEpoch, "session epoch stays stable");
            check(body.optLong("timestamp_ms") > 0, "event timestamp_ms");
            check("event".equals(body.optString("kind")) && !body.optString("event_id").isEmpty(), "event envelope metadata");
        }
        long cursor = all.get(100).getJSONObject("body").getLong("sn");
        ByteArrayOutputStream replay = new ByteArrayOutputStream();
        WsConn resumed = connection(replay);
        String sessionId = all.get(1).getJSONObject("body").getJSONObject("session").getString("id");
        hub.onWsText(resumed, new JSONObject().put("op",3).put("body",new JSONObject()
                .put("resume_after", cursor).put("session_id", sessionId)).toString());
        resumed.flush(2000);
        List<JSONObject> history = packets(replay);
        check(history.size() == 101 && history.get(0).getInt("op") == 4, "READY then exact missing history");
        check(history.get(0).getJSONObject("body").getJSONObject("payload").getJSONObject("resume").getBoolean("accepted"),
                "session-scoped resume cursor is accepted");
        for (int i=1; i<history.size(); i++) check(history.get(i).getJSONObject("body").getLong("sn") == all.get(i+100).getJSONObject("body").getLong("sn"), "original replay sequence");
        hub.onWsText(resumed, "{\"op\":3}");
        check(packets(replay).size() == 101, "repeated identify cannot replay again");
        // Pending requests have a connection-local event but consume the same global sn.
        // A broadcast immediately after it must be newer; otherwise the client's
        // monotonic cursor would discard that broadcast.
        JSONObject pending = Notices.friendRequest(10001, 10, 20002, "hi", "123");
        hub.events.sendPending(resumed, pending);
        hub.events.emitSatori(new JSONObject().put("sn", 0).put("type", "internal"));
        resumed.flush(2000);
        List<JSONObject> afterPending = packets(replay);
        check(afterPending.size() == 103, "pending request and broadcast delivered");
        check(afterPending.get(102).getJSONObject("body").getLong("sn") >
                afterPending.get(101).getJSONObject("body").getLong("sn"), "pending request precedes broadcast");
        hub.events.loginUpdated();
        ByteArrayOutputStream noLoginReplay = new ByteArrayOutputStream();
        WsConn noLogin = connection(noLoginReplay);
        hub.onWsText(noLogin, new JSONObject().put("op",3).put("body",new JSONObject().put("sn",
                afterPending.get(102).getJSONObject("body").getLong("sn"))).toString());
        noLogin.flush(2000);
        check(packets(noLoginReplay).size() == 1, "login events never replay");
        try {
            hub.dispatcher.call("reaction.clear", new JSONObject());
            throw new AssertionError("standard clear must not mean self-only");
        } catch (ApiError e) { check(e.getMessage().contains("reaction.clear"), "clear unsupported"); }
        System.out.println("HubDeliveryTest OK");
    }
    static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}

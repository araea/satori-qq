package com.satori.qq.core;

import com.satori.qq.Cfg;
import com.satori.qq.L;
import com.satori.qq.Paths;
import com.satori.qq.net.WsConn;
import com.satori.qq.qq.QQClient;
import com.satori.qq.satori.Codec;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Satori 的事件通道：WebSocket 握手（IDENTIFY → READY）、事件广播与断线重放、心跳。
 *
 * <p>所有对客户端的写都在 {@link #lock} 下，保证 {@code sn} 与送达顺序一致：客户端的游标只增不减，
 * 先分到小号的事件若后到，会被客户端当成旧事件丢掉。
 */
final class Events {
    private static final int OP_EVENT = 0, OP_PING = 1, OP_PONG = 2, OP_IDENTIFY = 3, OP_READY = 4;

    /** Replay storage only; events are broadcast before this method returns and are never batched. */
    private static final int REPLAY_BUFFER = 4096;

    /** 重放缓冲里的一条：客户端要的是原样的帧，不必为每一页重新序列化 JSONObject。 */
    private static final class Replay {
        final long sn;
        final byte[] json;
        Replay(long sn, byte[] json) { this.sn = sn; this.json = json; }
        long sn() { return sn; }
        byte[] json() { return json; }
    }

    private final Cfg cfg;
    private final Identity identity;
    private final Directory directory;
    private final MsgStore store;
    private final MessageFreshness freshness;

    private final Object lock = new Object();
    private final Set<WsConn> identified = ConcurrentHashMap.newKeySet();
    /**
     * Clients that identified before QQ had an account to name. READY is what hands a client the
     * login it latches onto, so it waits here until selfUin() resolves; see {@link #identify}.
     */
    private final Map<WsConn, JSONObject> awaiting = new ConcurrentHashMap<>();
    private final AtomicLong sn = new AtomicLong(System.currentTimeMillis());
    private final String session = UUID.randomUUID().toString().replace("-", "");
    // Contract epoch is persisted and monotonically increases across adapter restarts.
    private final long sessionEpoch = loadSessionEpoch();
    private final ArrayDeque<Replay> recent = new ArrayDeque<>();
    /** 成员变动去重是「读-判-写」，并发投递同一个人时要串行一下；转换本身已经不在全局锁里。 */
    private final Object memberLock = new Object();
    private final Set<Long> seenRecalls = ConcurrentHashMap.newKeySet();
    /**
     * 成员变动去重，即时灰条与较慢的成员列表回调说的是同一次进群时只投递一次。
     *
     * <p>{@code lastJoins}：群:人 → 最近一次已投递的进群「不晚于」的时刻（进群时刻 + {@link
     * #JOIN_SAME_SLACK_MS}）。后来的入群事件带着自己的进群时刻（灰条用消息时间，成员表回调用内核记的
     * joinTime），不晚于它就是同一次——灰条先到、成员表隔多久才同步到都算重复；晚于它就是真的又进来
     * 一次。判定只看这两个时刻，不靠「中间收到过退群」来解锁：退群那条丢了（回调没来、uid 换不成号码、
     * 离线期间错过），下次进群照常投递。</p>
     *
     * <p>{@code lastLeaves}：最近离开的是谁；再次投递这个人的进群时清掉，之后的离开就是新的一次。</p>
     */
    private final Map<String, Long> lastJoins = new ConcurrentHashMap<>();
    private final Set<String> lastLeaves = ConcurrentHashMap.newKeySet();
    /** 同一次进群的两个时刻（灰条的消息时间、成员的 joinTime）最多差这么多。 */
    private static final long JOIN_SAME_SLACK_MS = 60_000L;
    private final Map<String, Long> recentGuildChanges = new ConcurrentHashMap<>();
    /**
     * 入群灰条到了、uid 却一时换不成号码的新人（键 {@code 群号:uid}）。原来整条丢掉、等成员列表
     * 回调补发，那条回调常常晚到新人已经说了好几句话；现在挂在这里，号码一查到就补发，这个人
     * 先开口的话就在他那条消息之前补发——客户端总是先看到「进群」，再看到他说的话。
     */
    private final Map<String, JSONObject> parkedJoins = new ConcurrentHashMap<>();
    /** 挂起后隔这么久（毫秒）再查一次号码；第一次与 8 秒那次没查到就在后台重拉成员表。 */
    private static final long[] JOIN_RETRY_MS = {0, 500, 1_000, 2_000, 4_000, 8_000, 12_000, 20_000, 60_000};
    /** 挂这么久还没认出人就放弃，交给成员列表回调。 */
    private static final long JOIN_PARK_MS = 10 * 60_000L;
    private volatile Supplier<Collection<JSONObject>> pending = Collections::emptyList;
    private final Webhooks webhooks;

    // Server-side heartbeat counters, surfaced in /healthz. Application-level OP_PING answers
    // are handled in onText; these count the transport-level pings we initiate.
    private final AtomicLong emitted = new AtomicLong();
    private final AtomicLong convertNanos = new AtomicLong();
    private final AtomicLong deliveryNanos = new AtomicLong();
    private final AtomicLong maxConvertNanos = new AtomicLong();
    private final AtomicLong maxDeliveryNanos = new AtomicLong();
    private final AtomicLong pings = new AtomicLong();
    private final AtomicLong pongs = new AtomicLong();
    private final AtomicLong reaped = new AtomicLong();
    private volatile long lastPongMs;

    private static final AtomicLong PROCESS_EPOCH = new AtomicLong();

    private static long loadSessionEpoch() {
        long wall = Math.max(1L, System.currentTimeMillis() / 1000L);
        long previous = 0;
        File file = null;
        try {
            file = Paths.of("session-epoch");
            if (file.isFile()) {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
                    String line = br.readLine();
                    if (line != null) previous = Long.parseLong(line.trim());
                } catch (Throwable ignore) {}
            }
        } catch (Throwable ignore) {
            file = null;
        }
        long next = Math.max(wall, previous + 1);
        if (file != null) {
            try {
                File dir = file.getParentFile();
                if (dir != null && (dir.isDirectory() || dir.mkdirs())) {
                    File tmp = new File(dir, ".session-epoch-" + Math.abs(ThreadLocalRandom.current().nextInt()));
                    try (BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8))) {
                        bw.write(Long.toString(next));
                        bw.newLine();
                    }
                    if (!tmp.renameTo(file)) tmp.delete();
                }
            } catch (Throwable ignore) {}
        }
        return PROCESS_EPOCH.updateAndGet(v -> Math.max(v + 1, next));
    }

    String sessionId() { return session; }
    long sessionEpoch() { return sessionEpoch; }
    long currentSequence() { return sn.get(); }

    Events(Cfg cfg, Identity identity, Directory directory, MsgStore store, MessageFreshness freshness,
           Webhooks webhooks) {
        this.cfg = cfg;
        this.webhooks = webhooks;
        this.identity = identity;
        this.directory = directory;
        this.store = store;
        this.freshness = freshness;
    }

    /** 重连时要补给客户端的、还没处理的请求事件（好友申请、入群申请）。 */
    void pendingSource(Supplier<Collection<JSONObject>> source) { pending = source; }

    boolean hasClients() { return !identified.isEmpty(); }

    // ------------------------------------------------------------------ WebSocket

    void onOpen(WsConn conn) {
        Workers.start(Workers.IDENTIFY_TIMEOUT, () -> {
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException e) {
                return;
            }
            if (!identified.contains(conn) && !awaiting.containsKey(conn)) conn.closeWith(4004);
        });
    }

    void onText(WsConn conn, String text) {
        JSONObject msg;
        try {
            msg = new JSONObject(text);
        } catch (Throwable t) {
            return;
        }
        int op = msg.optInt("op", -1);
        JSONObject body = msg.optJSONObject("body");
        if (body == null) body = new JSONObject();
        try {
            if (op == OP_IDENTIFY) {
                identify(conn, body);
            } else if ((identified.contains(conn) || awaiting.containsKey(conn)) && op == OP_PING) {
                conn.send(frame(OP_PONG, new JSONObject()).toString());
            } else if ((identified.contains(conn) || awaiting.containsKey(conn)) && op == OP_PONG) {
                pongs.incrementAndGet();
                lastPongMs = System.currentTimeMillis();
            }
        } catch (Throwable t) {
            L.e("ws opcode " + op, t);
        }
    }

    void onClose(WsConn conn) {
        identified.remove(conn);
        awaiting.remove(conn);
    }

    /**
     * Answer IDENTIFY with READY, but only once the login is nameable.
     *
     * <p>READY carries the login a client latches onto and echoes back as {@code Satori-User-ID} on
     * every later request. Emitting it while QQ's account is still unknown advertises id {@code 0},
     * which the client then holds for the life of the connection; the login-header check rejects
     * every such request as addressed to a login we do not serve, so nothing can be sent until the
     * client reconnects. Hold READY until an account exists — it goes out on the next status tick
     * (see {@link #flushAwaiting}).
     */
    private static boolean tokenEquals(String expected, String given) {
        if (expected == null) expected = "";
        if (given == null) given = "";
        byte[] a = expected.getBytes(StandardCharsets.UTF_8);
        byte[] b = given.getBytes(StandardCharsets.UTF_8);
        if (a.length != b.length) return false;
        int diff = 0;
        for (int i = 0; i < a.length; i++) diff |= a[i] ^ b[i];
        return diff == 0;
    }

    private void identify(WsConn conn, JSONObject body) throws Exception {
        if (cfg.token != null && !cfg.token.isEmpty() && !tokenEquals(cfg.token, body.optString("token", ""))) {
            conn.closeWith(4004);
            return;
        }
        if (identity.selfUin() == 0) {
            awaiting.put(conn, body);
            return;
        }
        ready(conn, body);
    }

    private boolean replayAccepted(JSONObject identifyBody, long[] cursorOut) {
        Object raw = identifyBody.has("resume_after") ? identifyBody.opt("resume_after")
                : identifyBody.has("after_sequence") ? identifyBody.opt("after_sequence")
                : identifyBody.has("sn") ? identifyBody.opt("sn") : null;
        if (raw == null) return false;
        long cursor;
        try {
            if (raw instanceof Number n) cursor = n.longValue();
            else cursor = Long.parseLong(String.valueOf(raw).trim());
        } catch (Throwable t) {
            return false;
        }
        if (cursor < 0 || cursor > 9007199254740991L) return false;
        long current = sn.get();
        if (cursor > current) return false;
        String sid = identifyBody.optString("session_id", "");
        if (!sid.isEmpty() && !sid.equals(session)) return false;
        synchronized (recent) {
            if (!recent.isEmpty() && cursor < recent.peekFirst().sn() - 1) return false;
        }
        cursorOut[0] = cursor;
        return true;
    }

    private void ready(WsConn conn, JSONObject identifyBody) throws Exception {
        synchronized (lock) {
            if (identified.contains(conn)) return;
            long now = System.currentTimeMillis();
            JSONObject login = identity.loginFull();
            login.put("session_epoch", sessionEpoch);
            JSONObject cap = Capabilities.build();
            long[] cursor = new long[]{0};
            boolean hasCursor = (identifyBody.has("resume_after") && !identifyBody.isNull("resume_after"))
                    || (identifyBody.has("after_sequence") && !identifyBody.isNull("after_sequence"))
                    || (identifyBody.has("sn") && !identifyBody.isNull("sn"));
            boolean accepted = hasCursor && replayAccepted(identifyBody, cursor);
            JSONObject resume = new JSONObject()
                    .put("accepted", accepted)
                    .put("after_sequence", accepted ? cursor[0] : 0);
            if (!accepted) resume.put("reason", !hasCursor ? "fresh" : "session_or_gap");
            JSONObject payload = new JSONObject()
                    .put("ready", true)
                    .put("logins", new JSONArray().put(login))
                    .put("capabilities", cap)
                    .put("resume", resume);
            JSONObject body = new JSONObject()
                    .put("contract", "satori-link/v1")
                    .put("kind", "ready")
                    .put("layer", "standard")
                    .put("session", new JSONObject().put("id", session).put("epoch", sessionEpoch))
                    .put("sequence", sn.get())
                    .put("timestamp_ms", now)
                    .put("payload", payload)
                    .put("logins", new JSONArray().put(login))
                    .put("capabilities", cap)
                    .put("proxy_urls", new JSONArray())
                    .put("platform_extension", new JSONObject()
                            .put("session_id", session)
                            .put("sn", sn.get()));
            conn.send(frame(OP_READY, body).toString());
            if (accepted) replay(conn, cursor[0]);
            else for (JSONObject event : pending.get()) sendPending(conn, event);
            identified.add(conn);
        }
    }

    /** Deliver READY to the clients that identified before QQ could name its account. */
    void flushAwaiting() {
        if (awaiting.isEmpty() || identity.selfUin() == 0) return;
        for (Map.Entry<WsConn, JSONObject> entry : awaiting.entrySet()) {
            WsConn conn = entry.getKey();
            if (!awaiting.remove(conn, entry.getValue())) continue;
            try {
                ready(conn, entry.getValue());
            } catch (Throwable t) {
                L.e("deferred READY", t);
            }
        }
    }

    private void replay(WsConn conn, long afterSn) {
        List<Replay> snapshot;
        synchronized (recent) {
            snapshot = new ArrayList<>(recent);
        }
        for (Replay entry : snapshot) {
            if (entry.sn() <= afterSn) continue;
            try {
                conn.sendJsonBytes(entry.json());
            } catch (Throwable ignore) {
                // 这条连接写不出去了，由心跳回收
            }
        }
    }

    private static JSONObject frame(int op, JSONObject body) throws Exception {
        return new JSONObject().put("op", op).put("body", body == null ? JSONObject.NULL : body);
    }

    /** 已经序列化好的 body 直接拼进帧，省掉一次 JSONObject → String。 */
    private static String frameRaw(int op, String bodyJson) {
        return "{\"op\":" + op + ",\"body\":" + bodyJson + "}";
    }

    private static final byte[] EVENT_PREFIX = "{\"op\":0,\"body\":".getBytes(StandardCharsets.US_ASCII);

    /** 事件帧的 UTF-8 字节：前缀 + JSON body + '}'，不经过 String。 */
    private static byte[] eventFrame(byte[] bodyJson) {
        byte[] out = new byte[EVENT_PREFIX.length + bodyJson.length + 1];
        System.arraycopy(EVENT_PREFIX, 0, out, 0, EVENT_PREFIX.length);
        System.arraycopy(bodyJson, 0, out, EVENT_PREFIX.length, bodyJson.length);
        out[out.length - 1] = '}';
        return out;
    }

    // ------------------------------------------------------------------ 发布

    /** QQ 侧产生的事件（OneBot 形状）→ Satori 事件 → 广播。入群的去重按灰条自己的消息时间算。 */
    void emit(JSONObject ob) {
        emit(ob, ob == null ? 0 : ob.optLong("time") * 1000L);
    }

    /** 成员列表回调里的增减；{@code joinedAt} 是内核记的进群时刻（秒），读不到传 0。 */
    void emitMemberList(JSONObject ob, long joinedAt) {
        emit(ob, joinedAt > 0 ? joinedAt * 1000L : 0);
    }

    private void emit(JSONObject ob, long joinedAtMs) {
        if (parkJoin(ob)) return;
        long convertStart = System.nanoTime();
        JSONObject body;
        try {
            // 转换（读内核字段、拼 Satori JSON）放在全局投递锁之外：一条大消息或一次资料查询
            // 不该挡住其它会话的事件；锁里只剩「编号、序列化、入队」。
            releaseJoinsBefore(ob);
            directory.attachGroupName(ob);
            directory.attachMemberName(ob);
            body = Codec.promote(Codec.toSatoriEvent(ob, identity.loginSlim(), 0, identity.assetBase()));
            // 转换真的成功后才登记去重，避免一次临时异常把后续兜底也吞掉。
            if (body == null || !firstMemberChange(ob, joinedAtMs)) return;
        } catch (Throwable t) {
            L.e("emit event", t);
            return;
        }
        long convertN = System.nanoTime() - convertStart;
        long deliveryStart = System.nanoTime();
        try {
            emitSatori(body);
        } catch (Throwable t) {
            L.e("emitSatori", t);
            return;
        }
        long deliveryN = System.nanoTime() - deliveryStart;
        emitted.incrementAndGet();
        convertNanos.addAndGet(convertN);
        deliveryNanos.addAndGet(deliveryN);
        maxConvertNanos.accumulateAndGet(convertN, Math::max);
        maxDeliveryNanos.accumulateAndGet(deliveryN, Math::max);
    }

    /** 事件热路径的现场数字：转换与投递分开计时，调优时不必猜瓶颈在哪一段。 */
    JSONObject stats() throws Exception {
        long n = Math.max(1, emitted.get());
        int recentSize;
        synchronized (recent) { recentSize = recent.size(); }
        return new JSONObject()
                .put("sequence", sn.get())
                .put("emitted", emitted.get())
                .put("clients", identified.size())
                .put("replay", recentSize)
                .put("dropped", 0)
                .put("heartbeat_ms", cfg == null ? 15_000L : Math.max(1000L, cfg.heartbeatMs))
                .put("convert_avg_us", convertNanos.get() / n / 1000)
                .put("convert_max_us", maxConvertNanos.get() / 1000)
                .put("delivery_avg_us", deliveryNanos.get() / n / 1000)
                .put("delivery_max_us", maxDeliveryNanos.get() / 1000);
    }

    // ------------------------------------------------------------------ 认不出人的入群

    /** 认不出号码的入群通知：挂起并开始查号码。返回 true 表示已挂起、这次不发。 */
    private boolean parkJoin(JSONObject ob) {
        if (ob == null || !"group_increase".equals(ob.optString("notice_type"))) return false;
        String uid = ob.optString("member_uid", "");
        if (ob.optLong("user_id") != 0) {
            ob.remove("member_uid");
            return false;
        }
        long group = ob.optLong("group_id");
        if (uid.isEmpty() || group == 0) return true;
        long now = System.currentTimeMillis();
        parkedJoins.values().removeIf(old -> now - old.optLong("_parked_at") > JOIN_PARK_MS);
        String key = group + ":" + uid;
        try {
            ob.put("_parked_at", now);
        } catch (Exception ignore) {
            // 记不下时刻也照样挂
        }
        if (parkedJoins.putIfAbsent(key, ob) != null) return true;
        L.i("join " + group + " uid " + uid + " parked until its uin resolves");
        for (int i = 0; i < JOIN_RETRY_MS.length; i++) {
            boolean refresh = JOIN_RETRY_MS[i] == 0 || JOIN_RETRY_MS[i] == 8_000;
            Workers.scheduler().schedule(() -> {
                if (!parkedJoins.containsKey(key)) return;
                long uin = directory.memberUin(group, uid, refresh);
                if (uin != 0) releaseJoin(key, uin);
            }, JOIN_RETRY_MS[i], TimeUnit.MILLISECONDS);
        }
        return true;
    }

    /** 补发一条挂起的入群；已经被别的路发过（成员列表回调）的由 {@link #firstMemberChange} 去重。 */
    private void releaseJoin(String key, long uin) {
        JSONObject ob = parkedJoins.remove(key);
        if (ob == null) return;
        try {
            ob.put("user_id", uin);
            ob.remove("member_uid");
            ob.remove("_parked_at");
        } catch (Exception e) {
            return;
        }
        L.i("join " + key + " resolved to " + uin);
        emit(ob);
    }

    /**
     * 有群消息或退群要发：同群挂着的新人号码已经认得了（发消息的人 Convert 刚学过 uid），先把
     * 入群补发出去；退群的人还挂着就直接作废，免得退群之后才冒出一条「进群」。
     */
    private void releaseJoinsBefore(JSONObject ob) {
        if (parkedJoins.isEmpty() || ob == null) return;
        long group = ob.optLong("group_id");
        if (group == 0) return;
        String prefix = group + ":";
        boolean removed = "group_decrease".equals(ob.optString("notice_type"));
        long leaving = removed ? ob.optLong("user_id") : 0;
        // 先把能认出来的都摘下来，再逐条投递：releaseJoin 会回到 emit，而 emit 又会调用本方法；
        // 边遍历边递归投递时，一次进来几十个新人就能把栈打穿。
        Map<String, Long> ready = new LinkedHashMap<>();
        for (String key : new ArrayList<>(parkedJoins.keySet())) {
            if (!key.startsWith(prefix)) continue;
            long uin = store.uinOf(key.substring(prefix.length()));
            if (uin == 0) continue;
            if (removed && uin == leaving) parkedJoins.remove(key);
            else if (parkedJoins.remove(key) != null) ready.put(key, uin);
        }
        for (Map.Entry<String, Long> entry : ready.entrySet()) releaseJoin(entry.getKey(), entry.getValue());
    }

    private static String eventId(JSONObject body, long sequence) {
        JSONObject login = body.optJSONObject("login");
        String platform = login == null ? Identity.PLATFORM : login.optString("platform", Identity.PLATFORM);
        JSONObject user = login == null ? null : login.optJSONObject("user");
        String self = user == null ? "" : user.optString("id", "");
        String id = platform + ":" + self + ":" + sequence + ":" + body.optString("type", "event");
        return id;
    }

    private static void stampEvent(JSONObject body, long sequence, long timestamp, String session, long epoch)
            throws Exception {
        body.put("sn", sequence)
                .put("contract", "satori-link/v1")
                .put("kind", "event")
                .put("layer", "standard")
                .put("event_id", eventId(body, sequence))
                .put("session", new JSONObject().put("id", session).put("epoch", epoch))
                .put("sequence", sequence)
                .put("timestamp_ms", timestamp);
    }

    void emitSatori(JSONObject body) throws Exception {
        synchronized (lock) {
            long n = sn.incrementAndGet();
            long timestamp = body.optLong("timestamp", System.currentTimeMillis());
            stampEvent(body, n, timestamp, session, sessionEpoch);
            freshness.observe(body);
            byte[] bodyJson = Json.bytes(body);
            byte[] frame = eventFrame(bodyJson);
            synchronized (recent) {
                recent.addLast(new Replay(n, frame));
                while (recent.size() > REPLAY_BUFFER) recent.removeFirst();
            }
            for (WsConn c : identified) c.sendJsonBytes(frame);
            if (!webhooks.isEmpty()) webhooks.deliver(OP_EVENT, new String(bodyJson, StandardCharsets.UTF_8));
        }
    }

    /**
     * Pending requests are connection-local (not replayable), but their sequence numbers share the
     * same clock as broadcast events. Allocate only after conversion and under the delivery lock,
     * otherwise a concurrent broadcast can arrive with a smaller sn.
     */
    void sendPending(WsConn conn, JSONObject ob) {
        synchronized (lock) {
            try {
                JSONObject body = Codec.promote(Codec.toSatoriEvent(ob, identity.loginSlim(), 0, identity.assetBase()));
                if (body == null) return;
                long n = sn.incrementAndGet();
                long timestamp = body.optLong("timestamp", System.currentTimeMillis());
                stampEvent(body, n, timestamp, session, sessionEpoch);
                conn.sendJsonBytes(eventFrame(Json.bytes(body)));
            } catch (Throwable t) {
                L.e("pending request delivery", t);
            }
        }
    }

    /**
     * 成员增减只按群、成员、方向去重，与事件来自哪条内核回调无关。
     *
     * @param joinedAtMs 这个人这次进群的时刻（毫秒）；0 按现在算
     */
    boolean firstMemberChange(JSONObject ob, long joinedAtMs) {
        synchronized (memberLock) {
            return firstMemberChangeLocked(ob, joinedAtMs);
        }
    }

    private boolean firstMemberChangeLocked(JSONObject ob, long joinedAtMs) {
        if (ob == null) return true;
        String type = ob.optString("notice_type", "");
        boolean joined = "group_increase".equals(type);
        if (!joined && !"group_decrease".equals(type)) return true;
        long group = ob.optLong("group_id");
        long user = ob.optLong("user_id");
        if (group == 0 || user == 0) return true;
        String member = group + ":" + user;
        if (lastJoins.size() > 8000 || lastLeaves.size() > 8000) {
            lastJoins.clear();
            lastLeaves.clear();
        }
        if (!joined) return lastLeaves.add(member);
        long since = joinedAtMs > 0 ? joinedAtMs : System.currentTimeMillis();
        Long until = lastJoins.get(member);
        if (until != null && until >= since) return false;
        lastLeaves.remove(member);
        lastJoins.put(member, since + JOIN_SAME_SLACK_MS);
        return true;
    }

    /** 一次撤回的通知；同一条消息的撤回从多路回调进来，只推第一次。 */
    void recalled(boolean group, long peer, long user, long operator, int storeId, long qqMsgId) {
        if (qqMsgId == 0 && storeId != 0) {
            MsgStore.Rec rec = store.get(storeId);
            if (rec != null) qqMsgId = rec.msgId;
        }
        long key = qqMsgId != 0 ? qqMsgId : storeId;
        if (key != 0 && !firstRecall(key)) return;
        try {
            emit(Notices.recall(identity.selfUin(), System.currentTimeMillis() / 1000, group, peer, user,
                    operator, storeId, qqMsgId));
            store.touchChannel(group ? QQClient.CT_GROUP : QQClient.CT_C2C, peer, "");
        } catch (Throwable t) {
            L.e("emitRecall", t);
        }
    }

    /** 这条撤回是第一次见到吗。 */
    boolean firstRecall(long key) {
        boolean first = seenRecalls.add(key);
        if (seenRecalls.size() > 8000) seenRecalls.clear();
        return first;
    }

    /** 群（及它唯一的频道）新增、更新或移除：连着两条事件一起推；3 秒内的重复通知只算一次。 */
    void guildChanged(String suffix, long groupId, String name) throws Exception {
        long now = System.currentTimeMillis();
        Long previous = recentGuildChanges.put(suffix + ":" + groupId + ":" + (name == null ? "" : name), now);
        if (previous != null && now - previous < 3000) return;
        if (recentGuildChanges.size() > 1000) recentGuildChanges.clear();
        JSONObject guild = Codec.guild(groupId, name);
        emitSatori(new JSONObject()
                .put("sn", 0)
                .put("type", "guild-" + suffix)
                .put("timestamp", now)
                .put("login", identity.loginSlim())
                .put("guild", guild));
        emitSatori(new JSONObject()
                .put("sn", 0)
                .put("type", "channel-" + suffix)
                .put("timestamp", now)
                .put("login", identity.loginSlim())
                .put("guild", guild)
                .put("channel", Codec.channel(QQClient.CT_GROUP, groupId, name).put("parent_id", String.valueOf(groupId))));
    }

    /**
     * 群里有人身份变了：{@code guild-member-updated}，成员资源里带着新身份。
     * 接收方据此换掉记着的身份（acumen 的入群验证靠它判断罚不罚得动人）。
     */
    void memberRoleChanged(long groupId, long uin, String role) throws Exception {
        JSONObject user = Codec.user(uin, "", "");
        emitSatori(new JSONObject()
                .put("sn", 0)
                .put("type", "guild-member-updated")
                .put("timestamp", System.currentTimeMillis())
                .put("login", identity.loginSlim())
                .put("guild", Codec.guild(groupId, ""))
                .put("channel", Codec.channel(QQClient.CT_GROUP, groupId, "").put("parent_id", String.valueOf(groupId)))
                .put("user", user)
                .put("member", new JSONObject()
                        .put("user", user)
                        .put("roles", new JSONArray().put(new JSONObject().put("id", role).put("name", role))))
                .put("_type", "satori-qq/role")
                .put("_data", new JSONObject().put("role", role)));
    }

    void loginUpdated() {
        synchronized (lock) {
            try {
                long now = System.currentTimeMillis();
                long n = sn.incrementAndGet();
                JSONObject body = new JSONObject()
                        .put("timestamp", now)
                        .put("type", "login-updated")
                        .put("login", identity.loginFull().put("session_epoch", sessionEpoch));
                stampEvent(body, n, now, session, sessionEpoch);
                byte[] bodyJson = Json.bytes(body);
                byte[] json = eventFrame(bodyJson);
                for (WsConn c : identified) c.sendJsonBytes(json);
                if (!webhooks.isEmpty()) webhooks.deliver(OP_EVENT, new String(bodyJson, StandardCharsets.UTF_8));
            } catch (Throwable t) {
                L.e("login-updated", t);
            }
        }
    }

    /**
     * 换号：旧账号的重放缓冲与去重表一并作废，{@code clearOthers} 在同一把锁里清掉别处的缓存，
     * 然后通知并断开所有客户端，让它们重连后拿到带新账号的 READY。
     */
    void accountChanged(Runnable clearOthers) {
        synchronized (lock) {
            synchronized (recent) {
                recent.clear();
            }
            seenRecalls.clear();
            lastJoins.clear();
            lastLeaves.clear();
            recentGuildChanges.clear();
            clearOthers.run();
            loginUpdated();
            for (WsConn c : new ArrayList<>(identified)) closeQuietly(c);
            identified.clear();
            for (WsConn c : new ArrayList<>(awaiting.keySet())) closeQuietly(c);
            awaiting.clear();
        }
    }

    private static void closeQuietly(WsConn conn) {
        try {
            conn.sendClose();
        } catch (Throwable ignore) {
            // 对端已经走了
        }
    }

    // ------------------------------------------------------------------ 心跳

    /**
     * Transport heartbeat: ping every attached client and reap the ones that stopped answering.
     *
     * <p>Satori clients answer WebSocket pings in the protocol library, so a missing pong is not
     * client misbehaviour — it is a half-open socket (NAT timeout, radio loss, frozen peer) that
     * would otherwise sit in {@link #identified} forever and swallow events. Timeout is two
     * heartbeat periods so a single dropped frame does not drop a healthy client.
     */
    void heartbeat(long now, long interval) {
        long timeout = Math.max(2 * interval, 30_000L);
        for (WsConn c : identified) {
            long idle = now - c.lastInboundMs();
            if (idle > timeout) {
                reaped.incrementAndGet();
                L.i("heartbeat: dropping client idle " + (idle / 1000) + "s");
                identified.remove(c);
                c.closeWith(4008);
                continue;
            }
            if (c.lastPingMs() > 0 && c.lastInboundMs() >= c.lastPingMs()) pongs.incrementAndGet();
            c.markPing();
            try {
                c.send(frame(OP_PING, new JSONObject().put("interval_ms", interval)).toString());
            } catch (Exception ignore) {}
            pings.incrementAndGet();
        }
    }

    JSONObject heartbeatStats() throws Exception {
        return new JSONObject()
                .put("enabled", cfg == null || cfg.heartbeat)
                .put("interval_ms", cfg == null ? 15_000L : Math.max(1000L, cfg.heartbeatMs))
                .put("pings", pings.get())
                .put("pongs", pongs.get())
                .put("reaped", reaped.get())
                .put("last_pong_ms", lastPongMs);
    }
}

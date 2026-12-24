package com.satori.qq.core;

import com.satori.qq.L;
import com.satori.qq.qq.Convert;
import com.satori.qq.qq.Media;
import com.satori.qq.qq.QQClient;
import com.satori.qq.qq.Ref;
import com.satori.qq.satori.Codec;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 读消息：{@code message.get}、{@code message.list}、聊天截图，以及把内核记录或本地快照补成
 * 事件形状的那些整形函数。
 */
final class History {
    /** 一页历史里的一条：整形好的条目，加上排序与游标要用的内核字段。 */
    private static final class Row {
        final JSONObject item;
        final long msgId, time, seq;
        final String text;
        Row(JSONObject item, long msgId, long time, long seq, String text) {
            this.item = item; this.msgId = msgId; this.time = time; this.seq = seq; this.text = text;
        }
        JSONObject item() { return item; }
        long msgId() { return msgId; }
        long time() { return time; }
        long seq() { return seq; }
        String text() { return text; }
    }

    /** 一次翻页过程中攒下的东西。 */
    private static final class Page {
        final List<Row> rows = new ArrayList<>();
        final Map<String, String> texts = new HashMap<>();
    }

    private final QQClient qq;
    private final MsgStore store;
    private final Convert conv;
    private final Identity identity;
    private final Directory directory;
    private final Lookup lookup;
    private final Resources resources;
    /**
     * 历史页里内核给出的 CQ 文本快照，{@code message.get} 在记录空壳时拿它兜底。
     * 多个频道的列表页可以并发进行，所以这里是合并而不是整份替换；上限防止长期运行时攒满。
     */
    private final Map<String, String> recentTexts = new ConcurrentHashMap<>();
    private static final int RECENT_TEXTS = 8192;

    // ---- 全库全文检索（QQ 本地 FTS 索引） ----
    /** 检索并发度：每个会话一次内核查询，太少了扫不完全部群，太多了会挤占 QQ 自己的搜索。 */
    private static final int FTS_WORKERS = 6;
    /** 全库检索最多扫多少个会话；最近会话排前面，后面按群、好友补齐。 */
    private static final int FTS_MAX_TARGETS = 128;
    private static final int FTS_PAGE = 50;
    private static final long FTS_CALL_TIMEOUT_MS = 4000L;
    private static final long FTS_ALL_BUDGET_MS = 8000L;
    private static final long FTS_SESSION_TTL_MS = 120_000L;
    private static final int FTS_SESSIONS = 16;
    private static final AtomicInteger FTS_THREADS = new AtomicInteger();
    private final ExecutorService ftsPool = Executors.newFixedThreadPool(FTS_WORKERS, r -> {
        Thread t = new Thread(r, "pool-2-thread-" + (FTS_THREADS.incrementAndGet() % 100));
        t.setDaemon(true);
        return t;
    });

    /** 一个检索目标：chatType + 内核要的 peerUid（群号字符串，或私聊 uid）。 */
    private static final class Target {
        final int chatType;
        final String peerUid;
        final long peerUin;
        Target(int chatType, String peerUid, long peerUin) {
            this.chatType = chatType; this.peerUid = peerUid; this.peerUin = peerUin;
        }
        int chatType() { return chatType; }
        String peerUid() { return peerUid; }
        long peerUin() { return peerUin; }
    }

    /** 一页还没发完的检索结果；{@code next} 带着它继续翻，不用重跑整个查询。 */
    private static final class FtsSession {
        final String token = UUID.randomUUID().toString();
        final String keyword;
        final Target target;
        final int fields;
        int searchedChats;
        final long user;
        final long before;
        final long after;
        final boolean kernel;
        boolean chats;
        final Set<String> seenTargets = new HashSet<>();
        final List<JSONObject> items = new ArrayList<>();
        int cursor;
        int searchId;
        boolean hasMore;
        volatile long at = System.currentTimeMillis();
        FtsSession(String keyword, Target target, int fields, int searchedChats,
                   long user, long before, long after, boolean kernel) {
            this.keyword = keyword;
            this.target = target;
            this.fields = fields;
            this.searchedChats = searchedChats;
            this.user = user;
            this.before = before;
            this.after = after;
            this.kernel = kernel;
        }
    }
    private final Map<String, FtsSession> ftsSessions = new ConcurrentHashMap<>();

    History(QQClient qq, MsgStore store, Convert conv, Identity identity, Directory directory,
            Lookup lookup, Resources resources) {
        this.qq = qq;
        this.store = store;
        this.conv = conv;
        this.identity = identity;
        this.directory = directory;
        this.lookup = lookup;
        this.resources = resources;
    }

    void reset() {
        recentTexts.clear();
        for (FtsSession session : new ArrayList<>(ftsSessions.values())) dropSession(session);
        ftsSessions.clear();
    }

    // ------------------------------------------------------------------ message.get

    JSONObject message(JSONObject p) throws Exception {
        MsgStore.Rec rec = lookup.requireInChannel(p);
        JSONObject ob = onebot(rec.id);
        JSONObject ev = Codec.toSatoriEvent(ob.put("post_type", "message").put("self_id", identity.selfUin()),
                identity.loginSlim(), 0, identity.assetBase());
        JSONObject msg = ev == null ? null : ev.optJSONObject("message");
        if (msg == null) return new JSONObject();
        if (msg.optString("content", "").isEmpty()) {
            String text = snapshotContent(msg.optString("id", ""), rec);
            if (!text.isEmpty()) msg.put("content", text);
        }
        if (rec.msgTime > 0) msg.put("created_at", rec.msgTime * 1000L);
        return msg;
    }

    /** 一条本地登记过的消息，整形成 OneBot 风格的消息 JSON（Satori 事件由它再转一道）。 */
    JSONObject onebot(int messageId) throws Exception {
        MsgStore.Rec r = store.get(messageId);
        if (r == null) throw ApiError.notFound("message not found: " + messageId);
        String peer = r.peer();
        String liveText = qq.peekRecordText(r.msgRecord);
        if (r.msgId != 0 && (r.msgRecord == null || !hasContent(r.msgRecord))) {
            Object fetched = qq.fetchRecord(r.chatType, peer, r.msgId);
            String fetchedText = qq.peekRecordText(fetched);
            if (fetched != null && (r.msgRecord == null || !fetchedText.isEmpty())) {
                r.msgRecord = fetched;
                if (!fetchedText.isEmpty()) liveText = fetchedText;
            }
        }
        if ((liveText == null || liveText.isEmpty()) && r.msgId != 0 && (r.content == null || r.content.isEmpty())) {
            Object dbRec = findInDatabase(r.chatType, peer, r.msgId);
            if (dbRec != null) {
                r.msgRecord = dbRec;
                liveText = qq.peekRecordText(dbRec);
            }
        }
        if (!liveText.isEmpty() && (r.content == null || r.content.isEmpty())) {
            r.content = liveText;
            r.plainCache = null;
            r.lowerCache = null;
        }
        JSONObject ev = r.msgRecord == null ? null : conv.recordToEvent(r.msgRecord, 0);
        if (ev != null) fillEmptyText(ev, r.msgRecord);
        if (ev == null || "notice".equals(ev.optString("post_type"))) ev = fromStored(r);
        if (ev == null) throw ApiError.failed("cannot render message");

        String mid = Codec.publicMessageId(ev);
        if (mid.isEmpty() && r.msgId != 0) mid = String.valueOf(r.msgId);
        if (mid.isEmpty()) mid = String.valueOf(messageId);
        long when = r.msgTime > 0 ? r.msgTime : Codec.eventTime(ev);
        if (when <= 0 && r.msgRecord != null) {
            when = qq.ref.getLong(Convert.unwrapRecord(r.msgRecord), "msgTime");
            if (when > 10_000_000_000L) when /= 1000L;
        }
        if (when > 0) r.msgTime = when;

        JSONObject d = new JSONObject().put("time", when);
        if (when > 0) d.put("msg_time", String.valueOf(when));
        d.put("message_type", ev.optString("message_type"))
                .put("message_id", mid)
                .put("real_id", mid);
        if (ev.has("qq_msg_id")) d.put("qq_msg_id", ev.opt("qq_msg_id"));
        else if (r.msgId != 0) d.put("qq_msg_id", r.msgId);
        d.put("user_id", ev.optLong("user_id", r.senderUin));
        if (ev.has("group_id") || r.chatType == QQClient.CT_GROUP) {
            d.put("group_id", ev.optLong("group_id", r.peerUin));
            directory.attachGroupName(d);
        }
        d.put("sender", ev.optJSONObject("sender")).put("message", ev.optJSONArray("message"));
        String text = ev.optString("raw_message", "");
        if (text.isEmpty()) text = snapshotText(mid, r);
        if (!text.isEmpty()) {
            d.put("raw_message", text);
            JSONArray segments = d.optJSONArray("message");
            if (segments == null || segments.length() == 0) {
                try {
                    d.put("message", Codec.cqToSegments(text));
                } catch (Exception ignore) {
                    // 转不出消息段就只留 raw_message
                }
            }
            if (r.content == null || r.content.isEmpty()) {
                r.content = text;
                r.plainCache = null;
                r.lowerCache = null;
            }
        }
        return d;
    }

    private Object findInDatabase(int chatType, String peer, long msgId) {
        if (msgId == 0 || peer == null || peer.isEmpty()) return null;
        try {
            QQClient.MsgListResult db = qq.getLatestDbMsgs(chatType, peer, 40);
            if (db == null || db.records == null) return null;
            for (Object rec : db.records) {
                if (rec == null) continue;
                Object inner = Convert.unwrapRecord(rec);
                if (Ref.asLong(qq.ref.get(inner, "msgId")) == msgId) return inner;
            }
        } catch (Throwable ignore) {
            // 数据库里找不到就当没有
        }
        return null;
    }

    /** 记录里除了空文本之外有没有实质内容（有元素就是有）。 */
    private boolean hasContent(Object rec) {
        try {
            if (!(qq.ref.get(rec, "elements") instanceof List<?> elements)) return false;
            for (Object e : elements) {
                if (e == null) continue;
                int type = Ref.asInt(qq.ref.get(e, "elementType"));
                if (type == 1) {
                    Object text = qq.ref.get(e, "textElement");
                    String content = text == null ? "" : Ref.asStr(qq.ref.get(text, "content"));
                    if (content != null && !content.isEmpty()) return true;
                } else if (type != 0) {
                    return true;
                }
            }
        } catch (Throwable ignore) {
            // 读不出元素就当没有内容
        }
        return false;
    }

    // ------------------------------------------------------------------ message.list

    JSONObject list(JSONObject p) throws Exception {
        String channelId = p.optString("channel_id", "");
        if (channelId.isEmpty() || Codec.channelPeer(channelId) == 0) {
            throw ApiError.badRequest("missing or invalid channel_id");
        }
        int limit = Math.max(1, Math.min(100, p.optInt("limit", 20)));
        long next = Ids.parse(p.optString("next", "0"));
        String direction = p.optString("direction", "before").toLowerCase(Locale.ROOT);
        String order = p.optString("order", "asc").toLowerCase(Locale.ROOT);
        if (!Arrays.asList("before", "after", "around").contains(direction)) throw ApiError.badRequest("invalid direction");
        if (!Arrays.asList("asc", "desc").contains(order)) throw ApiError.badRequest("invalid order");
        if (next == 0 && !"before".equals(direction)) throw ApiError.badRequest("direction requires next cursor");
        boolean group = !Codec.isPrivateChannel(channelId);
        long peer = Codec.channelPeer(channelId);

        Page page = new Page();
        if ("around".equals(direction)) {
            int older = Math.max(1, limit / 2);
            collect(group, peer, next, older, true, "before", page);
            collect(group, peer, next, Math.max(1, limit - older), false, "after", page);
        } else {
            collect(group, peer, next, limit, "before".equals(direction), direction, page);
        }
        if (!page.texts.isEmpty()) {
            if (recentTexts.size() > RECENT_TEXTS) recentTexts.clear();
            recentTexts.putAll(page.texts);
        }

        List<Row> sorted = new ArrayList<>(page.rows);
        sorted.sort(Comparator.comparingLong(Row::seq));
        if (sorted.size() > limit) {
            int from = "after".equals(direction) ? 0 : sorted.size() - limit;
            sorted = new ArrayList<>(sorted.subList(from, from + limit));
        }
        if ("desc".equals(order)) Collections.reverse(sorted);

        JSONArray data = new JSONArray();
        long minSeq = Long.MAX_VALUE, maxSeq = 0;
        for (Row row : sorted) {
            JSONObject item = row.item();
            item.put("post_type", "message").put("self_id", identity.selfUin());
            if (group) {
                item.put("group_id", peer);
                directory.attachGroupName(item);
                if (item.optLong("user_id", 0) == 0) {
                    JSONObject sender = item.optJSONObject("sender");
                    if (sender != null) item.put("user_id", sender.optLong("user_id", 0));
                }
            } else if (item.optLong("user_id", 0) == 0) {
                item.put("user_id", peer);
            }
            JSONObject ev = Codec.toSatoriEvent(item, identity.loginSlim(), 0, identity.assetBase());
            JSONObject src = ev == null ? null : ev.optJSONObject("message");
            if (src == null) continue;
            JSONObject msg = Json.copy(src);
            if (msg.optString("content", "").isEmpty() && !row.text().isEmpty()) {
                msg.put("content", Codec.fromCqText(row.text(), identity.assetBase()));
            }
            if (msg.optString("content", "").isEmpty()) {
                String text = snapshotContent(String.valueOf(row.msgId()), store.getByMsgId(row.msgId()));
                if (!text.isEmpty()) msg.put("content", text);
            }
            if (row.time() > 0) msg.put("created_at", row.time() * 1000L);
            // QQ NT history cursor, also used by the bounded screenshot range reader.
            msg.put("message_seq", row.seq());
            data.put(msg);
            if (row.seq() > 0) {
                minSeq = Math.min(minSeq, row.seq());
                maxSeq = Math.max(maxSeq, row.seq());
            }
        }
        JSONObject out = new JSONObject().put("data", data);
        if (maxSeq > 0) {
            if ("around".equals(direction)) {
                out.put("prev", String.valueOf(minSeq)).put("next", String.valueOf(maxSeq));
            } else {
                String cursor = String.valueOf("before".equals(direction) ? minSeq : maxSeq);
                out.put("prev", cursor).put("next", cursor);
            }
        }
        return out;
    }

    private void collect(boolean group, long peer, long cursor, int count, boolean queryOrder,
                         String direction, Page page) throws Exception {
        if (group) {
            if (peer == 0) throw ApiError.badRequest("missing group_id");
            collect(qq.getHistory(QQClient.CT_GROUP, String.valueOf(peer), cursor, count, queryOrder),
                    cursor, direction, QQClient.CT_GROUP, peer, String.valueOf(peer), page);
        } else {
            if (peer == 0) throw ApiError.badRequest("missing user_id");
            String uid = directory.uidFor(0, peer);
            collect(qq.getHistory(QQClient.CT_C2C, uid, cursor, count, queryOrder),
                    cursor, direction, QQClient.CT_C2C, peer, uid, page);
        }
    }

    private void collect(QQClient.MsgListResult hist, long cursorSeq, String direction, int chatType,
                         long peerUin, String peerUid, Page page) throws Exception {
        if (hist.timedOut) throw ApiError.failed(hist.describe());
        if (chatType == QQClient.CT_GROUP) qq.ensureGroupMembers(peerUin);
        int collected = 0;
        int skipped = 0;
        if (hist.records != null) {
            for (Object rec : hist.records) {
                Object inner = Convert.unwrapRecord(rec);
                long recId = inner == null ? 0 : qq.ref.getLong(inner, "msgId");
                long recTime = inner == null ? 0 : qq.ref.getLong(inner, "msgTime");
                if (recTime > 10_000_000_000L) recTime /= 1000L;
                long recSeq = inner == null ? 0 : qq.ref.getLong(inner, "msgSeq");
                JSONObject ev = conv.recordToEvent(rec, 0);
                if (ev == null) {
                    if (++skipped == 1 && rec != null) L.e("recordToEvent skip class=" + rec.getClass().getName(), null);
                    continue;
                }
                fillEmptyText(ev, rec);
                fillEmptyTextFromMap(ev, hist);
                JSONObject item = entry(ev, cursorSeq, direction);
                if (item == null) continue;
                String text = hist.texts.get(recId != 0 ? String.valueOf(recId) : String.valueOf(item.opt("message_id")));
                if (text == null) text = hist.texts.get(item.optString("message_id", ""));
                mergePlainText(item, text);
                page.rows.add(new Row(item, recId, recTime, recSeq, text == null ? "" : text));
                collected++;
            }
        }
        if (collected == 0 && (hist.records == null || hist.records.isEmpty())) {
            // 内核一条都没给：退到本进程登记过的这几条。若内核给了记录但都渲染不出，
            // 说明这一页确实取到了、只是内容不可读；再用本地环补会把游标悄悄带偏。
            for (MsgStore.Rec rec : store.listPeer(chatType, peerUin, peerUid, 20)) {
                JSONObject ev = rec.msgRecord == null ? null : conv.recordToEvent(rec.msgRecord, 0);
                if (ev == null || "notice".equals(ev.optString("post_type"))) ev = fromStored(rec);
                if (ev == null) continue;
                JSONObject item = entry(ev, cursorSeq, direction);
                if (item == null) continue;
                page.rows.add(new Row(item, rec.msgId, rec.msgTime, rec.msgSeq, rec.content == null ? "" : rec.content));
                collected++;
            }
        }
        if (collected == 0 && !hist.ok()) throw ApiError.failed("history failed: " + hist.describe());
        page.texts.putAll(hist.texts);
        persistTexts(hist, chatType, peerUin, peerUid);
    }

    /**
     * 内核文本索引只有纯文本。item 已有消息段（图文混排、引用、语音等）时保留原段，
     * 只补空的 raw_message；不能拿纯文本整段覆盖，否则混排消息会只剩文字。
     */
    static void mergePlainText(JSONObject item, String text) throws Exception {
        if (text == null) return;
        if (item.optString("raw_message", "").isEmpty()) item.put("raw_message", text);
        JSONArray segs = item.optJSONArray("message");
        if (segs == null || segs.length() == 0) item.put("message", Json.textSegments(text));
    }

    /** 事件 → 历史条目；通知不是消息，游标之外的也不要。 */
    private JSONObject entry(JSONObject ev, long cursorSeq, String direction) throws Exception {
        if (ev == null || "notice".equals(ev.optString("post_type"))) return null;
        long seq = ev.optLong("message_seq");
        if (cursorSeq > 0 && "before".equals(direction) && seq >= cursorSeq) return null;
        if (cursorSeq > 0 && "after".equals(direction) && seq <= cursorSeq) return null;
        ev.put("self_id", identity.selfUin());
        long uid = ev.optLong("user_id", 0);
        if (uid == 0) {
            JSONObject sender = ev.optJSONObject("sender");
            if (sender != null) uid = sender.optLong("user_id", 0);
        }
        String mid = Codec.publicMessageId(ev);
        if (mid.isEmpty()) mid = String.valueOf(ev.opt("message_id"));
        JSONObject item = new JSONObject()
                .put("time", ev.optLong("time"))
                .put("msg_time", ev.optString("msg_time", ev.optString("time", "")))
                .put("message_type", ev.optString("message_type"))
                .put("message_id", mid)
                .put("real_id", mid)
                .put("message_seq", seq)
                .put("user_id", uid)
                .put("sender", ev.optJSONObject("sender"))
                .put("message", ev.optJSONArray("message"))
                .put("raw_message", ev.optString("raw_message"));
        if (ev.has("qq_msg_id")) item.put("qq_msg_id", ev.opt("qq_msg_id"));
        if (ev.has("group_id")) {
            item.put("group_id", ev.optLong("group_id"));
            directory.attachGroupName(item);
        }
        return item;
    }

    /** 内核历史给了文本的消息，登记进本地存储，之后 {@code message.get} 还认得。 */
    private void persistTexts(QQClient.MsgListResult hist, int chatType, long peerUin, String peerUid) {
        if (hist == null || hist.texts == null || hist.texts.isEmpty()) return;
        for (Map.Entry<String, String> entry : hist.texts.entrySet()) {
            String text = entry.getValue();
            long id = Ids.parse(entry.getKey());
            if (text == null || text.isEmpty() || id == 0) continue;
            MsgStore.Rec rec = store.getByMsgId(id);
            if (rec == null) {
                rec = new MsgStore.Rec();
                rec.chatType = chatType;
                rec.peerUin = peerUin;
                rec.peerUid = peerUid;
                rec.msgId = id;
                rec.content = text;
                store.put(rec);
            } else if (rec.content == null || rec.content.isEmpty()) {
                rec.content = text;
                rec.contentIsElements = false;
                rec.plainCache = null;
                rec.lowerCache = null;
            }
        }
    }

    // ------------------------------------------------------------------ 消息检索

    /**
     * {@code internal/message_search}：在本进程见过的消息里按关键词找。
     *
     * <p>客户端的记录库是它自己的事；这一端从开机起看过的每一条都在 {@link MsgStore} 的
     * 环里，最多四千条。智能体问「之前谁提过这个」「上午那句在哪」时，这是唯一一条不依赖
     * 客户端存档的检索路径。只读，按消息时间倒序，最多五十条。</p>
     *
     * <p>参数：{@code keyword}（必填）、{@code channel_id}（或 {@code guild_id}，省略则全库）、
     * {@code user_id}、{@code before} / {@code after}（unix 秒）、{@code limit}。</p>
     */
    JSONObject search(JSONObject p) throws Exception {
        String next = p.optString("next", "").trim();
        if (!next.isEmpty()) {
            int limit = Math.min(Math.max(p.optInt("limit", 20), 1), 50);
            FtsSession session = ftsSessions.get(next.startsWith("fts:") ? next.substring(4) : next);
            if (session == null || System.currentTimeMillis() - session.at > FTS_SESSION_TTL_MS) {
                if (session != null) dropSession(session);
                throw ApiError.badRequest("unknown or expired next token");
            }
            return serveSession(session, limit);
        }
        String keyword = p.optString("keyword", p.optString("query", "")).trim();
        if (keyword.isEmpty()) throw ApiError.badRequest("missing keyword");
        if (keyword.length() > 64) throw ApiError.badRequest("keyword too long (max 64)");
        String channel = p.optString("channel_id", "").trim();
        if (channel.isEmpty()) channel = p.optString("guild_id", "").trim();
        long peer = channel.isEmpty() ? 0 : Codec.channelPeer(channel);
        if (!channel.isEmpty() && peer == 0) throw ApiError.badRequest("invalid channel_id");
        long before = p.optLong("before", 0);
        long after = p.optLong("after", 0);
        long user = p.optLong("user_id", 0);
        int limit = Math.min(Math.max(p.optInt("limit", 20), 1), 50);
        String mode = p.optString("mode", "auto").toLowerCase(Locale.ROOT);
        if (!Arrays.asList("auto", "kernel", "local").contains(mode)) throw ApiError.badRequest("invalid mode");
        int fields = Math.max(0, p.optInt("search_fields", p.optInt("fields", 3)));
        List<String> words = keywordWords(keyword);

        long started = System.nanoTime();
        Target one = null;
        if (!channel.isEmpty()) {
            if (Codec.isPrivateChannel(channel)) {
                String uid = directory.uidFor(0, peer);
                if (uid == null || uid.isEmpty()) throw ApiError.notFound("cannot resolve uid for user " + peer);
                one = new Target(QQClient.CT_C2C, uid, peer);
            } else {
                one = new Target(QQClient.CT_GROUP, String.valueOf(peer), peer);
            }
        }

        List<JSONObject> merged = new ArrayList<>();
        boolean kernelCall = false;
        boolean timedOut = false;
        int searched = 0;
        if (!"local".equals(mode)) {
            List<Target> targets = one != null ? Collections.singletonList(one) : null;
            searched = targets == null ? 0 : targets.size();
            if (one != null) {
                QQClient.FtsPage page = qq.searchMsgWithKeywords(words, one.chatType(),
                        one.peerUid(), Math.max(FTS_PAGE, limit), fields, FTS_CALL_TIMEOUT_MS);
                kernelCall = page.searchId != 0;
                timedOut = page.timedOut;
                if (page.items != null) {
                    for (Object item : page.items) {
                        JSONObject hit = ftsItem(item, one, user, before, after);
                        if (hit != null) merged.add(hit);
                    }
                }
                if (kernelCall && (page.hasMore || merged.size() > limit)) {
                    FtsSession session = new FtsSession(keyword, one, fields, 1,
                            user, before, after, true);
                    session.searchId = page.searchId;
                    session.hasMore = page.hasMore;
                    session.items.addAll(merged);
                    sortHits(session.items);
                    rememberSession(session);
                    return serveSession(session, limit, timedOut, started);
                }
            } else {
                // 先问「会话级」检索：QQ 搜索页的「全部会话」一次就能把各会话的命中摘要
                // （含 msgItem）带回来，覆盖整段历史；比按会话逐个搜快一个数量级。
                QQClient.ChatSearchPage chat = qq.searchChatsWithKeywords(words,
                        fields == 0 ? 3 : fields, FTS_PAGE, FTS_ALL_BUDGET_MS);
                if (chat.searchId != 0) {
                    kernelCall = true;
                    timedOut = chat.timedOut;
                    searched = chat.items == null ? 0 : chat.items.size();
                    Set<String> seen = new HashSet<>();
                    List<Target> needFetch = appendChatPage(merged, chat, user, before, after, seen);
                    if (!needFetch.isEmpty()) {
                        boolean[] t = {timedOut};
                        merged.addAll(searchTargets(needFetch, words, fields, FTS_PAGE,
                                user, before, after, t));
                        timedOut = t[0];
                    } else if (merged.isEmpty() && chat.items != null && !chat.items.isEmpty()) {
                        // 摘要没带出可解析的会话（旧版字段布局）：退回按会话表扫一遍。
                        if (targets == null) targets = allTargets(p);
                        boolean[] t = {timedOut};
                        merged.addAll(searchTargets(targets, words, fields, FTS_PAGE,
                                user, before, after, t));
                        timedOut = t[0];
                    }
                    if (chat.hasMore || merged.size() > limit) {
                        FtsSession session = new FtsSession(keyword, null, fields, searched,
                                user, before, after, true);
                        session.searchId = chat.searchId;
                        session.hasMore = chat.hasMore;
                        session.chats = true;
                        session.seenTargets.addAll(seen);
                        session.items.addAll(merged);
                        sortHits(session.items);
                        rememberSession(session);
                        return serveSession(session, limit, timedOut, started);
                    }
                } else {
                    // 会话级检索不可用（旧内核/服务未就绪）：退回按会话并发查。
                    if (targets == null) targets = allTargets(p);
                    searched = targets.size();
                    boolean[] t = {false};
                    List<JSONObject> found = searchTargets(targets, words, fields,
                            Math.min(FTS_PAGE, Math.max(20, limit * 2)), user, before, after, t);
                    if (!found.isEmpty()) kernelCall = true;
                    timedOut = t[0];
                    merged.addAll(found);
                }
            }
        }

        if (!"kernel".equals(mode)) {
            for (JSONObject hit : localSearch(keyword, channel, one, user, before, after, limit * 4)) {
                merged.add(hit);
            }
        }
        if ("kernel".equals(mode) && !kernelCall) {
            throw ApiError.busy(false, "kernel_search_unavailable",
                    "kernel full-text search unavailable; use mode=auto or local", 0);
        }
        merged = dedupeAndSort(merged);
        long elapsed = (System.nanoTime() - started) / 1_000_000L;
        if (merged.size() > limit) {
            FtsSession session = new FtsSession(keyword, one, fields, searched,
                    user, before, after, kernelCall);
            if (one != null && kernelCall) {
                // 内核对具体会话有 hasMore；这里的第一页已经拿到，下一页由 serveSession 续取。
                session.searchId = 0; // filled below when the first page came from one target
            }
            session.items.addAll(merged);
            rememberSession(session);
            return serveSession(session, limit, timedOut, started);
        }
        return result(merged, limit, channel, searched, kernelCall, timedOut, elapsed, mode);
    }

    /** 按会话并发取一页命中；会话级摘要没有消息样本时只对这几个会话用。 */
    private List<JSONObject> searchTargets(List<Target> targets, List<String> words, int fields,
                                           int pageLimit, long user, long before, long after,
                                           boolean[] timedOut) {
        List<JSONObject> out = new ArrayList<>();
        if (targets == null || targets.isEmpty()) return out;
        List<Callable<QQClient.FtsPage>> tasks = new ArrayList<>();
        for (Target target : targets) {
            tasks.add(() -> qq.searchMsgWithKeywords(words, target.chatType(), target.peerUid(),
                    pageLimit, fields, FTS_CALL_TIMEOUT_MS));
        }
        try {
            List<Future<QQClient.FtsPage>> futures = ftsPool.invokeAll(tasks, FTS_ALL_BUDGET_MS,
                    TimeUnit.MILLISECONDS);
            for (int i = 0; i < futures.size() && i < targets.size(); i++) {
                Future<QQClient.FtsPage> future = futures.get(i);
                if (future.isCancelled()) { timedOut[0] = true; continue; }
                try {
                    QQClient.FtsPage page = future.get();
                    if (page.timedOut) timedOut[0] = true;
                    if (page.items == null) continue;
                    for (Object item : page.items) {
                        JSONObject hit = ftsItem(item, targets.get(i), user, before, after);
                        if (hit != null) out.add(hit);
                    }
                } catch (Throwable t) {
                    timedOut[0] = true;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            timedOut[0] = true;
        }
        return out;
    }

    /**
     * 会话摘要 → 平铺的消息命中。摘要里的 {@code msgItem} 有就拿；只有聚合计数、没有
     * 消息样本的会话进返回的 needFetch，由调用方按会话再取一页。这样「全部会话」只需要
     * 一次会话级检索 + 少数几个真有命中的会话，而不是把联系人表整个扫一遍。
     */
    private List<Target> appendChatPage(List<JSONObject> out, QQClient.ChatSearchPage page,
                                        long user, long before, long after, Set<String> seen) {
        List<Target> needFetch = new ArrayList<>();
        if (page == null || page.items == null) return needFetch;
        for (Object summary : page.items) {
            if (summary == null) continue;
            Target target = summaryTarget(summary);
            if (target == null) continue;
            String key = target.chatType() + ":" + target.peerUid();
            if (!seen.add(key)) continue;
            Object msgs = qq.ref.getOrNull(summary, "msgItem");
            boolean any = false;
            if (msgs instanceof List<?> list) {
                for (Object item : list) {
                    JSONObject hit = ftsItem(item, target, user, before, after);
                    if (hit != null) { out.add(hit); any = true; }
                }
            }
            if (!any) needFetch.add(target);
        }
        return needFetch;
    }

    /** 会话摘要里的 peer：顶层 peerUid 常常是空的，群号在 groupChatInfo[0].groupCode、
     *  私聊在 buddyChatInfo[0].peerUid/peerUin 或 chatInfo.peerUid。 */
    private Target summaryTarget(Object summary) {
        int chatType = Ref.asInt(qq.ref.getOrNull(summary, "chatType"));
        if (chatType != QQClient.CT_C2C && chatType != QQClient.CT_GROUP) return null;
        String peer = Ref.asStr(qq.ref.getOrNull(summary, "peerUid"));
        long peerUin = 0;
        if (peer.isEmpty()) {
            Object nested = qq.ref.getOrNull(summary, chatType == QQClient.CT_GROUP
                    ? "groupChatInfo" : "buddyChatInfo");
            Object first = nested;
            if (nested instanceof List<?> list) first = list.isEmpty() ? null : list.get(0);
            if (first != null) {
                peer = Ref.asStr(qq.ref.getOrNull(first, "peerUid"));
                peerUin = Ref.asLong(qq.ref.getOrNull(first, "peerUin"));
                if (peer.isEmpty()) {
                    long code = Ref.asLong(qq.ref.getOrNull(first,
                            chatType == QQClient.CT_GROUP ? "groupCode" : "peerUin"));
                    if (code != 0) peer = String.valueOf(code);
                }
            }
        }
        if (peer.isEmpty()) {
            Object chatInfo = qq.ref.getOrNull(summary, "chatInfo");
            if (chatInfo != null) peer = Ref.asStr(qq.ref.getOrNull(chatInfo, "peerUid"));
        }
        if (peer.isEmpty()) return null;
        if (peerUin == 0) peerUin = chatType == QQClient.CT_GROUP ? Ids.parse(peer) : store.uinOf(peer);
        if (peerUin == 0 && chatType == QQClient.CT_C2C) peerUin = directory.uinOf(peer);
        return new Target(chatType, peer, peerUin);
    }

    /** 按偏移量返回下一段本地搜索结果；只给没有内核会话的查询兜底。 */
    private JSONObject serveSession(FtsSession s, int limit) throws Exception {
        return serveSession(s, limit, false, System.nanoTime());
    }

    private JSONObject serveSession(FtsSession s, int limit, boolean timedOut, long started) throws Exception {
        synchronized (s) {

        s.at = System.currentTimeMillis();
        List<JSONObject> page = new ArrayList<>();
        while (page.size() < limit) {
            while (s.cursor < s.items.size() && page.size() < limit) page.add(s.items.get(s.cursor++));
            if (page.size() >= limit) break;
            if (!s.hasMore || s.searchId == 0) break;
            int beforeCount = s.items.size();
            if (s.chats) {
                QQClient.ChatSearchPage more = qq.searchMoreChatsWithKeywords(s.searchId, FTS_CALL_TIMEOUT_MS);
                if (more.timedOut) { timedOut = true; s.hasMore = false; break; }
                s.hasMore = more.hasMore;
                s.searchedChats += more.items == null ? 0 : more.items.size();
                List<Target> needFetch = appendChatPage(s.items, more, s.user, s.before, s.after,
                        s.seenTargets);
                if (!needFetch.isEmpty()) {
                    boolean[] t = {false};
                    // 会话页里的聚合摘要没有消息样本：只对这几个会话补一页。
                    List<JSONObject> found = searchTargets(needFetch, keywordWords(s.keyword), s.fields,
                            FTS_PAGE, s.user, s.before, s.after, t);
                    s.items.addAll(found);
                    if (t[0]) timedOut = true;
                }
            } else {
                QQClient.FtsPage more = qq.searchMoreMsgWithKeywords(s.searchId, FTS_CALL_TIMEOUT_MS);
                if (more.timedOut) { timedOut = true; s.hasMore = false; break; }
                s.hasMore = more.hasMore;
                if (more.items != null) {
                    for (Object item : more.items) {
                        JSONObject hit = ftsItem(item, s.target, s.user, s.before, s.after);
                        if (hit != null) s.items.add(hit);
                    }
                }
            }
            if (s.items.size() == beforeCount) { s.hasMore = false; break; }
        }
        boolean more = s.cursor < s.items.size() || s.hasMore;
        JSONArray data = new JSONArray();
        for (JSONObject hit : page) data.put(hit);
        long elapsed = (System.nanoTime() - started) / 1_000_000L;
        JSONObject out = new JSONObject()
                .put("data", data)
                .put("matched", s.items.size())
                .put("scanned", s.kernel ? s.searchedChats : store.size())
                .put("scope", s.target == null ? "all" : channelOf(s.target))
                .put("source", s.kernel ? "kernel_fts" : "local")
                .put("elapsed_ms", elapsed);
        if (more) out.put("next", "fts:" + s.token).put("has_more", true);
        else ftsSessions.remove(s.token);
        if (timedOut) out.put("partial", true);
        if (s.items.isEmpty() && s.hasMore) out.put("note", "内核还有结果但这一页为空；带 next 再取");
        return out;
            }
    }

    private void rememberSession(FtsSession s) {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, FtsSession> entry : new ArrayList<>(ftsSessions.entrySet())) {
            if (now - entry.getValue().at > FTS_SESSION_TTL_MS) dropSession(entry.getValue());
        }
        while (ftsSessions.size() >= FTS_SESSIONS) {
            FtsSession oldest = null;
            for (FtsSession candidate : ftsSessions.values()) {
                if (oldest == null || candidate.at < oldest.at) oldest = candidate;
            }
            if (oldest == null) break;
            dropSession(oldest);
        }
        ftsSessions.put(s.token, s);
    }

    private void dropSession(FtsSession s) {
        ftsSessions.remove(s.token);
        if (s.searchId != 0) qq.cancelFts(s.searchId);
    }

    /**
     * 全库检索的会话清单：最近会话优先，再补全部群与好友。数量有上限——一次消息检索不该
     * 变成对整个联系人表的扫描；调用方可以用 {@code scan_chats} 放宽，最多 256。
     */
    private List<Target> allTargets(JSONObject p) {
        int wanted = p.optInt("chat_type", 0);
        int cap = Math.max(8, Math.min(p.optInt("scan_chats", FTS_MAX_TARGETS), 256));
        Set<String> seen = new HashSet<>();
        List<Target> out = new ArrayList<>();
        for (String[] row : qq.recentPeers(cap)) {
            int type = (int) Ids.parse(row[0]);
            if (wanted != 0 && type != wanted) continue;
            addTarget(out, seen, type, row[1], Ids.parse(row[2]), cap);
        }
        if (wanted == 0 || wanted == QQClient.CT_GROUP) {
            for (Object info : qq.getGroupList()) {
                try {
                    long gid = Ref.asLong(qq.ref.get(info, "groupCode"));
                    if (gid != 0) addTarget(out, seen, QQClient.CT_GROUP, String.valueOf(gid), gid, cap);
                } catch (Throwable ignore) {}
            }
        }
        if (wanted == 0 || wanted == QQClient.CT_C2C) {
            for (Map.Entry<String, Object> entry : qq.getFriendCoreInfos().entrySet()) {
                Object info = entry.getValue();
                String uid = Ref.asStr(qq.ref.get(info, "uid"));
                if (uid.isEmpty()) uid = entry.getKey();
                long uin = Ref.asLong(qq.ref.get(info, "uin"));
                if (!uid.isEmpty()) addTarget(out, seen, QQClient.CT_C2C, uid, uin, cap);
            }
        }
        return out;
    }

    private static void addTarget(List<Target> out, Set<String> seen, int chatType, String peerUid,
                                  long peerUin, int cap) {
        if (out.size() >= cap || peerUid == null || peerUid.isEmpty()) return;
        if (seen.add(chatType + ":" + peerUid)) out.add(new Target(chatType, peerUid, peerUin));
    }

    /** FTS 的一条 → 与本地检索同一形状的紧凑结果。 */
    private JSONObject ftsItem(Object item, Target target, long user, long before, long after) {
        if (item == null) return null;
        try {
            long msgId = Ref.asLong(qq.ref.getOrNull(item, "msgId"));
            long seq = Ref.asLong(qq.ref.getOrNull(item, "msgSeq"));
            long time = seconds(Ref.asLong(qq.ref.getOrNull(item, "msgTime")));
            long sender = Ref.asLong(qq.ref.getOrNull(item, "senderUin"));
            String nick = Ref.asStr(qq.ref.getOrNull(item, "senderNick"));
            String card = Ref.asStr(qq.ref.getOrNull(item, "senderCard"));
            String text = Ref.asStr(qq.ref.getOrNull(item, "fieldText"));
            Object rec = qq.ref.getOrNull(item, "msgRecord");
            JSONObject ev = null;
            if (rec != null) {
                try { ev = conv.recordToEvent(rec, 0); } catch (Throwable ignore) {}
            }
            if (ev != null && !"notice".equals(ev.optString("post_type"))) {
                if (msgId == 0) msgId = ev.optLong("qq_msg_id");
                if (seq == 0) seq = ev.optLong("message_seq");
                long et = seconds(ev.optLong("time"));
                if (et > 0) time = et;
                if (sender == 0) sender = ev.optLong("user_id");
                if (text.isEmpty()) text = ev.optString("raw_message");
                JSONObject s = ev.optJSONObject("sender");
                if (s != null) {
                    if (nick.isEmpty()) nick = s.optString("nickname");
                    if (card.isEmpty()) card = s.optString("card");
                }
            }
            if (sender == 0) {
                String suid = Ref.asStr(qq.ref.getOrNull(item, "senderUid"));
                if (suid.isEmpty() && rec != null) suid = Ref.asStr(qq.ref.getOrNull(rec, "senderUid"));
                if (!suid.isEmpty()) {
                    sender = store.uinOf(suid);
                    if (sender == 0) sender = directory.uinOf(suid);
                }
            }
            if (text.isEmpty() && rec != null) text = qq.peekRecordText(rec);
            if (text.isEmpty()) {
                Object abstracts = qq.ref.getOrNull(item, "msgAbstract");
                if (abstracts instanceof List<?> list) {
                    StringBuilder sb = new StringBuilder();
                    for (Object a : list) if (a != null) sb.append(a);
                    text = sb.toString();
                }
            }
            if (msgId == 0 || text.isEmpty()) return null;
            if (user != 0 && sender != user) return null;
            if (after > 0 && time < after) return null;
            if (before > 0 && time >= before) return null;
            String channelId = target == null ? null : channelOf(target);
            if ((channelId == null || "private:0".equals(channelId)) && ev != null) {
                long group = ev.optLong("group_id", 0);
                channelId = group != 0 ? String.valueOf(group)
                        : "private:" + ev.optLong("peer_id", sender);
            }
            if (channelId == null) return null;
            JSONObject out = new JSONObject()
                    .put("message_id", String.valueOf(msgId))
                    .put("channel_id", channelId)
                    .put("user_id", String.valueOf(sender))
                    .put("time", time)
                    .put("created_at", time * 1000L)
                    .put("message_seq", seq)
                    .put("text", text);
            if (!nick.isEmpty() || !card.isEmpty() || sender != 0) {
                out.put("sender", new JSONObject().put("user_id", String.valueOf(sender))
                        .put("nickname", nick).put("card", card));
            }
            return out;
        } catch (Throwable t) {
            L.e("ftsItem", t);
            return null;
        }
    }

    /** 本地四千条环的检索：只补索引还没跟上的新消息，不替代全库。 */
    private List<JSONObject> localSearch(String keyword, String channel, Target one, long user,
                                         long before, long after, int cap) throws Exception {
        String needle = keyword.toLowerCase(Locale.ROOT);
        int chatType = one != null ? one.chatType()
                : (channel.isEmpty() ? 0 : (Codec.isPrivateChannel(channel) ? QQClient.CT_C2C : QQClient.CT_GROUP));
        long peer = one != null ? one.peerUin() : (channel.isEmpty() ? 0 : Codec.channelPeer(channel));
        List<JSONObject> out = new ArrayList<>();
        for (MsgStore.Rec rec : store.all()) {
            if (rec == null || rec.msgId == 0) continue;
            if (chatType != 0 && rec.chatType != chatType) continue;
            if (peer != 0 && rec.peerUin != peer) continue;
            if (user != 0 && rec.senderUin != user) continue;
            long time = seconds(rec.msgTime);
            if (after > 0 && time < after) continue;
            if (before > 0 && time >= before) continue;
            String lower = rec.lowerCache;
            if (lower == null) {
                String text = plainText(rec);
                if (text.isEmpty()) continue;
                lower = text.toLowerCase(Locale.ROOT);
                rec.lowerCache = lower;
            }
            if (!lower.contains(needle)) continue;
            out.add(item(rec));
            if (out.size() >= cap) break;
        }
        return out;
    }

    private JSONObject result(List<JSONObject> hits, int limit, String channel, int searched,
                              boolean kernel, boolean timedOut, long elapsed, String mode) throws Exception {
        JSONArray data = new JSONArray();
        for (int i = 0; i < hits.size() && i < limit; i++) data.put(hits.get(i));
        JSONObject out = new JSONObject()
                .put("data", data)
                .put("matched", hits.size())
                .put("scanned", kernel ? searched : store.size())
                .put("scope", channel.isEmpty() ? "all" : channel)
                .put("source", kernel ? "kernel_fts" : "local")
                .put("elapsed_ms", elapsed);
        if (timedOut) out.put("partial", true);
        if (hits.size() > limit) out.put("has_more", true);
        if (!kernel && !"local".equals(mode)) {
            out.put("note", "内核全文索引不可用或未返回，已退回本进程见过的最近四千条。");
        }
        return out;
    }

    private static List<JSONObject> dedupeAndSort(List<JSONObject> input) {
        Map<String, JSONObject> byId = new LinkedHashMap<>();
        for (JSONObject hit : input) {
            if (hit == null) continue;
            String id = hit.optString("message_id", "");
            if (id.isEmpty()) continue;
            byId.putIfAbsent(id, hit);
        }
        List<JSONObject> out = new ArrayList<>(byId.values());
        sortHits(out);
        return out;
    }

    /** 空格分隔的多个词交给内核当多个关键词；单个中文短语保持完整，不切字。 */
    private static List<String> keywordWords(String keyword) {
        String[] parts = keyword.trim().split("\\s+");
        List<String> words = new ArrayList<>();
        for (String part : parts) {
            if (!part.isEmpty() && words.size() < 8) words.add(part);
        }
        return words.isEmpty() ? Collections.singletonList(keyword) : words;
    }

    private static void sortHits(List<JSONObject> hits) {
        hits.sort(Comparator.comparingLong((JSONObject o) -> o.optLong("time", 0)).reversed()
                .thenComparing(Comparator.comparingLong((JSONObject o) -> o.optLong("message_id", 0)).reversed()));
    }

    private String channelOf(Target t) {
        if (t.chatType() == QQClient.CT_GROUP) return String.valueOf(t.peerUin());
        long uin = t.peerUin();
        if (uin == 0) uin = store.uinOf(t.peerUid());
        if (uin == 0) uin = directory.uinOf(t.peerUid());
        return "private:" + uin;
    }

    /**
     * {@code internal/search_probe}：直接看内核本地全文索引回了什么。只读诊断口，给升级适配用。
     */
    JSONObject searchProbe(JSONObject p) throws Exception {
        String word = p.optString("keyword", p.optString("word", "")).trim();
        if (word.isEmpty()) throw ApiError.badRequest("missing keyword");
        ArrayList<String> words = new ArrayList<>();
        for (String w : word.split("\\s+")) if (!w.isEmpty()) words.add(w);
        int chatType = p.optInt("chat_type", 0);
        String peerUid = p.optString("peer_uid", p.optString("channel_id", ""));
        int pageLimit = Math.max(1, Math.min(p.optInt("page_limit", 20), 100));
        int fields = p.optInt("search_fields", p.optInt("fields", 3));
        long timeout = Math.max(1000, Math.min(p.optInt("timeout_ms", 8000), 30000));
        long started = System.nanoTime();
        boolean chats = p.optBoolean("chats", false) || p.has("chat_search_id");
        if (chats) {
            int more = p.optInt("chat_search_id", 0);
            QQClient.ChatSearchPage page = more != 0
                    ? qq.searchMoreChatsWithKeywords(more, timeout)
                    : qq.searchChatsWithKeywords(words, fields == 0 ? 3 : fields, pageLimit, timeout);
            JSONArray summaries = new JSONArray();
            int max = Math.min(page.items == null ? 0 : page.items.size(), 50);
            for (int i = 0; i < max; i++) {
                Object summary = page.items.get(i);
                if (summary == null) continue;
                JSONObject o = new JSONObject().put("class", summary.getClass().getSimpleName());
                for (String f : new String[]{"chatType", "peerUid", "msgCount", "msgTime", "realKeywords"}) {
                    Object v = qq.ref.getOrNull(summary, f);
                    if (v != null) o.put(f, String.valueOf(v));
                }
                for (String f : new String[]{"chatInfo", "groupChatInfo", "buddyChatInfo"}) {
                    Object v = qq.ref.getOrNull(summary, f);
                    if (v == null) continue;
                    Object first = v instanceof List<?> list && !list.isEmpty() ? list.get(0) : v;
                    if (first == null) continue;
                    JSONObject nested = new JSONObject();
                    for (String nf : new String[]{"peerUid", "peerUin", "groupCode", "groupName", "name", "remark"}) {
                        Object nv = qq.ref.getOrNull(first, nf);
                        if (nv != null) nested.put(nf, String.valueOf(nv));
                    }
                    o.put(f, nested);
                }
                Object msgs = qq.ref.getOrNull(summary, "msgItem");
                JSONArray nested = new JSONArray();
                if (msgs instanceof List<?> list) {
                    for (Object item : list) nested.put(probeItem(item));
                }
                o.put("msgItem", nested);
                summaries.put(o);
            }
            return new JSONObject()
                    .put("data", summaries)
                    .put("search_id", page.searchId)
                    .put("has_more", page.hasMore)
                    .put("timed_out", page.timedOut)
                    .put("count", page.items == null ? 0 : page.items.size())
                    .put("elapsed_ms", (System.nanoTime() - started) / 1_000_000L)
                    .put("mode", "chats")
                    .put("params", new JSONObject().put("words", new JSONArray(words))
                            .put("page_limit", pageLimit).put("search_fields", fields == 0 ? 3 : fields));
        }
        QQClient.FtsPage page = p.optInt("search_id", 0) != 0
                ? qq.searchMoreMsgWithKeywords(p.optInt("search_id"), timeout)
                : qq.searchMsgWithKeywords(words, chatType, peerUid, pageLimit, fields, timeout);
        JSONArray items = new JSONArray();
        int max = Math.min(page.items == null ? 0 : page.items.size(), 50);
        for (int i = 0; i < max; i++) items.put(probeItem(page.items.get(i)));
        return new JSONObject()
                .put("data", items)
                .put("search_id", page.searchId)
                .put("has_more", page.hasMore)
                .put("code", page.code)
                .put("msg", page.msg)
                .put("timed_out", page.timedOut)
                .put("count", page.items == null ? 0 : page.items.size())
                .put("elapsed_ms", (System.nanoTime() - started) / 1_000_000L)
                .put("mode", "messages")
                .put("params", new JSONObject().put("words", new JSONArray(words))
                        .put("chat_type", chatType).put("peer_uid", peerUid)
                        .put("page_limit", pageLimit).put("search_fields", fields));
    }

    private JSONObject probeItem(Object item) throws Exception {
        JSONObject o = new JSONObject().put("class", item == null ? "" : item.getClass().getSimpleName());
        if (item == null) return o;
        for (String f : new String[]{"msgId", "msgSeq", "msgTime", "senderUin", "senderUid",
                "senderNick", "senderCard", "fieldText", "fieldType", "prefixLen"}) {
            Object v = qq.ref.getOrNull(item, f);
            if (v != null) o.put(f, String.valueOf(v));
        }
        Object abstracts = qq.ref.getOrNull(item, "msgAbstract");
        if (abstracts instanceof List<?> list) o.put("msgAbstract", new JSONArray(list));
        Object rec = qq.ref.getOrNull(item, "msgRecord");
        o.put("has_record", rec != null);
        if (rec != null) {
            o.put("record_class", rec.getClass().getSimpleName());
            for (String f : new String[]{"chatType", "peerUin", "peerUid", "msgId", "msgSeq", "msgTime"}) {
                Object v = qq.ref.getOrNull(rec, f);
                if (v != null) o.put("rec_" + f, String.valueOf(v));
            }
        }
        return o;
    }

    /**
     * {@code internal/message_context}：以某条消息为中心，取同频道的前后几条。
     *
     * <p>引用旧消息、补全一段对话、判断「他这句在回谁」时，一条孤立的消息常常不够。
     * 这里按消息序列取同一频道里的上下文，{@code before} / {@code after} 各最多四十条。</p>
     */
    JSONObject context(JSONObject p) throws Exception {
        MsgStore.Rec center = lookup.require(p.optString("message_id", ""), p);
        int before = Math.min(Math.max(p.optInt("before", 10), 0), 40);
        int after = Math.min(Math.max(p.optInt("after", 10), 0), 40);
        List<MsgStore.Rec> peer = store.listPeer(center.chatType, center.peerUin, center.peerUid, 4000);
        int index = -1;
        for (int i = 0; i < peer.size(); i++) {
            if (peer.get(i).id == center.id) { index = i; break; }
        }
        // 本地环只覆盖进程启动后见过的消息，中间可能缺一大段；按索引取「前后几条」会
        // 把不相邻的旧消息拼进来。上下文是因果判断，必须连续，所以有 msgSeq 就优先问内核，
        // 内核取不到时才退回本地环。
        if (center.msgSeq > 1) {
            try {
                JSONObject around = list(new JSONObject()
                        .put("channel_id", channelOf(center))
                        .put("direction", "around")
                        .put("next", String.valueOf(center.msgSeq))
                        .put("limit", Math.min(100, before + after + 1))
                        .put("order", "asc"));
                JSONArray raw = around.optJSONArray("data");
                if (raw != null && raw.length() > 0) {
                    List<JSONObject> rows = new ArrayList<>();
                    boolean sawCenter = false;
                    for (int i = 0; i < raw.length(); i++) {
                        JSONObject msg = raw.optJSONObject(i);
                        if (msg == null) continue;
                        long id = Ids.parse(msg.optString("id", ""));
                        if (id == center.msgId) sawCenter = true;
                        MsgStore.Rec rec = store.getByMsgId(id);
                        rows.add(rec == null ? msg : item(rec));
                    }
                    // around 的两侧查询都不包含游标本身；上下文必须包含中心那条。
                    if (!sawCenter) rows.add(item(center));
                    rows.sort(Comparator.comparingLong(o -> o.optLong("message_seq", 0)));
                    JSONArray data = new JSONArray(rows);
                    return new JSONObject()
                            .put("data", data)
                            .put("message_id", String.valueOf(center.msgId))
                            .put("channel_id", channelOf(center))
                            .put("source", "kernel_history")
                            .put("note", "按 msgSeq 从 QQ 本地历史取的连续上下文；跨进程、重启后仍然可用。");
                }
            } catch (Throwable t) {
                L.d("context kernel fallback: " + t);
            }
        }
        JSONArray data = new JSONArray();
        if (index >= 0) {
            int from = Math.max(0, index - before);
            int to = Math.min(peer.size(), index + after + 1);
            for (int i = from; i < to; i++) data.put(item(peer.get(i)));
        }
        return new JSONObject()
                .put("data", data)
                .put("message_id", String.valueOf(center.msgId))
                .put("channel_id", channelOf(center))
                .put("source", "local")
                .put("note", "按消息序列取的本地上下文；更早的更完整的用 message.list。");
    }

    /** 一条本地记录 → 检索结果里的紧凑一项：不带资源直链，只给定位与文本。 */
    private JSONObject item(MsgStore.Rec r) throws Exception {
        long time = seconds(r.msgTime);
        JSONObject o = new JSONObject()
                .put("message_id", String.valueOf(r.msgId))
                .put("channel_id", channelOf(r))
                .put("user_id", String.valueOf(r.senderUin))
                .put("time", time)
                .put("created_at", time * 1000L)
                .put("message_seq", r.msgSeq)
                .put("text", plainText(r));
        return o;
    }

    private static String channelOf(MsgStore.Rec r) {
        return r.chatType == QQClient.CT_GROUP ? String.valueOf(r.peerUin) : "private:" + r.peerUin;
    }

    /** 内核时间有的是毫秒：统一成秒，排序与游标才不会被一个数量级搅乱。 */
    private static long seconds(long time) {
        return time > 10_000_000_000L ? time / 1000L : time;
    }

    /** 记录的纯文本：优先问内核那份元素表，退回本地存的正文（可能是 Satori 元素串）。 */
    private String plainText(MsgStore.Rec r) {
        String cached = r.plainCache;
        if (cached != null) return cached;
        // 入站时 Convert 已经把正文写进 content；只有空壳记录才值得再走一次内核反射。
        // 检索会扫几千条，逐条反射读 elements 是这条路径上最贵的固定开销。
        String content = r.content == null ? "" : r.content;
        if (content.isEmpty() && r.msgRecord != null) {
            String live = qq.peekRecordText(r.msgRecord);
            if (live != null && !live.isEmpty()) {
                r.plainCache = live;
                return live;
            }
        }
        if (content.isEmpty() || !r.contentIsElements) {
            r.plainCache = content;
            return content;
        }
        try {
            JSONArray segments = Codec.toSegments(content);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < segments.length(); i++) {
                JSONObject seg = segments.optJSONObject(i);
                if (seg == null || !"text".equals(seg.optString("type"))) continue;
                JSONObject data = seg.optJSONObject("data");
                String text = data == null ? "" : data.optString("text", "");
                if (!text.isEmpty()) sb.append(text);
            }
            String result = sb.length() == 0 ? content : sb.toString();
            r.plainCache = result;
            return result;
        } catch (Exception ignore) {
            r.plainCache = content;
            return content;
        }
    }

    // ------------------------------------------------------------------ 聊天截图

    /** An off-screen history rendering, not a pixel capture of QQ's conversation activity. */
    JSONObject screenshot(JSONObject p) throws Exception {
        String channel = p.optString("channel_id", "");
        if (Codec.channelPeer(channel) <= 0) throw ApiError.badRequest("missing or invalid channel_id");
        String startId = p.optString("start_message_id", "");
        String endId = p.optString("end_message_id", "");
        if (Ids.parse(startId) <= 0 || Ids.parse(endId) <= 0) {
            throw ApiError.badRequest("start_message_id and end_message_id must be QQ message IDs");
        }
        MsgStore.Rec start = lookup.require(startId, p);
        MsgStore.Rec end = lookup.require(endId, p);
        lookup.validateChannel(p, start.id);
        lookup.validateChannel(p, end.id);
        if (start.msgId != Ids.parse(startId) || end.msgId != Ids.parse(endId)) {
            throw ApiError.badRequest("range endpoints must be QQ message IDs, not sequence cursors");
        }
        long first = start.msgSeq, last = end.msgSeq;
        if (first <= 1 || last <= 0 || first > last || (first == last && !startId.equals(endId))) {
            throw ApiError.badRequest("range endpoints have missing or reversed message sequences");
        }
        ShotRange range = new ShotRange(startId, endId);
        long cursor = first - 1;
        for (int page = 0; page < 8 && !range.finished(); page++) {
            JSONObject history = list(new JSONObject().put("channel_id", channel)
                    .put("direction", "after").put("order", "asc")
                    .put("next", String.valueOf(cursor)).put("limit", 50));
            try {
                range.add(history.optJSONArray("data"));
            } catch (IllegalArgumentException e) {
                throw ApiError.badRequest(e.getMessage());
            }
            if (range.finished()) break;
            long next = Ids.parse(history.optString("next", "0"));
            if (next <= cursor || next >= last) {
                throw ApiError.notFound("end message not present in contiguous history pages");
            }
            cursor = next;
        }
        if (!range.finished()) throw ApiError.notFound("range incomplete in history pages");
        byte[] png;
        try {
            png = ChatShot.render(range.messages(), identity.selfUin(), channel);
        } catch (IllegalArgumentException e) {
            throw ApiError.badRequest(e.getMessage());
        }
        File file = Media.storeUpload(png, "chat.png", "image/png");
        return new JSONObject()
                .put("file", resources.publish("image", file, "chat.png"))
                .put("mime", "image/png")
                .put("count", range.messages().size())
                .put("width", 720)
                .put("height_limit", 8192)
                .put("rendering", "text_and_placeholders");
    }

    // ------------------------------------------------------------------ 补文本与整形

    /**
     * 快照有两种来源：本端 API 发出的消息存的是 Satori 元素串，内核历史存的是 CQ 文本。
     * 前者原样返回，后者按协议转成元素串。
     */
    private String snapshotContent(String msgId, MsgStore.Rec rec) {
        String text = snapshotText(msgId, rec);
        if (text.isEmpty()) return "";
        MsgStore.Rec r = rec != null ? rec : store.getByMsgId(Ids.parse(msgId));
        if (r != null && r.contentIsElements && text.equals(r.content)) return text;
        return Codec.fromCqText(text, identity.assetBase());
    }

    private String snapshotText(String msgId, MsgStore.Rec rec) {
        if (msgId != null && !msgId.isEmpty()) {
            String text = recentTexts.get(msgId);
            if (text != null && !text.isEmpty()) return text;
            if (rec == null) rec = store.getByMsgId(Ids.parse(msgId));
        }
        if (rec != null) {
            if (rec.content != null && !rec.content.isEmpty()) return rec.content;
            String peek = qq.peekRecordText(rec.msgRecord);
            if (peek != null && !peek.isEmpty()) {
                rec.content = peek;
                return peek;
            }
        }
        return "";
    }

    /** 事件里连文本都没有时，用记录里能读出来的文本补一段。 */
    void fillEmptyText(JSONObject ev, Object rec) {
        if (ev == null || hasText(ev)) return;
        setText(ev, qq.peekRecordText(rec));
    }

    void fillEmptyTextFromMap(JSONObject ev, QQClient.MsgListResult hist) {
        if (ev == null || hist == null || hist.texts == null || hist.texts.isEmpty() || hasText(ev)) return;
        String id = ev.optString("message_id", "");
        if (id.isEmpty() && ev.has("qq_msg_id")) id = String.valueOf(ev.opt("qq_msg_id"));
        setText(ev, hist.texts.get(id));
    }

    private static void setText(JSONObject ev, String text) {
        if (text == null || text.isEmpty()) return;
        try {
            ev.put("message", Json.textSegments(text)).put("raw_message", text);
        } catch (Exception ignore) {
            // 补不上就保持原样
        }
    }

    private static boolean hasText(JSONObject ev) {
        if (!ev.optString("raw_message", "").isEmpty()) return true;
        JSONArray segments = ev.optJSONArray("message");
        if (segments == null) return false;
        for (int i = 0; i < segments.length(); i++) {
            JSONObject seg = segments.optJSONObject(i);
            JSONObject data = seg == null ? null : seg.optJSONObject("data");
            if (data != null && (!data.optString("text", "").isEmpty() || !data.optString("file", "").isEmpty())) {
                return true;
            }
        }
        return false;
    }

    /** 内核解析不出的入站记录：用本地登记过的快照，或记录里的文本拼一个消息事件。 */
    JSONObject synthesizeInbound(Object rec, QQClient.MsgListResult hist) throws Exception {
        Object inner = Convert.unwrapRecord(rec);
        if (inner == null) return null;
        long msgId = qq.ref.getLong(inner, "msgId");
        long msgSeq = qq.ref.getLong(inner, "msgSeq");
        long msgTime = qq.ref.getLong(inner, "msgTime");
        if (msgTime > 10_000_000_000L) msgTime /= 1000L;
        long senderUin = qq.ref.getLong(inner, "senderUin");
        long peerUin = qq.ref.getLong(inner, "peerUin");
        int chatType = Ref.asInt(qq.ref.get(inner, "chatType"));
        if (senderUin == 0) return null;
        if (msgId != 0) {
            MsgStore.Rec stored = store.getByMsgId(msgId);
            if (stored != null) {
                JSONObject ev = fromStored(stored);
                if (ev != null && !ev.optString("raw_message", "").isEmpty()) return ev;
            }
        }
        String text = "";
        if (msgId != 0 && hist != null && hist.texts != null) {
            String t = hist.texts.get(String.valueOf(msgId));
            if (t != null) text = t;
        }
        if (text.isEmpty()) text = qq.peekRecordText(rec);
        if (text.isEmpty()) return null;
        boolean group = chatType == QQClient.CT_GROUP;
        String nick = Ref.asStr(qq.ref.get(inner, "sendNickName"));
        String card = Ref.asStr(qq.ref.get(inner, "sendMemberName"));
        JSONObject sender = new JSONObject()
                .put("user_id", senderUin)
                .put("nickname", nick == null ? "" : nick);
        if (group) sender.put("card", card == null ? "" : card);
        JSONObject ev = new JSONObject()
                .put("post_type", "message")
                .put("message_type", group ? "group" : "private")
                .put("sub_type", group ? "normal" : "friend")
                .put("message_id", msgId != 0 ? String.valueOf(msgId) : "0")
                .put("qq_msg_id", msgId)
                .put("user_id", senderUin)
                .put("sender", sender)
                .put("message", Codec.toSegments(text))
                .put("raw_message", text)
                .put("message_seq", msgSeq);
        if (msgTime > 0) ev.put("time", msgTime).put("msg_time", String.valueOf(msgTime));
        if (group) ev.put("group_id", peerUin);
        else ev.put("peer_id", peerUin);
        return ev;
    }

    /** 从本地登记的记录拼一个消息事件（没有内核记录可用时的退路）。 */
    private JSONObject fromStored(MsgStore.Rec r) throws Exception {
        if (r == null || (r.msgId == 0 && r.senderUin == 0)) return null;
        boolean group = r.chatType == QQClient.CT_GROUP;
        JSONObject sender = new JSONObject()
                .put("user_id", r.senderUin)
                .put("nickname", r.senderUin == identity.selfUin() ? qq.selfNick() : "");
        JSONArray segments = new JSONArray();
        if (r.content != null && !r.content.isEmpty()) {
            try {
                segments = Codec.toSegments(r.content);
            } catch (Exception ignore) {
                // 内容转不成消息段就留空
            }
        }
        JSONObject ev = new JSONObject()
                .put("post_type", "message")
                .put("message_type", group ? "group" : "private")
                .put("message_id", r.msgId != 0 ? String.valueOf(r.msgId) : String.valueOf(r.id))
                .put("qq_msg_id", r.msgId)
                .put("user_id", r.senderUin)
                .put("sender", sender)
                .put("time", System.currentTimeMillis() / 1000)
                .put("message_seq", r.msgSeq)
                .put("message", segments);
        if (group) ev.put("group_id", r.peerUin);
        else ev.put("peer_id", r.peerUin);
        return ev;
    }
}

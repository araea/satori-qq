package com.satori.qq.qq;

import android.app.Application;
import android.content.Context;
import android.content.pm.PackageInfo;
import com.satori.qq.L;
import com.satori.qq.Paths;
import com.satori.qq.packet.PacketSvc;
import com.satori.qq.xp.Reflect;
import com.satori.qq.xp.Xp;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;

/** Bridge into the Android QQ NT kernel: capture session, send, register listeners and identity. */
public final class QQClient {
    // ---- QQ NT class names, verified on 9.5.5 (17558) ----
    public static final String MSG_LISTENER    = "com.tencent.qqnt.kernel.nativeinterface.IKernelMsgListener";
    public static final String CONTACT         = "com.tencent.qqnt.kernelpublic.nativeinterface.Contact";
    public static final String MSG_ELEMENT     = "com.tencent.qqnt.kernel.nativeinterface.MsgElement";
    public static final String TEXT_ELEMENT    = "com.tencent.qqnt.kernel.nativeinterface.TextElement";
    public static final String IOPERATE_CB     = "com.tencent.qqnt.kernel.nativeinterface.IOperateCallback";
    public static final String MOBILEQQ        = "mqq.app.MobileQQ";
    public static final String GROUP_LISTENER  = "com.tencent.qqnt.kernel.nativeinterface.IKernelGroupListener";
    public static final String BUDDY_LISTENER  = "com.tencent.qqnt.kernel.nativeinterface.IKernelBuddyListener";
    public static final String MEMBER_LIST_CB  = "com.tencent.qqnt.kernel.nativeinterface.IGroupMemberListCallback";
    public static final String MEMBER_EXT_CB   = "com.tencent.qqnt.kernel.nativeinterface.IGroupMemberExtCallback";
    public static final String OPERATE_CB      = "com.tencent.qqnt.kernel.nativeinterface.IOperateCallback";
    public static final String KICK_CB         = "com.tencent.qqnt.kernel.nativeinterface.IKickMemberOperateCallback";
    public static final String SHUTUP_INFO     = "com.tencent.qqnt.kernel.nativeinterface.GroupMemberShutUpInfo";
    public static final String MEMBER_ROLE     = "com.tencent.qqnt.kernelpublic.nativeinterface.MemberRole";
    public static final String BUDDY_REQ_TYPE  = "com.tencent.qqnt.kernel.nativeinterface.BuddyListReqType";
    public static final String MSG_OPERATE_CB  = "com.tencent.qqnt.kernel.nativeinterface.IMsgOperateCallback";
    public static final String AIO_FIRST_CB    = "com.tencent.qqnt.kernel.nativeinterface.IGetAioFirstViewLatestMsgCallback";
    public static final String RICH_MEDIA_GET_REQ = "com.tencent.qqnt.kernel.nativeinterface.RichMediaElementGetReq";
    public static final String VIDEO_URL_CB = "com.tencent.qqnt.kernel.nativeinterface.IVideoPlayUrlCallback";
    public static final String VIDEO_CODEC = "com.tencent.qqnt.kernel.nativeinterface.VideoCodecFormatType";
    public static final String RM_EX_PARAMS = "com.tencent.qqnt.kernel.nativeinterface.RMReqExParams";
    public static final String SEARCH_LISTENER = "com.tencent.qqnt.kernel.nativeinterface.IKernelSearchListener";
    public static final String SEARCH_PARAMS = "com.tencent.qqnt.kernel.nativeinterface.SearchMsgWithKeywordsParams";

    public static final int CT_C2C = 1;
    public static final int CT_GROUP = 2;

    public interface Listener {
        void onRecvMsgs(List<?> msgRecords);
        /** Client-side send callback; group self messages often finish via onMsgUpdates. */
        void onAddSendMsg(Object msgRecord);
        void onMsgUpdates(List<?> msgRecords);
        void onRecall(int type, String info, long time);
        void onBuddyReq(Object buddyReqInfo);
        void onGroupNotifies(List<?> notifies);
        void onMemberListChange(Object change);
        void onGroupListUpdate(Object updateType, List<?> groups);
        /** 某人在群里的身份变了（设为 / 取消管理员、转让群主）；role 是 owner / admin / member。 */
        void onMemberRoleChange(long groupCode, long uin, String role);
    }

    /** 最近一次在线判定的分项现场：管理页据此说清卡在哪一步，而不是一律叫「等待登录」。 */
    public static final class Presence {
        public final boolean online;
        public final String reason;
        public final boolean session;
        public final boolean msgService;
        public final boolean listener;
        public final boolean loginVisible;
        public final boolean account;
        public final String runtimeLogin;
        public final String topActivity;
        public final String listenerError;

        Presence(boolean online, String reason, boolean session, boolean msgService, boolean listener,
                 boolean loginVisible, boolean account, String runtimeLogin, String topActivity,
                 String listenerError) {
            this.online = online;
            this.reason = reason;
            this.session = session;
            this.msgService = msgService;
            this.listener = listener;
            this.loginVisible = loginVisible;
            this.account = account;
            this.runtimeLogin = runtimeLogin == null ? "unknown" : runtimeLogin;
            this.topActivity = topActivity == null ? "" : topActivity;
            this.listenerError = listenerError == null ? "" : listenerError;
        }

        public JSONObject json() {
            try {
                return new JSONObject()
                        .put("online", online)
                        .put("reason", reason)
                        .put("session", session)
                        .put("msg_service", msgService)
                        .put("listener", listener)
                        .put("login_visible", loginVisible)
                        .put("account", account)
                        .put("runtime_login", runtimeLogin)
                        .put("top_activity", topActivity)
                        .put("listener_error", listenerError);
            } catch (Throwable t) {
                return new JSONObject();
            }
        }
    }

    private static final Presence INITIAL_PRESENCE = new Presence(
            false, "initial", false, false, false, false, false, "unknown", "", "");

    public final Ref ref;
    private final PacketSvc packetSvc;
    private final ExtraSvc extraSvc;
    private final Application hostApp;
    private volatile Object session;        // IQQNTWrapperSession
    private volatile Object kernelService;
    private volatile boolean listenerRegistered;
    private volatile Object listenerSession;
    private volatile Listener listener;
    private volatile String listenerError = "";
    private volatile int listenerAttempts;
    private volatile String selfUin = "";
    private volatile String selfNick = "";
    /** 账号探测的短缓存：selfUin()/selfNick() 是每条消息、每个事件都要走的热路径，而
     *  AppRuntime 那两步是反射调用。换号由 Monitor 每秒复查，1 秒的滞后不影响判定。 */
    private volatile long identityAtMs;
    private static final long IDENTITY_TTL_MS = 1000L;
    private final ConcurrentHashMap<Long, SendReceipt> pendingSends =
            new ConcurrentHashMap<>();
    private volatile String lastSend = "none";
    /** msgIds emitted by our own API sends: Inbound suppresses their echo events. */
    private final Set<Long> echoes = ConcurrentHashMap.newKeySet();
    public boolean isEcho(long msgId) { return msgId != 0 && echoes.contains(msgId); }
    public void rememberEcho(long msgId) {
        if (msgId == 0 || !echoes.add(msgId)) return;
        if (echoes.size() > 8000) echoes.clear();
    }
    public void clearEchoes() { echoes.clear(); }
    public String sendDiag() { return "pending=" + pendingSends.size() + " last=" + lastSend; }
    private volatile MediaForeground residentForeground;
    private Object foregroundSession;
    private long foregroundRefreshNs;

    /** A connected bot needs incoming events even while QQ's Activity is stopped. */
    public synchronized void sustainKernel(boolean serving) {
        Object current = session;
        // Keep the resident lease until the last in-flight send leaves; the next monitor tick
        // will restore background even when that last send was plain text.
        if (!serving && current == foregroundSession && !pendingSends.isEmpty()) return;
        if (residentForeground != null && (!serving || current != foregroundSession)) {
            MediaForeground old = residentForeground;
            residentForeground = null;
            old.close();
            foregroundSession = null;
        }
        if (!serving || current == null) return;
        if (residentForeground == null) {
            foregroundSession = current;
            residentForeground = new MediaForeground(ref, current);
            foregroundRefreshNs = 0;
        }
        long now = System.nanoTime();
        if (now - foregroundRefreshNs >= TimeUnit.SECONDS.toNanos(5)) {
            residentForeground.refresh();
            foregroundRefreshNs = now;
        }
    }

    public String kernelForegroundDiag() { return residentForeground == null ? "idle" : "requested"; }
    private final boolean mainProcess;
    private final ConcurrentHashMap<String, MediaDownload> mediaDownloads =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Map<String, Object>>
            groupMemberCache = new ConcurrentHashMap<>();
    /** 同一份成员表的 uin → 成员对象索引；按号码查人不必扫完整的两千人表。 */
    private final ConcurrentHashMap<Long, Map<Long, Object>>
            groupMemberByUin = new ConcurrentHashMap<>();
    /** 每个群的成员表是什么时候拉的（毫秒）：旧了就在后台换新，身份变动不至于一直报旧的。 */
    private final ConcurrentHashMap<Long, Long> groupMemberFetchedAt = new ConcurrentHashMap<>();
    /** 每个群成员表的版本号：成员资料一变就加一，Directory 用它判断缓存还能不能用。 */
    private final ConcurrentHashMap<Long, Long> memberEpoch = new ConcurrentHashMap<>();
    /** 账号自己在各群的身份，取自群资料的 memberRole；用来发现「自己被设成 / 取消管理员」。 */
    private final ConcurrentHashMap<Long, String> ownRoles = new ConcurrentHashMap<>();
    /** 群列表版本：群资料/名字每变一次加一，供目录页缓存直接比对。 */
    private final AtomicLong groupVersion =
            new AtomicLong(1);
    /** 成员表版本：每次重拉或成员资料变更都加一，目录页不再靠 5 秒过期的猜测。 */
    private final ConcurrentHashMap<Long, Long> memberVersions = new ConcurrentHashMap<>();
    /** 群名直读缓存，避免每条消息/每个事件都反射 GroupSimpleInfo。 */
    private final ConcurrentHashMap<Long, String> groupNameCache = new ConcurrentHashMap<>();
    /** 好友 CoreInfo 缓存与 uin/uid 解析缓存：目录与 @ 都走这里。 */
    private volatile Map<String, Object> friendCoreCache;
    private volatile long friendCoreAtMs;
    private static final long FRIEND_CACHE_MS = 120_000L;
    private final ConcurrentHashMap<Long, String> uidCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> uinCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, CachedCore> coreInfoCache = new ConcurrentHashMap<>();
    private static final long CORE_INFO_TTL_MS = 300_000L;
    private static final class CachedCore {
        final Object value; final long at;
        CachedCore(Object value) { this.value = value; this.at = System.currentTimeMillis(); }
        boolean usable() { return System.currentTimeMillis() - at < CORE_INFO_TTL_MS; }
    }
    private volatile long onlineCheckedAtMs;
    private volatile boolean onlineCached;
    private volatile Presence presence = INITIAL_PRESENCE;
    private volatile long runtimeAtMs;
    private volatile Object runtimeCached;
    private volatile Object runtimeAlt;
    private volatile Object directRuntimeCached;
    private volatile Object mobileQQCached;
    private volatile long mobileQQProbedAtMs;
    private volatile String loaderDiag = "not-probed";
    private static final long RUNTIME_TTL_MS = 1_000L;
    private volatile String qqVersionCached = "";
    private volatile long qqBuild;
    public static final long MEMBER_CACHE_FRESH_MS = 10 * 60_000L;
    private final Set<Long> groupMemberWarmups =
            ConcurrentHashMap.newKeySet();
    /** 同一个群的成员表同时只向内核要一份，避免并发的强制刷新把回调挤掉。 */
    private final ConcurrentHashMap<Long, Object> groupMemberLocks = new ConcurrentHashMap<>();

    private static final class MediaDownload {
        final CountDownLatch latch = new CountDownLatch(1);
        volatile String path = "";
        volatile long errorCode = -1;
        volatile String errorMessage = "";
    }

    // -------------------------------------------------------- 群文件与传输等待

    /** 一次群文件传输（下载 / 上传）的等待句柄；完成通知按 fileId 唤醒。 */
    public static final class TransWait {
        final CountDownLatch latch = new CountDownLatch(1);
        volatile String path = "";
        volatile long errorCode = -1;
        volatile String errorMessage = "";
        /** Optional display-name assigned to the transfer (upload completion carries no fileId). */
        final String label;
        /** 最多等到什么时候；超时后由等待方自行放弃。 */
        final long deadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(3);
        TransWait(String label) { this.label = label == null ? "" : label; }
        boolean expired() { return System.currentTimeMillis() > deadline; }
    }

    private final ConcurrentHashMap<String, TransWait> transWaits = new ConcurrentHashMap<>();

    /** 登记一个按 fileId 等完成通知的等待句柄。 */
    public TransWait newTransWait(String fileId) {
        return newTransWait(fileId, fileId);
    }

    public TransWait newTransWait(String key, String label) {
        TransWait wait = new TransWait(label);
        transWaits.put(key, wait);
        return wait;
    }

    /**
     * getGroupFileList 的回包从 IKernelMsgListener.onGroupFileInfoUpdate 回来。收进一个小信箱，
     * 等待方按请求号（{@code reqId}）取；请求号对不上时退一步按群号认。
     *
     * <p>0.50 以前按「第一条目的 peerId」分发：空文件夹或出错的回包没有条目，永远送不到，
     * 调用方只能等满超时、拿回一个空列表——看上去像「这个群没有文件」。
     */
    private final ArrayDeque<Object> fileLists = new ArrayDeque<>();

    /**
     * 群监听器里「只有动作、没有回调」的三类结果：禁言名单、群等级、群扩展列表。
     * 内核的 getGroupShutUpMemberList / getGroupMemberLevelInfo / getGroupExtList 只回
     * onResult(code,msg)，真正的内容走 IKernelGroupListener；过去代码等回调，等不到就
     * 15 秒超时。这里按动作名 + 群号收进一个有界信箱，调用方先发动作再来取。
     */
    public static final class GroupEvent {
        public final String kind;
        public final long group;
        public final Object payload;
        public final long atMs;
        GroupEvent(String kind, long group, Object payload) {
            this.kind = kind;
            this.group = group;
            this.payload = payload;
            this.atMs = System.currentTimeMillis();
        }
    }

    private final ArrayDeque<GroupEvent> groupEvents = new ArrayDeque<>();

    private void deliverGroupEvent(String kind, long group, Object payload) {
        if (payload == null) return;
        synchronized (groupEvents) {
            groupEvents.addLast(new GroupEvent(kind, group, payload));
            while (groupEvents.size() > 64) groupEvents.removeFirst();
            groupEvents.notifyAll();
        }
    }

    /** 丢掉之前失败的调用留下的同类事件，避免下一次动作读到旧结果。 */
    public void clearGroupEvents(String kind, long group) {
        synchronized (groupEvents) {
            groupEvents.removeIf(e -> e.kind.equals(kind) && (group == 0 || e.group == group));
        }
    }

    /** 等一条群监听器结果；超时返回 null。 */
    public Object takeGroupEvent(String kind, long group, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (groupEvents) {
            while (true) {
                for (Iterator<GroupEvent> it = groupEvents.iterator(); it.hasNext(); ) {
                    GroupEvent e = it.next();
                    if (!e.kind.equals(kind)) continue;
                    if (group != 0 && e.group != group) continue;
                    it.remove();
                    return e.payload;
                }
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) return null;
                groupEvents.wait(left);
            }
        }
    }

    /**
     * 群文件搜索的结果走 IKernelMsgListener.onSearchGroupFileInfoUpdate，按
     * searchGroupFile() 返回的 reqId 取。ISearchGroupFileCallback 只回 ack，不是结果。
     */
    public static final class SearchHit {
        public final int reqId;
        public final Object result;
        SearchHit(int reqId, Object result) { this.reqId = reqId; this.result = result; }
    }

    private final ArrayDeque<SearchHit> searchHits = new ArrayDeque<>();

    private void deliverSearchHit(Object result) {
        if (result == null) return;
        int reqId = 0;
        try { reqId = Ref.asInt(ref.get(result, "reqId")); } catch (Throwable ignore) {}
        synchronized (searchHits) {
            searchHits.addLast(new SearchHit(reqId, result));
            while (searchHits.size() > 16) searchHits.removeFirst();
            searchHits.notifyAll();
        }
    }

    /** 丢掉上一次失败调用留下的搜索结果；调用方在发起新搜索前清一次。 */
    public void clearSearchHits() {
        synchronized (searchHits) { searchHits.clear(); }
    }

    public Object takeSearchHit(int reqId, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (searchHits) {
            while (true) {
                for (Iterator<SearchHit> it = searchHits.iterator(); it.hasNext(); ) {
                    SearchHit hit = it.next();
                    if (reqId != 0 && hit.reqId != reqId) continue;
                    it.remove();
                    return hit.result;
                }
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) return null;
                searchHits.wait(left);
            }
        }
    }

    public void forgetTransWait(String fileId) {
        if (fileId != null && !fileId.isEmpty()) transWaits.remove(fileId);
    }

    // -------------------------------------------------------- 本地历史全文检索

    /**
     * QQ 自己的本地消息全文索引（{@code nt_msg.db} 旁的 group_msg_fts.db / buddy_msg_fts.db）。
     *
     * <p>内核的 {@code IKernelSearchService.searchMsgWithKeywords} 只回 ack，结果从
     * {@code IKernelSearchListener.onSearchMsgKeywordsResult} 回来；每页带 searchId 与 hasMore，
     * 继续翻页用 {@code searchMoreMsgWithKeywords}。这是 QQ 聊天记录搜索页用的同一条路，
     * 覆盖整个本地历史，不是本模块那四千条的环。索引不存在（新装、未同步）时返回 0，调用方
     * 退回内存检索。
     */
    public static final class FtsPage {
        public int searchId;
        public int code = -1;
        public String msg = "";
        public boolean hasMore;
        public boolean timedOut;
        public List<?> items = Collections.emptyList();
        public String describe() {
            if (timedOut) return "timeout";
            return (msg == null || msg.isEmpty() ? "code=" + code : "code=" + code + " " + msg)
                    + " n=" + (items == null ? 0 : items.size()) + (hasMore ? "+more" : "");
        }
    }

    /** 会话级检索的一页：resultItems 是 SearchChatSummaryItem，每个带自己的 msgItem 列表。 */
    public static final class ChatSearchPage {
        public int searchId;
        public boolean hasMore;
        public boolean timedOut;
        public List<?> items = Collections.emptyList();
        public String describe() {
            if (timedOut) return "timeout";
            return "n=" + (items == null ? 0 : items.size()) + (hasMore ? "+more" : "");
        }
    }

    private static final class FtsWait {
        final CountDownLatch latch = new CountDownLatch(1);
        volatile Object result;
        volatile int code = -1;
        volatile String msg = "";
    }

    /** searchId → 正在等这一页的调用方。结果可能先于 searchMsgWithKeywords 返回，先放 early。 */
    private final ConcurrentHashMap<Integer, FtsWait> ftsWaits = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, Object> ftsEarly = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, FtsWait> chatWaits = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, Object> chatEarly = new ConcurrentHashMap<>();
    private volatile Object searchListenerSession;

    private final class SearchHandler implements InvocationHandler {
        @Override public Object invoke(Object proxy, Method m, Object[] args) {
            try {
                if ("onSearchMsgKeywordsResult".equals(m.getName()) && args != null && args.length > 0) {
                    deliverFts(args[0]);
                } else if ("onSearchChatsKeywordsResult".equals(m.getName()) && args != null && args.length > 0) {
                    deliverChats(args[0]);
                }
            } catch (Throwable t) {
                L.e("search listener." + (m == null ? "?" : m.getName()), t);
            }
            return defaultReturn(m);
        }
    }

    private void deliverFts(Object result) {
        if (result == null) return;
        int searchId;
        try { searchId = Ref.asInt(ref.get(result, "searchId")); }
        catch (Throwable t) { return; }
        FtsWait wait = ftsWaits.get(searchId);
        if (wait != null) {
            wait.result = result;
            wait.latch.countDown();
            return;
        }
        // The callback can beat the synchronous return of searchMsgWithKeywords.
        ftsEarly.put(searchId, result);
        if (ftsEarly.size() > 8) {
            Iterator<Integer> it = ftsEarly.keySet().iterator();
            if (it.hasNext()) { it.next(); it.remove(); }
        }
    }

    private void deliverChats(Object result) {
        if (result == null) return;
        int searchId;
        try { searchId = Ref.asInt(ref.get(result, "searchId")); }
        catch (Throwable t) { return; }
        FtsWait wait = chatWaits.get(searchId);
        if (wait != null) {
            wait.result = result;
            wait.latch.countDown();
            return;
        }
        chatEarly.put(searchId, result);
        if (chatEarly.size() > 8) {
            Iterator<Integer> it = chatEarly.keySet().iterator();
            if (it.hasNext()) { it.next(); it.remove(); }
        }
    }

    private static Object defaultReturn(Method m) {
        if (m == null) return null;
        Class<?> r = m.getReturnType();
        if (!r.isPrimitive()) return null;
        if (r == boolean.class) return false;
        if (r == long.class) return 0L;
        if (r == int.class) return 0;
        if (r == double.class) return 0d;
        if (r == float.class) return 0f;
        if (r == short.class) return (short) 0;
        if (r == byte.class) return (byte) 0;
        if (r == char.class) return (char) 0;
        return null;
    }

    private void tryRegisterSearchListener(Object targetSession) {
        if (searchListenerSession == targetSession) return;
        Object svc = getSearchService(targetSession);
        if (svc == null) return;
        try {
            Object proxy = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(SEARCH_LISTENER)},
                    new SearchHandler());
            ref.call(svc, "addKernelSearchListener", proxy);
            searchListenerSession = targetSession;
            L.i("Registered IKernelSearchListener (local history search)");
        } catch (Throwable t) {
            // 旧版 QQ 没有这个服务时不影响其它能力；检索退回内存。
            L.i("IKernelSearchListener unavailable: " + t);
        }
    }

    /** 本地全文检索一页。searchFields 语义按 QQ 搜索页：0 全部字段、1 只搜正文。 */
    public FtsPage searchMsgWithKeywords(List<String> keywords, int chatType, String peerUid,
                                         int pageLimit, int searchFields, long timeoutMs) {
        FtsPage page = new FtsPage();
        Object svc = getSearchService();
        if (svc == null) {
            page.msg = "kernel session not ready";
            return page;
        }
        if (keywords == null || keywords.isEmpty()) {
            page.msg = "missing keywords";
            return page;
        }
        int id = 0;
        try {
            Object params = ref.neu(SEARCH_PARAMS);
            ref.set(params, "chatType", chatType);
            ref.set(params, "peerUid", peerUid == null ? "" : peerUid);
            ref.set(params, "guildId", 0L);
            ref.set(params, "pageLimit", Math.max(1, Math.min(pageLimit, 100)));
            ref.set(params, "searchFields", searchFields);
            final int[] code = {-1};
            final String[] msg = {""};
            final CountDownLatch ack = new CountDownLatch(1);
            Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(IOPERATE_CB)}, (p, m, a) -> {
                if ("onResult".equals(m.getName())) {
                    if (a != null && a.length >= 1) code[0] = Ref.asInt(a[0]);
                    if (a != null && a.length >= 2) msg[0] = Ref.asStr(a[1]);
                    ack.countDown();
                }
                return null;
            });
            ArrayList<String> words = new ArrayList<>(keywords);
            id = Ref.asInt(ref.call(svc, "searchMsgWithKeywords", words, params, cb));
            page.searchId = Math.max(0, id);
            if (id <= 0) {
                ack.await(Math.min(timeoutMs, 2000L), TimeUnit.MILLISECONDS);
                page.code = code[0];
                page.msg = msg[0] == null ? "search rejected" : msg[0];
                return page;
            }
            Object result = awaitFts(id, timeoutMs);
            if (result == null) {
                page.timedOut = true;
                page.msg = "search callback timeout";
                return page;
            }
            page.code = code[0];
            page.msg = msg[0] == null ? "" : msg[0];
            fillFtsPage(page, result);
            return page;
        } catch (Throwable t) {
            L.e("searchMsgWithKeywords", t);
            page.msg = String.valueOf(t);
            if (id > 0) cancelFts(id);
            return page;
        }
    }

    /** 继续取下一页；searchId 来自上一页。 */
    public FtsPage searchMoreMsgWithKeywords(int searchId, long timeoutMs) {
        FtsPage page = new FtsPage();
        page.searchId = searchId;
        Object svc = getSearchService();
        if (svc == null || searchId <= 0) {
            page.msg = "kernel session not ready";
            return page;
        }
        try {
            Object result = awaitFts(searchId, timeoutMs, () -> {
                try {
                    ref.call(svc, "searchMoreMsgWithKeywords", searchId);
                } catch (Throwable t) {
                    throw new RuntimeException(t);
                }
            });
            if (result == null) {
                page.timedOut = true;
                page.msg = "searchMore timeout";
                return page;
            }
            page.code = 0;
            fillFtsPage(page, result);
            return page;
        } catch (Throwable t) {
            page.msg = String.valueOf(t);
            return page;
        }
    }

    private void fillFtsPage(FtsPage page, Object result) {
        int sid = Ref.asInt(ref.get(result, "searchId"));
        if (sid > 0) page.searchId = sid;
        page.hasMore = Ref.asBool(ref.get(result, "hasMore"));
        Object items = ref.get(result, "resultItems");
        page.items = items instanceof List<?> list ? list : Collections.emptyList();
    }

    private Object awaitFts(int searchId, long timeoutMs) throws InterruptedException {
        return awaitFts(searchId, timeoutMs, null);
    }

    private Object awaitFts(int searchId, long timeoutMs, Runnable kick) throws InterruptedException {
        Object early = ftsEarly.remove(searchId);
        if (early != null) return early;
        FtsWait wait = new FtsWait();
        ftsWaits.put(searchId, wait);
        try {
            if (kick != null) kick.run();
            if (!wait.latch.await(Math.max(500L, timeoutMs), TimeUnit.MILLISECONDS)) return null;
            return wait.result;
        } finally {
            ftsWaits.remove(searchId, wait);
        }
    }

    /**
     * 会话级全文检索：一次回多段会话的摘要，每条摘要带自己的 {@code msgItem} 列表。
     * 这是 QQ 聊天记录搜索页「全部会话」用的那条路；比按会话逐个搜快得多，也不会漏掉
     * 联系人表里没列出来的临时会话。
     */
    public ChatSearchPage searchChatsWithKeywords(List<String> keywords, int searchFields,
                                                  int pageLimit, long timeoutMs) {
        ChatSearchPage page = new ChatSearchPage();
        Object svc = getSearchService();
        if (svc == null) return page;
        if (keywords == null || keywords.isEmpty()) return page;
        int id = 0;
        try {
            final int[] code = {-1};
            final String[] msg = {""};
            final CountDownLatch ack = new CountDownLatch(1);
            Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(IOPERATE_CB)}, (p, m, a) -> {
                if ("onResult".equals(m.getName())) {
                    if (a != null && a.length >= 1) code[0] = Ref.asInt(a[0]);
                    if (a != null && a.length >= 2) msg[0] = Ref.asStr(a[1]);
                    ack.countDown();
                }
                return null;
            });
            id = Ref.asInt(ref.call(svc, "searchChatsWithKeywords", new ArrayList<>(keywords),
                    searchFields, Math.max(1, Math.min(pageLimit, 100)), cb));
            page.searchId = Math.max(0, id);
            if (id <= 0) {
                ack.await(Math.min(timeoutMs, 2000L), TimeUnit.MILLISECONDS);
                return page;
            }
            Object result = awaitChats(id, timeoutMs);
            if (result == null) {
                page.timedOut = true;
                return page;
            }
            fillChatPage(page, result);
            return page;
        } catch (Throwable t) {
            L.e("searchChatsWithKeywords", t);
            if (id > 0) cancelChats(id);
            return page;
        }
    }

    public ChatSearchPage searchMoreChatsWithKeywords(int searchId, long timeoutMs) {
        ChatSearchPage page = new ChatSearchPage();
        page.searchId = searchId;
        Object svc = getSearchService();
        if (svc == null || searchId <= 0) return page;
        try {
            Object result = awaitChats(searchId, timeoutMs, () -> {
                try { ref.call(svc, "searchMoreChatsWithKeywords", searchId); }
                catch (Throwable t) { throw new RuntimeException(t); }
            });
            if (result == null) {
                page.timedOut = true;
                return page;
            }
            fillChatPage(page, result);
            return page;
        } catch (Throwable t) {
            page.timedOut = true;
            return page;
        }
    }

    private void fillChatPage(ChatSearchPage page, Object result) {
        int sid = Ref.asInt(ref.get(result, "searchId"));
        if (sid > 0) page.searchId = sid;
        page.hasMore = Ref.asBool(ref.get(result, "hasMore"));
        Object items = ref.get(result, "resultItems");
        page.items = items instanceof List<?> list ? list : Collections.emptyList();
    }

    private Object awaitChats(int searchId, long timeoutMs) throws InterruptedException {
        return awaitChats(searchId, timeoutMs, null);
    }

    private Object awaitChats(int searchId, long timeoutMs, Runnable kick) throws InterruptedException {
        Object early = chatEarly.remove(searchId);
        if (early != null) return early;
        FtsWait wait = new FtsWait();
        chatWaits.put(searchId, wait);
        try {
            if (kick != null) kick.run();
            if (!wait.latch.await(Math.max(500L, timeoutMs), TimeUnit.MILLISECONDS)) return null;
            return wait.result;
        } finally {
            chatWaits.remove(searchId, wait);
        }
    }

    public void cancelChats(int searchId) {
        if (searchId <= 0) return;
        chatWaits.remove(searchId);
        chatEarly.remove(searchId);
        Object svc = getSearchService();
        if (svc == null) return;
        try { ref.call(svc, "cancelSearchChatsWithKeywords", searchId, 0, ""); }
        catch (Throwable ignore) {}
    }

    public void cancelFts(int searchId) {
        if (searchId <= 0) return;
        ftsWaits.remove(searchId);
        ftsEarly.remove(searchId);
        Object svc = getSearchService();
        if (svc == null) return;
        try { ref.call(svc, "cancelSearchMsgWithKeywords", searchId, 0, ""); }
        catch (Throwable ignore) { try { ref.call(svc, "cancelSearchMsgWithKeywords", searchId); } catch (Throwable no) {} }
    }

    public Object takeGroupFileList(int reqId, long groupCode, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (fileLists) {
            while (true) {
                for (Iterator<Object> it = fileLists.iterator(); it.hasNext(); ) {
                    Object result = it.next();
                    if (fileListReq(result) == reqId || fileListPeer(result) == groupCode) {
                        it.remove();
                        return result;
                    }
                }
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) return null;
                fileLists.wait(left);
            }
        }
    }

    private int fileListReq(Object result) {
        try {
            return Ref.asInt(ref.get(result, "reqId"));
        } catch (Throwable t) {
            return Integer.MIN_VALUE;
        }
    }

    private long fileListPeer(Object result) {
        try {
            Object items = ref.get(result, "item");
            if (items instanceof List<?> list && !list.isEmpty()) return Ref.asLong(ref.get(list.get(0), "peerId"));
        } catch (Throwable ignore) {
            // 没有条目就认不出群
        }
        return 0;
    }

    private void deliverGroupFileList(Object result) {
        synchronized (fileLists) {
            fileLists.addLast(result);
            while (fileLists.size() > 16) fileLists.removeFirst();
            fileLists.notifyAll();
        }
    }

    private void onRichMediaUploadComplete(Object info) {
        if (info == null) return;
        try {
            completeTransWait(info);
        } catch (Throwable t) {
            L.e("rich media upload completion", t);
        }
    }

    private void completeTransWait(Object info) {
        String fileId = Ref.asStr(ref.getOrNull(info, "fileId"));
        String filePath = Ref.asStr(ref.getOrNull(info, "filePath"));
        Object common = ref.getOrNull(info, "commonFileInfo");
        String commonName = Ref.asStr(ref.getOrNull(common, "fileName"));
        String commonPath = Ref.asStr(ref.getOrNull(common, "filePath"));
        if (filePath.isEmpty() && !commonPath.isEmpty()) filePath = commonPath;
        TransWait wait = fileId.isEmpty() ? null : transWaits.get(fileId);
        if (wait == null && !commonName.isEmpty()) wait = transWaits.get(commonName);
        if (wait == null) {
            // 上传完成通知里的 fileId 不一定是登记用的那个键；按文件名/尾段再对一次。
            String tail = filePath.contains("/") ? filePath.substring(filePath.lastIndexOf('/') + 1) : filePath;
            String bareId = fileId.startsWith("/") ? fileId.substring(1) : fileId;
            for (Map.Entry<String, TransWait> entry : transWaits.entrySet()) {
                TransWait candidate = entry.getValue();
                String key = entry.getKey();
                String label = candidate.label;
                String bareKey = key.startsWith("/") ? key.substring(1) : key;
                boolean hit = (!bareId.isEmpty() && (key.equals(fileId) || bareKey.equals(bareId)))
                        || (!commonName.isEmpty() && (commonName.equals(key) || commonName.equals(label)))
                        || (!tail.isEmpty() && (key.endsWith(tail) || tail.endsWith(key)
                                || (!label.isEmpty() && (label.endsWith(tail) || tail.endsWith(label)))));
                if (hit) {
                    wait = candidate;
                    break;
                }
            }
        }
        if (wait == null) return;
        long err = Ref.asLong(ref.getOrNull(info, "fileErrCode"));
        String errMsg = Ref.asStr(ref.getOrNull(info, "fileErrMsg"));
        int status = Ref.asInt(ref.getOrNull(info, "trasferStatus"));
        if (filePath.isEmpty() && err == 0 && status != 4) return; // progress update, keep waiting
        if (!filePath.isEmpty()) wait.path = filePath;
        wait.errorCode = err;
        wait.errorMessage = errMsg;
        wait.latch.countDown();
    }

    public QQClient(ClassLoader cl, boolean mainProcess) {
        this(cl, mainProcess, null);
    }

    public QQClient(ClassLoader cl, boolean mainProcess, Application hostApp) {
        this.ref = new Ref(cl);
        this.mainProcess = mainProcess;
        this.hostApp = hostApp;
        this.packetSvc = new PacketSvc(this);
        this.extraSvc = new ExtraSvc(this);
    }

    /** 装上 Activity 生命周期跟踪：优先用真实的 MobileQQ Application，取不到再用宿主代理。 */
    public void installActivityState() {
        Context ctx = appContext();
        if (ctx instanceof Application application) ActivityState.install(application);
    }

    /**
     * 通知、通知设置与包信息用的 Context。
     *
     * <p>QQ 的 Application 是 RFix 代理（{@code QFixApplicationImplProxy}）：它只委托
     * Context/Application 方法，没有 {@code peekAppRuntime} 之类的 MobileQQ 成员。
     * 所以运行时与账号探测必须先拿 {@code MobileQQ.getMobileQQ()} 的真身，只有它暂时
     * 取不到时才退回 native 交过来的代理 Application。
     */
    public Context appContext() {
        Object app = mobileQQ();
        if (app instanceof Context context) return context;
        return hostApp;
    }

    private Object mobileQQ() {
        Object cached = mobileQQCached;
        if (cached != null) return cached;
        long now = System.currentTimeMillis();
        if (now - mobileQQProbedAtMs < 1000L) return null;
        mobileQQProbedAtMs = now;

        // 1) The current Ref loader first (the fast/normal path).
        Object found = mobileQQFromLoader(ref.cl);
        ClassLoader foundLoader = found == null ? null : found.getClass().getClassLoader();

        // 2) RFix/Tinker can keep the live Application/kernel classes in a child loader:
        // obtain every candidate loader from the Application object graph and retry there.
        List<Object> graph = found == null ? appObjectGraph() : Collections.emptyList();
        if (found == null) {
            for (int i = graph.size() - 1; i >= 0 && found == null; i--) {
                ClassLoader loader = graph.get(i).getClass().getClassLoader();
                if (loader == null || loader == ref.cl) continue;
                Object candidate = mobileQQFromLoader(loader);
                if (candidate != null) {
                    found = candidate;
                    foundLoader = loader;
                }
            }
        }
        if (found == null) {
            for (ClassLoader loader : extraLoaders()) {
                if (loader == null || loader == ref.cl) continue;
                Object candidate = mobileQQFromLoader(loader);
                if (candidate != null) {
                    found = candidate;
                    foundLoader = loader;
                    break;
                }
            }
        }
        // 3) Take the delegate object itself if it has MobileQQ's runtime entry point.
        if (found == null) {
            for (Object obj : graph) {
                if (obj == null) continue;
                if (obj.getClass().getName().equals(MOBILEQQ)
                        || hasNoArgMethod(obj.getClass(), "peekAppRuntime")) {
                    found = obj;
                    foundLoader = obj.getClass().getClassLoader();
                    break;
                }
            }
        }
        if (found != null) {
            if (foundLoader != null) ref.rebind(foundLoader);
            mobileQQCached = found;
            loaderDiag = "app=" + found.getClass().getSimpleName() + " loader=" + loaderName(ref.cl)
                    + " epoch=" + ref.epoch();
            return found;
        }
        // 4) Last resort: the object graph may directly hold an AppRuntime even without MobileQQ.
        Object runtime = directRuntimeInGraph(graph);
        if (runtime != null) {
            directRuntimeCached = runtime;
            ClassLoader loader = runtime.getClass().getClassLoader();
            if (loader != null) ref.rebind(loader);
            loaderDiag = "runtime=" + runtime.getClass().getSimpleName() + " loader=" + loaderName(ref.cl)
                    + " epoch=" + ref.epoch();
        } else {
            StringBuilder names = new StringBuilder();
            for (int i = 0; i < graph.size() && i < 8; i++) {
                if (i > 0) names.append(',');
                names.append(graph.get(i).getClass().getSimpleName());
            }
            loaderDiag = "no-app loader=" + loaderName(ref.cl)
                    + " graph=" + graph.size() + (names.length() == 0 ? "" : "[" + names + "]")
                    + " epoch=" + ref.epoch();
        }
        return null;
    }

    private static String loaderName(ClassLoader loader) {
        return loader == null ? "null" : loader.getClass().getSimpleName();
    }

    private Object mobileQQFromLoader(ClassLoader loader) {
        if (loader == null) return null;
        try {
            Class<?> cls = Class.forName(MOBILEQQ, false, loader);
            try {
                Method m = cls.getDeclaredMethod("getMobileQQ");
                if (Modifier.isStatic(m.getModifiers())) {
                    m.setAccessible(true);
                    Object app = m.invoke(null);
                    if (app != null) return app;
                }
            } catch (Throwable ignore) {}
            for (String fieldName : new String[]{"sMobileQQ", "mobileQQ"}) {
                try {
                    Field f = cls.getDeclaredField(fieldName);
                    if (!Modifier.isStatic(f.getModifiers())) continue;
                    f.setAccessible(true);
                    Object app = f.get(null);
                    if (app != null) return app;
                } catch (Throwable ignore) {}
            }
        } catch (Throwable ignore) {}
        return null;
    }

    private List<ClassLoader> extraLoaders() {
        List<ClassLoader> out = new ArrayList<>();
        try { out.add(Xp.host()); } catch (Throwable ignore) {}
        try {
            if (hostApp != null) out.add(hostApp.getClassLoader());
        } catch (Throwable ignore) {}
        try { out.add(PacketSvc.class.getClassLoader()); } catch (Throwable ignore) {}
        try { out.add(Thread.currentThread().getContextClassLoader()); } catch (Throwable ignore) {}
        try { out.addAll(ActivityState.loaders()); } catch (Throwable ignore) {}
        return out;
    }

    /** Walk QQ's Application proxy/delegate object graph, bounded and without touching Android internals. */
    private List<Object> appObjectGraph() {
        List<Object> out = new ArrayList<>();
        IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<>();
        collectAppGraph(hostApp, 0, out, seen);
        if (hostApp != null) {
            try { collectAppGraph(hostApp.getApplicationContext(), 0, out, seen); } catch (Throwable ignore) {}
        }
        try {
            for (Application app : ActivityState.applications()) collectAppGraph(app, 0, out, seen);
        } catch (Throwable ignore) {}
        return out;
    }

    private void collectAppGraph(Object obj, int depth, List<Object> out, IdentityHashMap<Object, Boolean> seen) {
        if (obj == null || depth > 4 || out.size() >= 64 || seen.containsKey(obj)) return;
        String top = obj.getClass().getName();
        if (!(top.startsWith("com.tencent.") || top.startsWith("mqq."))) return;
        seen.put(obj, Boolean.TRUE);
        out.add(obj);
        try {
            for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                String cn = c.getName();
                if (!(cn.startsWith("com.tencent.") || cn.startsWith("mqq."))) continue;
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    if (out.size() >= 64) return;
                    try {
                        f.setAccessible(true);
                        Object v = f.get(obj);
                        if (v != null && v != obj) collectAppGraph(v, depth + 1, out, seen);
                    } catch (Throwable ignore) {}
                }
            }
        } catch (Throwable ignore) {}
    }

    private Object directRuntimeInGraph(List<Object> graph) {
        Object found = directRuntimeCached;
        if (found != null) return found;
        for (Object obj : graph) {
            if (!isRuntimeObject(obj)) continue;
            return obj;
        }
        return null;
    }

    private boolean isRuntimeObject(Object obj) {
        if (obj == null) return false;
        String name = obj.getClass().getName();
        if (!(name.startsWith("mqq.app.") || name.startsWith("com.tencent.mobileqq.app.")
                || name.contains("AppRuntime") || name.contains("QQAppInterface"))) return false;
        return hasNoArgMethod(obj.getClass(), "getCurrentUin")
                && (hasNoArgMethod(obj.getClass(), "isLogin") || hasNoArgMethod(obj.getClass(), "getAccount"));
    }

    private static boolean hasNoArgMethod(Class<?> type, String name) {
        try {
            for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if (m.getParameterCount() == 0 && m.getName().equals(name)) return true;
                }
            }
        } catch (Throwable ignore) {}
        return false;
    }

    private Object appObject() {
        Object app = mobileQQ();
        if (app != null) return app;
        return hostApp;
    }

    private Object[] collectRuntimes() {
        long now = System.currentTimeMillis();
        if (now - runtimeAtMs < RUNTIME_TTL_MS && (runtimeCached != null || runtimeAlt != null)) {
            return new Object[]{runtimeCached, runtimeAlt};
        }
        Object app = appObject();
        Object peek = null;
        Object field = null;
        if (app != null) {
            try { peek = Reflect.callOptionalMethod0(app, "peekAppRuntime"); } catch (Throwable ignore) {}
            try { field = ref.getOrNull(app, "mAppRuntime"); } catch (Throwable ignore) {}
        }
        Object direct = directRuntimeCached;
        if (peek == null && field == null) {
            List<Object> graph = appObjectGraph();
            direct = directRuntimeInGraph(graph);
            if (direct != null) {
                directRuntimeCached = direct;
                ClassLoader loader = direct.getClass().getClassLoader();
                if (loader != null) ref.rebind(loader);
            }
        }
        if (peek == null) peek = direct;
        else if (direct != null && direct != peek && field == null) field = direct;
        runtimeCached = peek;
        runtimeAlt = field != peek ? field : null;
        runtimeAtMs = now;
        return new Object[]{runtimeCached, runtimeAlt};
    }

    /** /healthz 用：宿主与模块看到的类加载器现场。 */
    public String loaderDiag() {
        return loaderDiag;
    }

    public void setListener(Listener l) { this.listener = l; }

    /** Install hooks that capture the live kernel session as soon as QQ creates it. */
    /**
     * 接上内核会话与回包通道。幂等。
     *
     * <p>会话不再靠钩构造器拿：{@code IKernelService.getWrapperSession()} 本来就是公开的接口
     * 方法，反射直接问就行。QQ 建会话比注入晚，所以起一个轮询线程，拿到就停。
     *
     * <p>回包通道是 native 侧的 {@code RegisterNatives}（见 {@link com.satori.qq.xp.Xp} 与
     * {@link PacketSvc}）。
     */
    public void installHooks() {
        // The SSO hook waits for onSession(): by then mobileQQ()/peekSession() has resolved
        // the real QQ classloader (RFix/Tinker child loaders on some installs) and QQ's native
        // library has registered the original JNI entry.
        startSessionPoll();
    }

    private static final String KERNEL_SERVICE = "com.tencent.qqnt.kernel.api.IKernelService";
    private volatile boolean sessionPollStarted;
    private volatile String sessionProbe = "not-attempted";

    /**
     * 轮询内核会话。拿到之前 1 秒一次，拿到之后降到 10 秒一次——重登/切号时 QQ 会把会话换掉，
     * 换了要重新注册监听器。
     */
    private synchronized void startSessionPoll() {
        if (sessionPollStarted) return;
        sessionPollStarted = true;
        Thread t = new Thread(() -> {
            for (;;) {
                try {
                    Object s = peekSession();
                    if (s != null && s != session) onSession(s);
                    // 会话在了但回包通道还没装上（QQ 的原生库可能比会话晚一步注册），继续试。
                    if (session != null && !PacketSvc.ssoHookInstalled()) packetSvc.installHooks();
                } catch (Throwable t2) {
                    // An uncaught exception in any Android thread kills the host process; a
                    // reflection miss on another QQ build must only stall the probe, never QQ.
                    sessionProbe = "probe-exception:" + t2.getClass().getSimpleName();
                    L.e("session poll", t2);
                }
                try {
                    Thread.sleep(session == null ? 1000L : 10000L);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "pool-7-thread-1");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 反射问一次内核会话；任何一步拿不到都返回 null，并把卡在哪一步记进 {@link #sessionProbe}
     * （healthz 的 session 段直接看得到，不用翻 logcat）。
     */
    /**
     * 反射问一次内核会话。
     *
     * <p>不写死某一条反射路径：先从 runtime / 它的运行时服务表 / QRoute 找到 {@code IKernelService}，
     * 再要 wrapper session；名字对不上就扫无参方法、返回类型匹配的方法，以及持有会话的字段
     * （例如 {@code KernelServiceImpl.wrapperSession}）。任何一步失败都把现场记进
     * {@link #sessionProbe}（healthz 的 session 段直接看得到，不用翻 logcat）。
     */
    private Object peekSession() {
        try {
            return peekSessionInner();
        } catch (Throwable t) {
            sessionProbe = "probe-exception:" + t.getClass().getSimpleName();
            L.e("peekSession", t);
            return null;
        }
    }

    private Object peekSessionInner() {
        StringBuilder log = new StringBuilder();
        Object[] runtimes = collectRuntimes();
        boolean sawRuntime = false;
        for (Object runtime : runtimes) {
            if (runtime == null) continue;
            sawRuntime = true;
            // 1) runtime 自己可能就是 session 的持有者
            Object direct = scanNoArgReturning(runtime, "IQQNTWrapperSession");
            if (direct != null) { sessionProbe = "ok/runtime." + scanHit; return direct; }
            Object directField = scanFieldsReturning(runtime, "IQQNTWrapperSession");
            if (directField != null) { sessionProbe = "ok/runtime.field." + scanHit; return directField; }

            // 2) 要 kernel service：先按名字，再扫无参方法、运行时服务表、QRoute
            Object kernel = null;
            try {
                kernel = ref.call(runtime, "getRuntimeService", ref.cls(KERNEL_SERVICE), "");
            } catch (Throwable t) {
                log.append("getRuntimeService2:").append(t.getClass().getSimpleName()).append(';');
            }
            if (kernel == null) {
                try { kernel = ref.call(runtime, "getRuntimeService", ref.cls(KERNEL_SERVICE)); }
                catch (Throwable t) { log.append("getRuntimeService1:").append(t.getClass().getSimpleName()).append(';'); }
            }
            if (kernel == null) kernel = scanNoArgReturning(runtime, "IKernelService");
            if (kernel == null) kernel = runtimeServiceLookup(runtime);
            if (kernel == null) {
                try { kernel = qrouteApi(KERNEL_SERVICE); } catch (Throwable ignore) {}
            }
            if (kernel == null) {
                log.append("no-kernel-service(").append(runtime.getClass().getName()).append(')')
                        .append(" candidates=").append(describeMethods(runtime.getClass(), "runtimeservice"))
                        .append(';');
                continue;
            }
            kernelService = kernel;

            // 3) 从 service 要 session：方法、扫描、字段三条路都试
            try {
                Object found = ref.call(kernel, "getWrapperSession");
                if (found != null) { sessionProbe = "ok/getWrapperSession"; return found; }
            } catch (Throwable t) {
                log.append("getWrapperSession:").append(t.getClass().getSimpleName()).append(';');
            }
            Object scanned = scanNoArgReturning(kernel, "IQQNTWrapperSession");
            if (scanned != null) { sessionProbe = "ok/service." + scanHit; return scanned; }
            Object field = scanFieldsReturning(kernel, "IQQNTWrapperSession");
            if (field != null) { sessionProbe = "ok/service.field." + scanHit; return field; }
            log.append("no-session on ").append(kernel.getClass().getName())
                    .append(" candidates=").append(describeMethods(kernel.getClass(), "session")).append(';');
        }
        if (!sawRuntime) {
            Object app = appObject();
            sessionProbe = app == null ? "no-app(no-runtime)" : "no-runtime(" + app.getClass().getName() + ") " + log;
        } else {
            sessionProbe = "probe-failed " + log;
        }
        return null;
    }

    /** 从 AppRuntime 的运行时服务表里找 IKernelService（不依赖 getRuntimeService 的反射签名）。 */
    private Object runtimeServiceLookup(Object runtime) {
        for (String fieldName : new String[]{"runtimeServices", "mRuntimeServices"}) {
            try {
                Object map = ref.getOrNull(runtime, fieldName);
                if (!(map instanceof Map<?, ?> services)) continue;
                for (Object value : services.values()) {
                    if (value == null) continue;
                    if (typeMatches(value.getClass(), KERNEL_SERVICE)
                            || typeMatches(value.getClass(), "IKernelService")) return value;
                    if (hasNoArgReturning(value.getClass(), "IQQNTWrapperSession")) return value;
                }
            } catch (Throwable ignore) {}
        }
        return null;
    }

    private static boolean typeMatches(Class<?> type, String suffix) {
        if (type == null) return false;
        String name = type.getName();
        if (name.equals(suffix) || name.endsWith("." + suffix) || name.endsWith("$" + suffix)
                || name.endsWith(suffix)) return true;
        for (Class<?> itf : type.getInterfaces()) if (typeMatches(itf, suffix)) return true;
        return typeMatches(type.getSuperclass(), suffix);
    }

    private static boolean hasNoArgReturning(Class<?> type, String suffix) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getParameterCount() == 0 && m.getReturnType().getName().endsWith(suffix)) return true;
            }
        }
        return false;
    }

    /** 扫类层级上的字段，返回第一个类型名以 suffix 结尾且非空的字段值（例如 wrapperSession）。 */
    private Object scanFieldsReturning(Object target, String suffix) {
        scanHit = "";
        try {
            for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    if (!f.getType().getName().endsWith(suffix)) continue;
                    try {
                        f.setAccessible(true);
                        Object v = f.get(target);
                        if (v != null) { scanHit = f.getName(); return v; }
                    } catch (Throwable ignore) {}
                }
            }
        } catch (Throwable t) {
            scanHit = "field-error:" + t.getClass().getSimpleName();
        }
        return null;
    }

    private volatile String scanHit = "";

    /** 扫一个类（含父类）上「无参 + 返回类型名以 suffix 结尾」的方法，返回第一个非 null 结果。 */
    private Object scanNoArgReturning(Object target, String suffix) {
        scanHit = "";
        if (target == null) { scanHit = "scan-null"; return null; }
        StringBuilder errors = new StringBuilder();
        try {
            for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if (m.getParameterCount() != 0) continue;
                    if (!m.getReturnType().getName().endsWith(suffix)) continue;
                    try {
                        m.setAccessible(true);
                        Object v = m.invoke(target);
                        if (v != null) { scanHit = m.getName(); return v; }
                    } catch (Throwable t) {
                        if (errors.length() < 200) errors.append(m.getName()).append(':')
                                .append(t.getClass().getSimpleName()).append(' ');
                    }
                }
            }
        } catch (Throwable t) {
            scanHit = "scan-error:" + t.getClass().getSimpleName();
            return null;
        }
        scanHit = "scan-empty" + (errors.length() == 0 ? "" : "[" + errors + "]");
        return null;
    }

    /** 把一个类（含父类）上名字含 {@code filter} 的方法签名拼成一行，给 healthz 看。 */
    private static String describeMethods(Class<?> cls, String filter) {
        StringBuilder b = new StringBuilder();
        try {
            for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if (!m.getName().toLowerCase().contains(filter)) continue;
                    if (b.length() > 400) { b.append("..."); return b.toString(); }
                    b.append(m.getName()).append('(');
                    Class<?>[] p = m.getParameterTypes();
                    for (int i = 0; i < p.length; i++) {
                        if (i > 0) b.append(',');
                        b.append(p[i].getSimpleName());
                    }
                    b.append(")->").append(m.getReturnType().getSimpleName()).append(' ');
                }
            }
        } catch (Throwable t) {
            b.append("error:").append(t.getClass().getSimpleName());
        }
        return b.length() == 0 ? "none" : b.toString();
    }

    private volatile boolean listenerPollerStarted;

    private synchronized void onSession(Object s) {
        if (s == null) return;
        if (session != s) {
            listenerRegistered = false;
            listenerSession = null;
            groupListenerRegistered = false;
            groupListenerSession = null;
            buddyListenerRegistered = false;
            buddyListenerSession = null;
            searchListenerSession = null;
            groupInfoCache.clear();
            groupNameCache.clear();
            friendCoreCache = null;
            friendCoreAtMs = 0;
            uidCache.clear();
            uinCache.clear();
            coreInfoCache.clear();
            groupVersion.incrementAndGet();
            onlineCheckedAtMs = 0;
            presence = INITIAL_PRESENCE;
            listenerError = "";
            listenerAttempts = 0;
            runtimeCached = null;
            runtimeAlt = null;
            directRuntimeCached = null;
            runtimeAtMs = 0;
            invalidateIdentity();
        }
        session = s;
        L.d("Captured wrapper session: " + s.getClass().getName());
        // SSO 回包通道要等到这里才装：QQ 的原生库是建会话时才注册 native_onSendSSOReply 的，
        // 早于那一步去 RegisterNatives，换掉的是 ART 的解析存根，转交原实现会变成互相递归
        // （2026-09-19 实测：把 QQ 打满几个核）。installHooks 幂等，装上了就不会再试。
        if (mainProcess) {
            packetSvc.installHooks();
            ensureListenerAsync();
            // 会话就绪时顺手把「让 QQ 自己的服务保持已启动」这件事起起来（见 Keepalive）：
            // 它撑住的是本进程的 oom_score_adj，也就撑住了「不被 app freezer 冻住」。
            Keepalive.install(appContext());
            Keepalive.kickNow();
        }
    }

    /** msgService may not be ready the instant the session is created; poll until it is. */
    private synchronized void ensureListenerAsync() {
        if (listenerRegistered || listenerPollerStarted) return;
        listenerPollerStarted = true;
        Thread t = new Thread(() -> {
            try {
                while (!listenerRegistered || listenerSession != session) {
                    try {
                        tryRegisterListener();
                    } catch (Throwable t2) {
                        listenerError = t2.getClass().getSimpleName();
                        L.e("listener poll", t2);
                    }
                    if (listenerRegistered && listenerSession == session) break;
                    try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
                }
            } finally {
                boolean restart;
                synchronized (QQClient.this) {
                    listenerPollerStarted = false;
                    restart = session != null && (!listenerRegistered || listenerSession != session);
                }
                // Close the narrow race where a replacement session arrived after the loop
                // decided it was done but before listenerPollerStarted was cleared.
                if (restart) ensureListenerAsync();
            }
        }, "pool-6-thread-1");
        t.setDaemon(true);
        t.start();
    }

    public Object getSession() { return session; }

    /** healthz 用：会话抓到没有、监听器挂上没有、没抓到的话卡在哪一步。 */
    public String sessionDiag() {
        Object s = session;
        if (s == null) return "no-session [" + sessionProbe + "]";
        boolean listening = listenerRegistered && listenerSession == s;
        String base = (listening ? "ready" : "session-no-listener") + "/" + s.getClass().getSimpleName()
                + " [" + sessionProbe + "]";
        if (!listening && !listenerError.isEmpty()) base += " err=" + listenerError;
        return base;
    }
    public PacketSvc packets() { return packetSvc; }
    public ExtraSvc extra() { return extraSvc; }
    /**
     * Current QQ AppRuntime, or null while logged out / before account startup.
     *
     * <p>先问宿主 Application 的 {@code peekAppRuntime()}，问不到才退回 {@code mAppRuntime} 字段。
     * 宿主 Application 由 native 引导时直接传入，不再依赖 {@code MobileQQ.getMobileQQ} 的反射结果；
     * 登录判定会同时看两个候选对象，避免重登/切号期间字段指着旧对象导致误判。
     */
    public Object appRuntime() {
        for (Object rt : collectRuntimes()) {
            if (rt != null) return rt;
        }
        return null;
    }

    /** {@code AppRuntime.isLogin()}；取不到运行时或调不通时回 null，调用方按「别据此下结论」处理。 */
    public Boolean appRuntimeIsLogin() {
        Boolean result = null;
        for (Object rt : collectRuntimes()) {
            if (rt == null) continue;
            try {
                Object v = ref.call(rt, "isLogin");
                if (v instanceof Boolean flag) {
                    if (flag) return true;
                    result = false;
                }
            } catch (Throwable t) {
                try {
                    Object v = ref.getOrNull(rt, "isLogin");
                    if (v instanceof Boolean flag) {
                        if (flag) return true;
                        result = false;
                    }
                } catch (Throwable ignore) {}
            }
        }
        return result;
    }

    /** MobileQQ 的 NT 登录标记：与 AppRuntime.isLogin() 交叉核对，取不到时返回 null。 */
    private Boolean mobileQQIsLoginByNT() {
        Object app = appObject();
        if (app == null) return null;
        try {
            Object v = ref.call(app, "isLoginByNT");
            return v instanceof Boolean flag ? flag : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static final class CachedSvc {
        final Object session;
        final Object value;
        CachedSvc(Object session, Object value) { this.session = session; this.value = value; }
    }
    private volatile CachedSvc msgSvcCache, groupSvcCache, profileSvcCache, buddySvcCache,
            richSvcCache, recentSvcCache, searchSvcCache;

    private Object cachedSvc(String method, int slot) {
        Object s = session;
        if (s == null) return null;
        CachedSvc hit = switch (slot) {
            case 0 -> msgSvcCache; case 1 -> groupSvcCache; case 2 -> profileSvcCache;
            case 3 -> buddySvcCache; case 4 -> richSvcCache; case 5 -> recentSvcCache;
            case 6 -> searchSvcCache; default -> throw new IllegalArgumentException("service slot " + slot);
        };
        if (hit != null && hit.session == s) return hit.value;
        Object value;
        try { value = ref.call(s, method); } catch (Throwable t) { value = null; }
        if (value != null && s == session) {
            CachedSvc fresh = new CachedSvc(s, value);
            switch (slot) {
                case 0 -> msgSvcCache = fresh; case 1 -> groupSvcCache = fresh;
                case 2 -> profileSvcCache = fresh; case 3 -> buddySvcCache = fresh;
                case 4 -> richSvcCache = fresh; case 5 -> recentSvcCache = fresh;
                case 6 -> searchSvcCache = fresh;
            }
        }
        return value;
    }

    public Object getMsgService() {
        Object s = session;
        return getMsgService(s);
    }
    private Object getMsgService(Object s) {
        return getMsgService(s, true);
    }
    private Object getMsgService(Object s, boolean logError) {
        if (s == null) return null;
        if (s == session) {
            Object cached = cachedSvc("getMsgService", 0);
            if (cached != null) return cached;
        }
        Object value = null;
        Throwable namedFailure = null;
        try { value = ref.call(s, "getMsgService"); }
        catch (Throwable t) { namedFailure = t; }
        if (value == null) value = scanNoArgReturning(s, "IKernelMsgService");
        if (value == null && namedFailure != null && logError) L.e("getMsgService", namedFailure);
        if (value != null && s == session && msgSvcCache == null) {
            msgSvcCache = new CachedSvc(s, value);
        }
        return value;
    }
    public Object getGroupService() { return cachedSvc("getGroupService", 1); }
    public Object getProfileService() { return cachedSvc("getProfileService", 2); }
    public Object getBuddyService() { return cachedSvc("getBuddyService", 3); }
    public Object getRichMediaService() { return cachedSvc("getRichMediaService", 4); }
    public Object getRecentContactService() { return cachedSvc("getRecentContactService", 5); }
    public Object getSearchService() { return cachedSvc("getSearchService", 6); }
    private Object getSearchService(Object s) {
        if (s == null) return null;
        if (s == session) return cachedSvc("getSearchService", 6);
        try { return ref.call(s, "getSearchService"); } catch (Throwable t) { return null; }
    }

    private synchronized void tryRegisterListener() {
        try {
            Object targetSession = session;
            if (targetSession == null) return;
            if (listenerRegistered && listenerSession == targetSession) return;
            Object msgService = getMsgService(targetSession);
            if (msgService == null) return;
            Class<?> li = ref.cls(MSG_LISTENER);
            Object proxy = Proxy.newProxyInstance(ref.cl, new Class[]{li}, new ListenerHandler());
            try {
                ref.call(msgService, "addKernelMsgListener", proxy);
            } catch (Throwable named) {
                if (!invokeAddListenerFallback(msgService, proxy)) throw named;
            }
            if (session != targetSession) return;
            listenerSession = targetSession;
            listenerRegistered = true;
            listenerError = "";
            listenerAttempts = 0;
            L.i("Registered IKernelMsgListener (receiving messages)");
            tryRegisterGroupListener();
            tryRegisterBuddyListener();
            tryRegisterSearchListener(targetSession);
            refreshPendingRequestsAsync();
        } catch (Throwable t) {
            listenerAttempts++;
            String message = t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : ": " + t.getMessage());
            boolean changed = !message.equals(listenerError);
            listenerError = message;
            if (changed || listenerAttempts % 30 == 0) L.e("Failed to register msg listener", t);
        }
    }

    /** addKernelMsgListener 改名时按「单参且参数类型还是监听器接口」扫一遍。 */
    private boolean invokeAddListenerFallback(Object service, Object proxy) {
        try {
            for (Class<?> c = service.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if (m.getParameterCount() != 1) continue;
                    Class<?>[] p = m.getParameterTypes();
                    if (!p[0].getName().endsWith("IKernelMsgListener")) continue;
                    try {
                        m.setAccessible(true);
                        m.invoke(service, proxy);
                        return true;
                    } catch (Throwable ignore) {}
                }
            }
        } catch (Throwable ignore) {}
        return false;
    }

    private final class ListenerHandler implements InvocationHandler {
        @Override public Object invoke(Object proxy, Method m, Object[] args) {
            String name = m.getName();
            try {
                if ("onRichMediaDownloadComplete".equals(name) && args != null && args.length > 0) {
                    onRichMediaDownloadComplete(args[0]);
                    return def(m);
                }
                if ("onRichMediaUploadComplete".equals(name) && args != null && args.length > 0) {
                    onRichMediaUploadComplete(args[0]);
                    return def(m);
                }
                if ("onGroupFileInfoUpdate".equals(name) && args != null && args.length > 0) {
                    deliverGroupFileList(args[0]);
                    return def(m);
                }
                if ("onSearchGroupFileInfoUpdate".equals(name) && args != null && args.length > 0) {
                    deliverSearchHit(args[0]);
                    return def(m);
                }
                Listener l = listener;
                if (args != null && args.length > 0) {
                    if (("onMsgInfoListUpdate".equals(name) || "onMsgInfoListAdd".equals(name)
                            || "onRecvMsg".equals(name)) && args[0] instanceof List) {
                        for (Object record : (List<?>) args[0]) confirmSend(record);
                    } else if ("onAddSendMsg".equals(name)) confirmSend(args[0]);
                }
                if (l == null) return def(m);
                switch (name) {
                    case "onRecvMsg":
                    case "onRecvActiveMsg":
                    case "onMsgInfoListAdd":
                    case "onRecvOnlineFileMsg":
                        if (args != null && args.length >= 1 && args[0] instanceof List)
                            l.onRecvMsgs((List<?>) args[0]);
                        break;
                    case "onMsgInfoListUpdate":
                        if (args != null && args.length >= 1 && args[0] instanceof List)
                            l.onMsgUpdates((List<?>) args[0]);
                        break;
                    case "onAddSendMsg":
                        if (args != null && args.length >= 1 && args[0] != null)
                            l.onAddSendMsg(args[0]);
                        break;
                    case "onMsgRecall":
                        if (args != null && args.length >= 3)
                            l.onRecall(Ref.asInt(args[0]), Ref.asStr(args[1]), Ref.asLong(args[2]));
                        break;
                    default: break;
                }
            } catch (Throwable t) {
                L.e("listener." + name, t);
            }
            return def(m);
        }
        private Object def(Method m) {
            Class<?> r = m.getReturnType();
            if (!r.isPrimitive()) return null;
            if (r == boolean.class) return false;
            if (r == void.class) return null;
            if (r == long.class) return 0L;
            if (r == int.class) return 0;
            if (r == double.class) return 0d;
            if (r == float.class) return 0f;
            if (r == short.class) return (short) 0;
            if (r == byte.class) return (byte) 0;
            if (r == char.class) return (char) 0;
            return null;
        }
    }

    private static String mediaDownloadKey(long msgId, long elementId) {
        return msgId + ":" + elementId;
    }

    private void onRichMediaDownloadComplete(Object info) {
        if (info == null) return;
        try {
            completeTransWait(info);
            long msgId = Ref.asLong(ref.get(info, "msgId"));
            long elementId = Ref.asLong(ref.get(info, "msgElementId"));
            MediaDownload pending = mediaDownloads.get(mediaDownloadKey(msgId, elementId));
            if (pending == null) return;
            pending.path = Ref.asStr(ref.get(info, "filePath"));
            pending.errorCode = Ref.asLong(ref.get(info, "fileErrCode"));
            pending.errorMessage = Ref.asStr(ref.get(info, "fileErrMsg"));
            pending.latch.countDown();
        } catch (Throwable t) {
            L.e("rich media completion", t);
        }
    }

    // ---------- identity ----------
    public String selfUin() {
        long now = System.currentTimeMillis();
        if (!selfUin.isEmpty() && now - identityAtMs < IDENTITY_TTL_MS) return selfUin;
        String current = currentUin();
        return current.isEmpty() ? selfUin : current;
    }

    /** 换号、重连后强制下一次 selfUin()/selfNick() 重新问宿主。 */
    public void invalidateIdentity() {
        identityAtMs = 0;
        selfNick = "";
    }

    /** Strict current account probe. Unlike selfUin(), this never falls back to a cached account. */
    private String currentUin() {
        try {
            for (Object rt : collectRuntimes()) {
                if (rt == null) continue;
                String u = null;
                for (String method : new String[]{"getCurrentUin", "getCurrentAccountUin", "getAccount"}) {
                    String v = tryStr(rt, method);
                    if (validUin(v)) { u = v.trim(); break; }
                }
                if (u == null) {
                    try {
                        Object v = ref.call(rt, "getLongAccountUin");
                        long n = Ref.asLong(v);
                        if (n > 0) u = String.valueOf(n);
                    } catch (Throwable ignore) {}
                }
                if (u == null) {
                    for (String field : new String[]{"lUin", "uin"}) {
                        try {
                            Object v = ref.getOrNull(rt, field);
                            long n = Ref.asLong(v);
                            if (n > 0) { u = String.valueOf(n); break; }
                        } catch (Throwable ignore) {}
                    }
                }
                if (u != null) {
                    acceptUin(rt, u);
                    return u;
                }
            }
            Object kernel = kernelService;
            if (kernel != null) {
                for (String field : new String[]{"currentUin", "uin"}) {
                    try {
                        String v = Ref.asStr(ref.getOrNull(kernel, field));
                        if (validUin(v)) { acceptUin(null, v.trim()); return v.trim(); }
                    } catch (Throwable ignore) {}
                }
            }
            // 只有在 AppRuntime / NT 明确处于登录态时，才用宿主缓存的最近登录号兜底
            Boolean logged = appRuntimeIsLogin();
            if (Boolean.TRUE.equals(logged) || (logged == null && Boolean.TRUE.equals(mobileQQIsLoginByNT()))) {
                Object app = appObject();
                if (app != null) {
                    String v = tryStr(app, "getLastLoginUin");
                    if (validUin(v)) { acceptUin(null, v.trim()); return v.trim(); }
                }
            }
        } catch (Throwable t) { L.e("currentUin", t); }
        return "";
    }

    private static boolean validUin(String value) {
        if (value == null) return false;
        String v = value.trim();
        if (v.isEmpty() || v.length() > 20) return false;
        for (int i = 0; i < v.length(); i++) if (v.charAt(i) < '0' || v.charAt(i) > '9') return false;
        try { return Long.parseLong(v) > 0; } catch (NumberFormatException e) { return false; }
    }

    private void acceptUin(Object rt, String uin) {
        if (!uin.equals(selfUin)) {
            selfUin = uin;
            selfNick = "";
            groupInfoCache.clear();
        }
        if (selfNick.isEmpty() && rt != null) {
            String nk = tryStr(rt, "getCurrentNickname");
            if (nk != null && !nk.isEmpty()) selfNick = nk;
        }
        identityAtMs = System.currentTimeMillis();
    }

    public String selfNick() {
        if (selfNick.isEmpty() || System.currentTimeMillis() - identityAtMs >= IDENTITY_TTL_MS) currentUin();
        return selfNick;
    }

    /** Installed host QQ version, read dynamically so get_version_info survives client upgrades. */
    public String qqVersion() {
        String cached = qqVersionCached;
        if (!cached.isEmpty()) return cached;
        try {
            Context app = appContext();
            if (app != null) {
                PackageInfo info = app.getPackageManager()
                        .getPackageInfo("com.tencent.mobileqq", 0);
                if (info != null && info.versionName != null && !info.versionName.isEmpty()) {
                    qqBuild = info.versionCode;
                    qqVersionCached = info.versionName;
                    return info.versionName;
                }
            }
        } catch (Throwable t) {
            L.e("qqVersion", t);
        }
        return "";
    }

    /** 同名更新只改 versionCode。协议里的版本字符串仍然只用 versionName。 */
    public long qqVersionCode() {
        if (qqVersionCached.isEmpty()) qqVersion();
        return qqBuild;
    }

    /** True only when the current account, NT session, message service and receive listener are ready. */
    public boolean isOnline() {
        long now = System.currentTimeMillis();
        if (now - onlineCheckedAtMs < 200L) return onlineCached;
        boolean online = isOnlineUncached();
        onlineCached = online;
        onlineCheckedAtMs = now;
        return online;
    }

    private boolean isOnlineUncached() {
        Object s = session;
        if (s == null) {
            presence = new Presence(false, "session-missing", false, false, listenerRegistered,
                    false, false, "unknown", ActivityState.topClass(), listenerError);
            return false;
        }
        if (getMsgService(s, false) == null) {
            presence = new Presence(false, "msg-service-missing", true, false, listenerRegistered,
                    false, !currentUin().isEmpty(), "unknown", ActivityState.topClass(), listenerError);
            return false;
        }
        if (!listenerRegistered || listenerSession != s) {
            presence = new Presence(false, "listener-missing", true, true, false,
                    false, !currentUin().isEmpty(), "unknown", ActivityState.topClass(), listenerError);
            return false;
        }
        boolean loginVisible = loginActivityVisible();
        String uin = currentUin();
        boolean hasAccount = !uin.isEmpty();
        if (loginVisible) {
            presence = new Presence(false, "login-screen", true, true, true, true, hasAccount,
                    "unknown", ActivityState.topClass(), listenerError);
            return false;
        }
        // AppRuntime 已经登出时，内核 session 对象短期还是活的、getCurrentUin() 也还回得出号，
        // 但收发已经不动了（2026-09-16 实测：`logout()` 之后群消息立刻停止入库，而这条判据
        // 当时还回 true）。不把这一条算进来的话，/healthz 会一直报 online=true、上游连接也没断，
        // 看守三条判据一条都不会触发，只能等人发现。
        // 取不到运行时或调不通 isLogin 时不下结论（fail-open）。两个候选 runtime 都判为未登录时，
        // 再用 MobileQQ.isLoginByNT() 交叉核对一次，避免多账号/延迟初始化把在线误判成掉线。
        Boolean loggedIn = appRuntimeIsLogin();
        String runtimeLogin = loggedIn == null ? "unknown" : String.valueOf(loggedIn);
        Boolean ntLogin = Boolean.FALSE.equals(loggedIn) ? mobileQQIsLoginByNT() : null;
        if (!hasAccount) {
            if (Boolean.FALSE.equals(loggedIn) && !Boolean.TRUE.equals(ntLogin)) {
                presence = new Presence(false, "runtime-logout", true, true, true, false, false,
                        runtimeLogin, ActivityState.topClass(), listenerError);
                return false;
            }
            // AppRuntime 还在初始化/刚换号：给管理页一个更准确的说法。
            presence = new Presence(false, "account-unknown", true, true, true, false, false,
                    runtimeLogin, ActivityState.topClass(), listenerError);
            return false;
        }
        if (Boolean.FALSE.equals(loggedIn)) {
            if (Boolean.TRUE.equals(ntLogin)) {
                presence = new Presence(true, "ready-nt", true, true, true, false, true,
                        runtimeLogin, ActivityState.topClass(), listenerError);
                return true;
            }
            presence = new Presence(false, "runtime-logout", true, true, true, false, true,
                    runtimeLogin, ActivityState.topClass(), listenerError);
            return false;
        }
        presence = new Presence(true, "ready", true, true, true, false, true,
                runtimeLogin, ActivityState.topClass(), listenerError);
        return true;
    }

    /**
     * 登录页判定只认真正 resumed 的 Activity（见 {@link ActivityState}），不再扫描全部最近任务；
     * 如果生命周期回调没能注册上，就退回 MobileQQ.getResumeActivity() 这个公开单点。
     */
    private boolean loginActivityVisible() {
        if (ActivityState.loginVisible()) return true;
        // No resume has ever been observed yet (registration failed or we are still very
        // early in process start): fall back to MobileQQ.getResumeActivity().
        if (ActivityState.registered() && ActivityState.seenResume()) return false;
        Object app = appObject();
        if (app == null) return false;
        try {
            Object activity = ref.call(app, "getResumeActivity");
            return activity != null && ActivityState.isLogin(activity.getClass().getName());
        } catch (Throwable ignore) {
            return false;
        }
    }

    /** healthz 用：最近一次在线判定的分项现场（会先刷新一次 200ms 缓存）。 */
    public JSONObject onlineDetail() {
        isOnline();
        return presence.json();
    }

    private String tryStr(Object o, String m) { try { return Ref.asStr(ref.call(o, m)); } catch (Throwable t) { return null; } }

    // ---------- VAS bubble / font on outbound send ----------
    private static final String MSG_ATTR_INFO = "com.tencent.qqnt.kernel.nativeinterface.MsgAttributeInfo";
    private static final String VAS_MSG_ELEMENT = "com.tencent.qqnt.kernel.nativeinterface.VASMsgElement";
    private static final String VAS_MSG_BUBBLE = "com.tencent.qqnt.kernel.nativeinterface.VASMsgBubble";
    private static final String VAS_MSG_FONT = "com.tencent.qqnt.kernel.nativeinterface.VASMsgFont";

    private static final class VasStyle {
        int bubbleId, bubbleDiyTextId, subBubbleId, fontId, magicFontType;
        boolean any() { return bubbleId > 0 || bubbleDiyTextId > 0 || subBubbleId > 0 || fontId != 0; }
    }

    /** Read the logged-in account's current AIO bubble + font selection. */
    public VasStyle currentVasStyle() {
        VasStyle s = new VasStyle();
        String uin = selfUin;
        if (uin == null || uin.isEmpty()) return s;
        try {
            Object vasApi = qrouteApi("com.tencent.mobileqq.vas.api.IVasAioData");
            if (vasApi != null) {
                Object data = ref.call(vasApi, "getAioVasMsgData", uin);
                if (data != null) {
                    s.bubbleId = Ref.asInt(ref.call(data, "getBubbleId"));
                    s.bubbleDiyTextId = Ref.asInt(ref.call(data, "getBubbleDiyTextId"));
                    s.subBubbleId = Ref.asInt(ref.call(data, "getSubBubbleId"));
                    s.fontId = Ref.asInt(ref.call(data, "getFontId"));
                    s.magicFontType = Ref.asInt(ref.call(data, "getMagicFontType"));
                    if (s.any()) return s;
                }
            }
        } catch (Throwable t) {
            L.e("currentVasStyle aio", t);
        }
        try {
            Object handler = svipHandler();
            if (handler == null) return s;
            s.bubbleId = Ref.asInt(ref.call(handler, "getSelfBubbleId"));
            s.bubbleDiyTextId = Ref.asInt(ref.call(handler, "getSelfBubbleDiyTextId"));
            s.subBubbleId = Ref.asInt(ref.call(handler, "getSubBubbleId"));
            Object fontInfo = ref.call(handler, "getSelfFontInfo");
            if (fontInfo != null) {
                long vipFont = ref.getLong(fontInfo, "H");
                int fontType = Ref.asInt(ref.get(fontInfo, "I"));
                int magicFont = Ref.asInt(ref.get(fontInfo, "J"));
                s.magicFontType = Ref.asInt(ref.get(fontInfo, "K"));
                s.fontId = packNtFontId(vipFont, fontType, magicFont);
            } else {
                s.fontId = Ref.asInt(ref.call(handler, "getSelfFontId"));
            }
        } catch (Throwable t) {
            L.e("currentVasStyle svip", t);
        }
        return s;
    }

    private Object qrouteApi(String apiClass) {
        try {
            return ref.callS("com.tencent.mobileqq.qroute.QRoute", "api", ref.cls(apiClass));
        } catch (Throwable t) {
            return null;
        }
    }

    private Object svipHandler() {
        try {
            Object runtime = appRuntime();
            if (runtime == null) return null;
            Object proxy = qrouteApi("com.tencent.mobileqq.vas.svip.api.ISVIPHandlerProxy");
            String name = proxy == null ? "com.tencent.mobileqq.app.SVIPHandler"
                    : Ref.asStr(ref.call(proxy, "getImplClassName"));
            if (name == null || name.isEmpty()) name = "com.tencent.mobileqq.app.SVIPHandler";
            return ref.call(runtime, "getBusinessHandler", name);
        } catch (Throwable t) {
            L.e("svipHandler", t);
            return null;
        }
    }

    /** Same packing QQ NT uses when translating profile font fields into msg attrs. */
    private static int packNtFontId(long vipFont, int fontType, int magicFont) {
        long lo = vipFont & 255L;
        long hi = (vipFont >> 8) & 255L;
        return (int) (((lo << 8) + hi) + ((long) fontType << 16) + ((long) magicFont << 24));
    }

    private static Integer intBox(int v) { return v > 0 ? v : null; }

    private Object buildVasMsgAttr(VasStyle style) {
        if (style == null || !style.any()) return null;
        try {
            Object bubble = ref.neu(VAS_MSG_BUBBLE);
            ref.set(bubble, "bubbleId", intBox(style.bubbleId));
            ref.set(bubble, "bubbleDiyTextId", intBox(style.bubbleDiyTextId));
            ref.set(bubble, "subBubbleId", intBox(style.subBubbleId));
            if (style.bubbleId > 0) ref.set(bubble, "canConvertToText", 1);

            Object font = ref.neu(VAS_MSG_FONT);
            if (style.fontId != 0) ref.set(font, "fontId", style.fontId);
            if (style.magicFontType > 0) ref.set(font, "magicFontType", style.magicFontType);

            Object vas = ref.neu(VAS_MSG_ELEMENT);
            ref.set(vas, "bubbleInfo", bubble);
            ref.set(vas, "vasFont", font);

            Object info = ref.neu(MSG_ATTR_INFO);
            ref.set(info, "attrType", 0);
            ref.set(info, "attrId", 0L);
            ref.set(info, "vasMsgInfo", vas);
            return info;
        } catch (Throwable t) {
            L.e("buildVasMsgAttr", t);
            return null;
        }
    }

    /** Fallback: clone msgAttrs[0] from a recent manual send in this chat. */
    private Object findRecentSelfVasAttr(int chatType, String peerUid) {
        long self = parseLong(selfUin);
        if (self == 0) return null;
        MsgListResult list = getMsgs(chatType, peerUid, 0, 40);
        if (list.records == null) return null;
        for (Object rec : list.records) {
            if (ref.getLong(rec, "senderUin") != self) continue;
            Object cloned = cloneVasAttrFromRecord(rec);
            if (cloned != null) return cloned;
        }
        return null;
    }

    private Object cloneVasAttrFromRecord(Object rec) {
        try {
            Object mapObj = ref.get(rec, "msgAttrs");
            if (!(mapObj instanceof Map<?, ?> map)) return null;
            Object src = map.get(0);
            if (src == null) return null;
            Object vas = ref.get(src, "vasMsgInfo");
            if (vas == null) return null;
            Object bubble = ref.get(vas, "bubbleInfo");
            Object font = ref.get(vas, "vasFont");
            Integer bid = bubble == null ? null : (Integer) ref.get(bubble, "bubbleId");
            Integer fid = font == null ? null : (Integer) ref.get(font, "fontId");
            int bubbleId = bid == null ? 0 : bid;
            int fontId = fid == null ? 0 : fid;
            if (bubbleId <= 0 && fontId == 0) return null;

            Object dstVas = ref.neu(VAS_MSG_ELEMENT);
            ref.set(dstVas, "bubbleInfo", cloneVasBubble(bubble));
            ref.set(dstVas, "vasFont", cloneVasFont(font));

            Object dst = ref.neu(MSG_ATTR_INFO);
            int attrType = Ref.asInt(ref.get(src, "attrType"));
            ref.set(dst, "attrType", attrType);
            ref.set(dst, "attrId", ref.getLong(src, "attrId"));
            ref.set(dst, "vasMsgInfo", dstVas);
            return dst;
        } catch (Throwable t) {
            L.e("cloneVasAttrFromRecord", t);
            return null;
        }
    }

    private Object cloneVasBubble(Object src) throws Exception {
        Object dst = ref.neu(VAS_MSG_BUBBLE);
        if (src == null) return dst;
        copyIntegerField(src, dst, "bubbleId");
        copyIntegerField(src, dst, "bubbleDiyTextId");
        copyIntegerField(src, dst, "subBubbleId");
        copyIntegerField(src, dst, "canConvertToText");
        return dst;
    }

    private Object cloneVasFont(Object src) throws Exception {
        Object dst = ref.neu(VAS_MSG_FONT);
        if (src == null) return dst;
        copyIntegerField(src, dst, "fontId");
        copyIntegerField(src, dst, "magicFontType");
        copyIntegerField(src, dst, "diyFontCfgUpdateTime");
        copyIntegerField(src, dst, "diyFontImageId");
        Object sub = ref.get(src, "subFontId");
        if (sub instanceof Long) ref.set(dst, "subFontId", sub);
        else if (sub instanceof Integer number) ref.set(dst, "subFontId", number.longValue());
        return dst;
    }

    private void copyIntegerField(Object src, Object dst, String field) {
        Object v = ref.get(src, field);
        if (v != null) ref.set(dst, field, v);
    }

    /** QQ AIO stores bubble/font on msgAttrs key 0 via IVasAIOSendDataUtilApi (msgType 4 = text). */
    private HashMap<Integer, Object> buildSendMsgAttrs(int chatType, String peerUid) {
        HashMap<Integer, Object> attrs = new HashMap<>();
        try {
            Object contact = ref.neu(CONTACT, chatType, peerUid, "");
            Object vasSend = qrouteApi("com.tencent.qqnt.kernel.api.IVasAIOSendDataUtilApi");
            if (vasSend != null) {
                ref.call(vasSend, "detailVasMsgDataAttrs", attrs, contact, 4);
                if (!attrs.isEmpty()) return attrs;
            }
        } catch (Throwable t) {
            L.e("buildSendMsgAttrs vasApi", t);
        }
        Object vasAttr = findRecentSelfVasAttr(chatType, peerUid);
        if (vasAttr == null) vasAttr = buildVasMsgAttr(currentVasStyle());
        if (vasAttr != null) attrs.put(0, vasAttr);
        return attrs;
    }

    private static long parseLong(String s) {
        if (s == null || s.isEmpty()) return 0;
        try { return Long.parseLong(s); } catch (NumberFormatException e) { return 0; }
    }

    // ---------- sending ----------
    public static final class SendResult { public int code = -1; public String msg = ""; public long msgId; }

    /** Called after QQ allocates the message id and before it can emit any send callback. */
    public interface SendTracker {
        void onGenerated(long msgId);
    }

    /** Send a pre-built element list to a group (chatType=2) or c2c (chatType=1). */
    public SendResult sendMsg(int chatType, String peerUid, List<?> elements) {
        return sendMsg(chatType, peerUid, elements, null);
    }

    /**
     * Send a message while exposing its id before entering the QQ kernel. This makes echo
     * suppression exact: unrelated messages typed in the QQ UI are never classified by a
     * broad "a bot send is in progress" time window.
     */
    public SendResult sendMsg(int chatType, String peerUid, List<?> elements,
                              SendTracker tracker) {
        return sendMsg(chatType, peerUid, elements, tracker, 45000);
    }

    private void confirmSend(Object record) {
        if (record == null) return;
        SendReceipt pending = pendingSends.get(ref.getLong(record, "msgId"));
        Object status = ref.getOrNull(record, "sendStatus");
        if (pending != null && status instanceof Number number) pending.record(number.intValue());
    }

    public SendResult sendMsg(int chatType, String peerUid, List<?> elements,
                              SendTracker tracker, long timeoutMs) {
        SendResult r = new SendResult();
        Object msgService = getMsgService();
        if (msgService == null) { r.msg = "kernel session not ready"; return r; }
        boolean media = false;
        for (Object element : elements) {
            int type = (int) ref.getLong(element, "elementType");
            if (type == 2 || type == 3 || type == 4 || type == 5) media = true;
        }
        MediaForeground foreground = media ? new MediaForeground(ref, session,
                () -> residentForeground != null) : null;
        boolean submitted = false;
        try {
            long msgId = Ref.asLong(ref.call(msgService, "generateMsgUniqueId", chatType, System.currentTimeMillis()));
            r.msgId = msgId;
            if (tracker != null && msgId != 0) tracker.onGenerated(msgId);
            Object contact = ref.neu(CONTACT, chatType, peerUid, "");
            final SendReceipt receipt = new SendReceipt();
            pendingSends.put(msgId, receipt);
            Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(IOPERATE_CB)}, (proxy, m, args) -> {
                if (m.getName().equals("onResult") && args != null && args.length >= 1) {
                    receipt.callback(Ref.asInt(args[0]), args.length >= 2 ? Ref.asStr(args[1]) : "");
                }
                return null;
            });
            // 发送前诊断只在 verbose 下做。describeElements 会逐个元素读字段，普通文本
            // 也要跑一遍反射；过去它无条件执行并把整行写进 logcat，是每次发送的固定开销。
            if (L.verbose()) {
                try {
                    String pre = describeElements(elements);
                    L.i("sendMsg pre " + pre.replace("\n", " | "));
                    Paths.ensure();
                    try (FileWriter w = new FileWriter(LAST_SEND_DUMP, false)) {
                        w.write("PRE\n" + pre);
                    }
                } catch (Throwable t0) {
                    L.e("sendMsg pre dump", t0);
                }
            }
            HashMap<Integer, Object> attrs = buildSendMsgAttrs(chatType, peerUid);
            if (foreground != null) foreground.refresh();
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
                    Math.max(1, Math.min(timeoutMs, media ? 45000 : 20000)));
            submitted = true;
            ref.call(msgService, "sendMsg", msgId, contact, elements, attrs, cb);
            while (true) {
                long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (receipt.await(Math.min(5000, Math.max(0, left))) || left <= 0) break;
                // QQ's screen/lifecycle notification can race with our submission.
                if (foreground != null) foreground.refresh();
            }
            receipt.copyTo(r);
            if (r.code == -2) r.msg += "; message_id=" + msgId;
            lastSend = "id=" + msgId + " code=" + r.code + (media ? " media" : " text");
            Compat.observe("send.confirmation", r.code == 0 ? "ok" : r.code == -2 ? "timeout" : "failed");
        } catch (Throwable t) {
            L.e("sendMsg", t);
            r.code = submitted ? -2 : -1;
            r.msg = submitted ? "send outcome unknown; do not retry; message_id=" + r.msgId + ": " + t
                    : "send preparation failed: " + t;
            if (t instanceof InterruptedException) Thread.currentThread().interrupt();
        } finally {
            pendingSends.remove(r.msgId);
            if (foreground != null) foreground.close();
        }
        return r;
    }

    private static final File LAST_SEND_DUMP = Paths.of("last-send.txt");

    public String describeElements(List<?> list) {
        StringBuilder sb = new StringBuilder();
        if (list == null) return "elements=null\n";
        sb.append("elements=").append(list.size()).append('\n');
        for (int i = 0; i < list.size(); i++) {
            Object e = list.get(i);
            if (e == null) { sb.append(i).append(": null\n"); continue; }
            int et = Ref.asInt(ref.get(e, "elementType"));
            sb.append(i).append(": type=").append(et);
            sb.append(" class=").append(e.getClass().getName());
            if (et == 2) {
                Object pic = ref.get(e, "picElement");
                if (pic == null) { sb.append(" pic=null\n"); continue; }
                String src = Ref.asStr(ref.get(pic, "sourcePath"));
                File srcF = src == null || src.isEmpty() ? null : new File(src);
                sb.append(" ").append(Ref.asInt(ref.get(pic, "picWidth"))).append('x')
                        .append(Ref.asInt(ref.get(pic, "picHeight")));
                sb.append(" size=").append(ref.get(pic, "fileSize"));
                sb.append(" picType=").append(ref.get(pic, "picType"));
                sb.append(" inApp=").append(ref.get(pic, "isInApplicationDataPath"));
                sb.append(" name=").append(ref.get(pic, "fileName"));
                sb.append(" srcExists=").append(srcF != null && srcF.isFile());
                sb.append(" srcLen=").append(srcF == null ? -1 : srcF.length());
                sb.append(" thumb=").append(ref.get(pic, "thumbPath"));
            } else if (et == 4) {
                appendPtt(sb, ref.get(e, "pttElement"));
            } else if (et == 1) {
                Object te = ref.get(e, "textElement");
                String c = Ref.asStr(ref.get(te, "content"));
                sb.append(" textLen=").append(c.length());
                int atType = Ref.asInt(ref.get(te, "atType"));
                if (atType != 0) {
                    // 真 @ 靠 atNtUid：缺了它，客户端只会把这一段画成普通文字。
                    sb.append(" atType=").append(atType)
                            .append(" atUid=").append(ref.get(te, "atUid"))
                            .append(" atNtUid=").append(Ref.asStr(ref.get(te, "atNtUid")).isEmpty() ? "MISSING" : "ok");
                }
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    public String describeRecord(Object rec) {

        if (rec == null) return "null\n";
        StringBuilder sb = new StringBuilder();
        sb.append("msgType=").append(ref.get(rec, "msgType"));
        sb.append(" sendStatus=").append(ref.get(rec, "sendStatus"));
        sb.append(" sendType=").append(ref.get(rec, "sendType")).append('\n');
        Object els = ref.get(rec, "elements");
        if (!(els instanceof List)) {
            sb.append("elements=").append(els == null ? "null" : els.getClass().getName()).append('\n');
            return sb.toString();
        }
        List<?> list = (List<?>) els;
        sb.append("elements=").append(list.size()).append('\n');
        for (int i = 0; i < list.size(); i++) {
            Object e = list.get(i);
            if (e == null) { sb.append(i).append(": null\n"); continue; }
            int et = Ref.asInt(ref.get(e, "elementType"));
            sb.append(i).append(": type=").append(et);
            if (et == 2) {
                Object pic = ref.get(e, "picElement");
                if (pic == null) { sb.append(" pic=null\n"); continue; }
                String src = Ref.asStr(ref.get(pic, "sourcePath"));
                File srcF = src == null || src.isEmpty() ? null : new File(src);
                sb.append(" ").append(Ref.asInt(ref.get(pic, "picWidth"))).append('x')
                        .append(Ref.asInt(ref.get(pic, "picHeight")));
                sb.append(" size=").append(ref.get(pic, "fileSize"));
                sb.append(" picType=").append(ref.get(pic, "picType"));
                sb.append(" inApp=").append(ref.get(pic, "isInApplicationDataPath"));
                sb.append(" name=").append(ref.get(pic, "fileName"));
                sb.append(" srcExists=").append(srcF != null && srcF.isFile());
                sb.append(" srcLen=").append(srcF == null ? -1 : srcF.length());
                sb.append(" thumb=").append(ref.get(pic, "thumbPath"));
                sb.append(" uuidEmpty=").append(Ref.asStr(ref.get(pic, "fileUuid")).isEmpty());
            } else if (et == 4) {
                appendPtt(sb, ref.get(e, "pttElement"));
            } else if (et == 1) {
                Object te = ref.get(e, "textElement");
                String c = Ref.asStr(ref.get(te, "content"));
                sb.append(" textLen=").append(c.length());
                int atType = Ref.asInt(ref.get(te, "atType"));
                if (atType != 0) {
                    // 真 @ 靠 atNtUid：缺了它，客户端只会把这一段画成普通文字。
                    sb.append(" atType=").append(atType)
                            .append(" atUid=").append(ref.get(te, "atUid"))
                            .append(" atNtUid=").append(Ref.asStr(ref.get(te, "atNtUid")).isEmpty() ? "MISSING" : "ok");
                }
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private void appendPtt(StringBuilder sb, Object ptt) {
        if (ptt == null) { sb.append(" ptt=null"); return; }
        String path = Ref.asStr(ref.get(ptt, "filePath"));
        File local = path.isEmpty() ? null : new File(path);
        Object waves = ref.get(ptt, "waveAmplitudes");
        sb.append(" duration=").append(ref.get(ptt, "duration"));
        sb.append(" format=").append(ref.get(ptt, "formatType"));
        sb.append(" voiceType=").append(ref.get(ptt, "voiceType"));
        sb.append(" size=").append(ref.get(ptt, "fileSize"));
        sb.append(" path=").append(local == null ? "" : local.getName());
        sb.append(" pathExists=").append(local != null && local.isFile());
        sb.append(" pathLen=").append(local == null ? -1 : local.length());
        sb.append(" transfer=").append(ref.get(ptt, "transferStatus"));
        sb.append(" progress=").append(ref.get(ptt, "progress"));
        sb.append(" play=").append(ref.get(ptt, "playState"));
        sb.append(" invalid=").append(ref.get(ptt, "invalidState"));
        sb.append(" uuidEmpty=").append(Ref.asStr(ref.get(ptt, "fileUuid")).isEmpty());
        sb.append(" waves=").append(waves instanceof List<?> items ? items.size() : -1);
    }

    /**
     * Ask the kernel to fetch inner merge-forward records for a just-sent card so the QQ client
     * viewer can open it via getMultiMsg instead of showing 消息加载失败.
     */
    public void prefetchForward(int chatType, String peerUid, long msgId) {
        MsgListResult result = getMultiMsg(chatType, peerUid, msgId);
        if (!result.ok()) L.e("getMultiMsg " + result.describe(), null);
    }

    /** Resolve a native merge-forward card by its parent message id. */
    public MsgListResult getMultiMsg(int chatType, String peerUid, long msgId) {
        MsgListResult result = new MsgListResult();
        if (msgId == 0 || peerUid == null || peerUid.isEmpty()) {
            result.msg = "missing contact or msgId";
            return result;
        }
        Object msgService = getMsgService();
        if (msgService == null) { result.msg = "kernel session not ready"; return result; }
        try {
            Object contact = ref.neu(CONTACT, chatType, peerUid, "");
            try {
                ref.call(msgService, "fetchLongMsg", contact, msgId);
            } catch (Throwable t) {
                L.e("fetchLongMsg", t);
            }
            final CountDownLatch latch = new CountDownLatch(1);
            final int[] code = new int[]{-1};
            final String[] wording = new String[]{""};
            final Object[] records = new Object[1];
            Object cb = Proxy.newProxyInstance(ref.cl,
                    new Class[]{ref.cls("com.tencent.qqnt.kernel.nativeinterface.IGetMultiMsgCallback")},
                    (proxy, m, args) -> {
                        if ("onResult".equals(m.getName()) && args != null && args.length >= 1) {
                            code[0] = Ref.asInt(args[0]);
                            if (args.length >= 2) wording[0] = Ref.asStr(args[1]);
                            if (args.length >= 3) records[0] = args[2];
                            latch.countDown();
                        }
                        return null;
                    });
            ref.call(msgService, "getMultiMsg", contact, msgId, msgId, cb);
            if (latch.await(8, TimeUnit.SECONDS)) {
                result.code = code[0];
                result.msg = wording[0] == null ? "" : wording[0];
                if (records[0] instanceof List<?> items) result.records = items;
            } else {
                result.timedOut = true;
                result.msg = "getMultiMsg timeout";
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            result.timedOut = true;
            result.msg = "getMultiMsg interrupted";
        } catch (Throwable t) {
            L.e("getMultiMsg", t);
            result.msg = String.valueOf(t);
        }
        return result;
    }

    /** Native merge-forward of already-sent messages. src and dest are usually the same contact. */
    public SendResult multiForward(int chatType, String peerUid, List<Long> msgIds,
                                   List<String> names) {
        return multiForward(chatType, peerUid, chatType, peerUid, msgIds, names);
    }

    /**
     * Native merge-forward where the source messages live in a different chat than the
     * destination (e.g. scaffolding messages parked in the bot's own self-chat, forwarded
     * into a group). Mirrors the manual QQ flow: select messages in chat A, forward to chat B.
     */
    public SendResult multiForward(int srcChatType, String srcPeerUid, int dstChatType,
                                   String dstPeerUid, List<Long> msgIds,
                                   List<String> names) {
        SendResult r = new SendResult();
        Object msgService = getMsgService();
        if (msgService == null) { r.msg = "kernel session not ready"; return r; }
        if (msgIds == null || msgIds.isEmpty()) { r.msg = "empty msg ids"; return r; }
        try {
            ArrayList<Object> infos = new ArrayList<>();
            String infoCls = "com.tencent.qqnt.kernel.nativeinterface.MultiMsgInfo";
            for (int i = 0; i < msgIds.size(); i++) {
                long id = msgIds.get(i);
                String name = (names != null && i < names.size() && names.get(i) != null)
                        ? names.get(i) : "";
                infos.add(ref.neu(infoCls, id, name));
            }
            Object src = ref.neu(CONTACT, srcChatType, srcPeerUid, "");
            Object dst = ref.neu(CONTACT, dstChatType, dstPeerUid, "");
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicInteger code = new AtomicInteger(-1);
            final String[] wording = new String[]{""};
            Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(IOPERATE_CB)},
                    (proxy, m, args) -> {
                        if (m.getName().equals("onResult") && args != null && args.length >= 1) {
                            code.set(Ref.asInt(args[0]));
                            if (args.length >= 2) wording[0] = Ref.asStr(args[1]);
                            latch.countDown();
                        }
                        return null;
                    });
            ref.call(msgService, "multiForwardMsg", infos, src, dst, cb);
            if (latch.await(20, TimeUnit.SECONDS)) {
                r.code = code.get();
                r.msg = wording[0];
            } else {
                r.code = -1;
                r.msg = "multiForwardMsg timeout";
            }
        } catch (Throwable t) {
            L.e("multiForwardMsg", t);
            r.msg = String.valueOf(t);
        }
        return r;
    }

    /** Query local/roamed message history around a message sequence; blocks up to 15 seconds. */
    public static final class MsgListResult {
        public int code = -1;
        public String msg = "";
        public boolean timedOut;
        public List<?> records = Collections.emptyList();
        public String trace = "";
        public final Map<String, String> texts = new HashMap<>();
        public boolean ok() { return !timedOut && code == 0; }
        public String describe() {
            if (timedOut) return msg == null || msg.isEmpty() ? "timeout" : msg;
            if (msg == null || msg.isEmpty()) return "code=" + code;
            return "code=" + code + " " + msg;
        }
    }

    public static final class Anchor {
        public long msgId;
        public long msgSeq;
        public long msgTime;
    }

    private static String describeList(MsgListResult r) {
        if (r == null) return "null";
        int n = r.records == null ? -1 : r.records.size();
        return r.describe() + " n=" + n;
    }

    private static boolean hasRecords(MsgListResult r) {
        return r != null && r.records != null && !r.records.isEmpty();
    }

    private boolean hasElements(MsgListResult r) {
        if (!hasRecords(r)) return false;
        for (Object rec : r.records) {
            if (recordHasElements(rec)) return true;
        }
        return false;
    }

    private boolean recordHasElements(Object rec) {
        if (rec == null) return false;
        try {
            Object els = ref.get(rec, "elements");
            if (!(els instanceof List<?> items)) return false;
            for (Object e : items) {
                if (e == null) continue;
                int et = Ref.asInt(ref.get(e, "elementType"));
                if (et == 1) {
                    Object t = ref.get(e, "textElement");
                    String c = t == null ? "" : Ref.asStr(ref.get(t, "content"));
                    if (c != null && !c.isEmpty()) return true;
                    continue;
                }
                if (et != 0) return true;
            }
            return false;
        } catch (Throwable ignore) {
            return false;
        }
    }

    private void fillAnchor(Anchor a, MsgListResult r) {
        if (a.msgId != 0 || !hasRecords(r)) return;
        Object rec = r.records.get(r.records.size() - 1);
        try {
            a.msgId = Ref.asLong(ref.get(rec, "msgId"));
            a.msgSeq = Ref.asLong(ref.get(rec, "msgSeq"));
            a.msgTime = Ref.asLong(ref.get(rec, "msgTime"));
        } catch (Throwable ignore) {}
    }

    /**
     * 历史查询（9.5.5 的 getMsgs/getLatestDbMsgs）对图文混排的 subMsgType=3 记录只带回文本，
     * 媒体元素要按 msgId 重新取完整记录。空壳记录也走同一批补齐。
     */
    boolean recordNeedsHydrate(Object rec) {
        if (!recordHasElements(rec)) return true;
        try {
            if (Ref.asInt(ref.get(rec, "msgType")) != 2 || Ref.asInt(ref.get(rec, "subMsgType")) != 3) return false;
            Object els = ref.get(rec, "elements");
            return els instanceof List<?> list && list.size() > 1;
        } catch (Throwable ignore) {
            return false;
        }
    }

    private MsgListResult hydrate(int chatType, String peerUid, MsgListResult src) {
        if (!hasRecords(src)) return src;
        ArrayList<Object> full = new ArrayList<>(src.records.size());
        ArrayList<Long> missing = new ArrayList<>();
        for (Object rec : src.records) {
            if (!recordNeedsHydrate(rec)) {
                full.add(rec);
                continue;
            }
            long id = 0;
            try { id = Ref.asLong(ref.get(rec, "msgId")); } catch (Throwable ignore) {}
            if (id != 0) missing.add(id);
            full.add(rec);
        }
        if (missing.isEmpty()) return src;
        // 一条历史页里五十条空壳，原来要发五十次 getMsgsByMsgId；内核这个接口本来就收
        // ArrayList<Long>，一次取回整页，冷启动翻旧消息的延迟从几十次往返降到一次。
        MsgListResult got = getMsgsByMsgIds(chatType, peerUid, missing);
        if (!hasRecords(got)) return src;
        Map<Long, Object> byId = new HashMap<>();
        for (Object rec : got.records) {
            try { byId.put(Ref.asLong(ref.get(rec, "msgId")), rec); } catch (Throwable ignore) {}
        }
        boolean changed = false;
        for (int i = 0; i < full.size(); i++) {
            Object old = full.get(i);
            if (!recordNeedsHydrate(old)) continue;
            long id = 0;
            try { id = Ref.asLong(ref.get(old, "msgId")); } catch (Throwable ignore) {}
            Object replacement = byId.get(id);
            if (replacement != null) {
                full.set(i, replacement);
                changed = true;
            }
        }
        if (changed) src.records = full;
        return src;
    }

    @SuppressWarnings("unchecked")
    private List<?> takeRecords(Object holder) {
        if (!(holder instanceof List<?> items)) return Collections.emptyList();
        List<?> raw = items;
        ArrayList<Object> out = new ArrayList<>(raw.size());
        for (Object o : raw) {
            if (o == null) continue;
            out.add(Convert.unwrapRecord(o));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    public MsgListResult getMsgs(int chatType, String peerUid, long messageSeq, int count) {
        return getMsgs(chatType, peerUid, messageSeq, count, true);
    }

    /** queryOrder=true walks toward older messages; false walks toward newer messages. */
    public MsgListResult getMsgs(int chatType, String peerUid, long messageSeq, int count,
                                 boolean queryOrder) {
        MsgListResult r = new MsgListResult();
        Object msgService = getMsgService();
        if (msgService == null) {
            r.msg = "kernel session not ready";
            return r;
        }
        count = Math.max(1, Math.min(100, count));
        try {
            Object contact = ref.neu(CONTACT, chatType, peerUid, "");
            final Object[] holder = new Object[1];
            final int[] code = new int[]{-1};
            final String[] wording = new String[]{""};
            CountDownLatch latch = new CountDownLatch(1);
            Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(MSG_OPERATE_CB)}, (p, m, a) -> {
                if ("onResult".equals(m.getName()) && a != null && a.length >= 1) {
                    code[0] = Ref.asInt(a[0]);
                    if (a.length >= 2) wording[0] = Ref.asStr(a[1]);
                    if (a.length >= 3) holder[0] = a[2];
                    latch.countDown();
                }
                return null;
            });
            if (messageSeq > 0) {
                ref.call(msgService, "getMsgsBySeqAndCount", contact, messageSeq, count,
                        queryOrder, true, cb);
            } else {
                ref.call(msgService, "getMsgs", contact, 0L, count, queryOrder, cb);
            }
            if (!latch.await(15, TimeUnit.SECONDS)) {
                r.timedOut = true;
                r.msg = "getMsgs timeout";
                return r;
            }
            r.code = code[0];
            r.msg = wording[0] == null ? "" : wording[0];
            r.records = takeRecords(holder[0]);
        } catch (Throwable t) {
            L.e("getMsgs history", t);
            r.msg = String.valueOf(t);
        }
        return r;
    }

    /** NapCat getMsgHistory: include own messages; msgId=0 means latest. */
    public MsgListResult getMsgsIncludeSelf(int chatType, String peerUid, long msgId, int count,
                                            boolean queryOrder) {
        MsgListResult r = new MsgListResult();
        Object msgService = getMsgService();
        if (msgService == null) {
            r.msg = "kernel session not ready";
            return r;
        }
        count = Math.max(1, Math.min(100, count));
        try {
            Object contact = ref.neu(CONTACT, chatType, peerUid, "");
            final Object[] holder = new Object[1];
            final int[] code = new int[]{-1};
            final String[] wording = new String[]{""};
            CountDownLatch latch = new CountDownLatch(1);
            Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(MSG_OPERATE_CB)}, (p, m, a) -> {
                if ("onResult".equals(m.getName()) && a != null && a.length >= 1) {
                    code[0] = Ref.asInt(a[0]);
                    if (a.length >= 2) wording[0] = Ref.asStr(a[1]);
                    if (a.length >= 3) holder[0] = a[2];
                    latch.countDown();
                }
                return null;
            });
            ref.call(msgService, "getMsgsIncludeSelf", contact, msgId, count, queryOrder, cb);
            if (!latch.await(15, TimeUnit.SECONDS)) {
                r.timedOut = true;
                r.msg = "getMsgsIncludeSelf timeout";
                return r;
            }
            r.code = code[0];
            r.msg = wording[0] == null ? "" : wording[0];
            r.records = takeRecords(holder[0]);
        } catch (Throwable t) {
            L.e("getMsgsIncludeSelf", t);
            r.msg = String.valueOf(t);
        }
        return r;
    }

    public MsgListResult getAioFirstViewLatestMsgs(int chatType, String peerUid, int count) {
        MsgListResult r = new MsgListResult();
        Object msgService = getMsgService();
        if (msgService == null) {
            r.msg = "kernel session not ready";
            return r;
        }
        count = Math.max(1, Math.min(100, count));
        try {
            Object contact = ref.neu(CONTACT, chatType, peerUid, "");
            final Object[] holder = new Object[1];
            final int[] code = new int[]{-1};
            final String[] wording = new String[]{""};
            CountDownLatch latch = new CountDownLatch(1);
            Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(AIO_FIRST_CB)}, (p, m, a) -> {
                if ("onResult".equals(m.getName()) && a != null && a.length >= 1) {
                    code[0] = Ref.asInt(a[0]);
                    if (a.length >= 2) wording[0] = Ref.asStr(a[1]);
                    if (a.length >= 3) holder[0] = a[2];
                    latch.countDown();
                }
                return null;
            });
            ref.call(msgService, "getAioFirstViewLatestMsgs", contact, count, cb);
            if (!latch.await(15, TimeUnit.SECONDS)) {
                r.timedOut = true;
                r.msg = "getAioFirstViewLatestMsgs timeout";
                return r;
            }
            r.code = code[0];
            r.msg = wording[0] == null ? "" : wording[0];
            r.records = takeRecords(holder[0]);
        } catch (Throwable t) {
            L.e("getAioFirstViewLatestMsgs", t);
            r.msg = String.valueOf(t);
        }
        return r;
    }

    /** Local NT DB latest messages; does not depend on the in-memory AIO window. */
    public MsgListResult getLatestDbMsgs(int chatType, String peerUid, int count) {
        MsgListResult r = new MsgListResult();
        Object msgService = getMsgService();
        if (msgService == null) {
            r.msg = "kernel session not ready";
            return r;
        }
        count = Math.max(1, Math.min(100, count));
        try {
            Object contact = ref.neu(CONTACT, chatType, peerUid, "");
            final Object[] holder = new Object[1];
            final int[] code = new int[]{-1};
            final String[] wording = new String[]{""};
            CountDownLatch latch = new CountDownLatch(1);
            Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(MSG_OPERATE_CB)}, (p, m, a) -> {
                if ("onResult".equals(m.getName()) && a != null && a.length >= 1) {
                    code[0] = Ref.asInt(a[0]);
                    if (a.length >= 2) wording[0] = Ref.asStr(a[1]);
                    if (a.length >= 3) holder[0] = a[2];
                    latch.countDown();
                }
                return null;
            });
            ref.call(msgService, "getLatestDbMsgs", contact, count, cb);
            if (!latch.await(15, TimeUnit.SECONDS)) {
                r.timedOut = true;
                r.msg = "getLatestDbMsgs timeout";
                return r;
            }
            r.code = code[0];
            r.msg = wording[0] == null ? "" : wording[0];
            r.records = takeRecords(holder[0]);
        } catch (Throwable t) {
            L.e("getLatestDbMsgs", t);
            r.msg = String.valueOf(t);
        }
        return r;
    }

    public MsgListResult getLastMessageList(int chatType, String peerUid) {
        MsgListResult r = new MsgListResult();
        Object msgService = getMsgService();
        if (msgService == null) {
            r.msg = "kernel session not ready";
            return r;
        }
        try {
            ArrayList<Object> contacts = new ArrayList<>();
            contacts.add(ref.neu(CONTACT, chatType, peerUid, ""));
            final Object[] holder = new Object[1];
            final int[] code = new int[]{-1};
            final String[] wording = new String[]{""};
            CountDownLatch latch = new CountDownLatch(1);
            Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(MSG_OPERATE_CB)}, (p, m, a) -> {
                if ("onResult".equals(m.getName()) && a != null && a.length >= 1) {
                    code[0] = Ref.asInt(a[0]);
                    if (a.length >= 2) wording[0] = Ref.asStr(a[1]);
                    if (a.length >= 3) holder[0] = a[2];
                    latch.countDown();
                }
                return null;
            });
            ref.call(msgService, "getLastMessageList", contacts, cb);
            if (!latch.await(15, TimeUnit.SECONDS)) {
                r.timedOut = true;
                r.msg = "getLastMessageList timeout";
                return r;
            }
            r.code = code[0];
            r.msg = wording[0] == null ? "" : wording[0];
            r.records = takeRecords(holder[0]);
        } catch (Throwable t) {
            L.e("getLastMessageList", t);
            r.msg = String.valueOf(t);
        }
        return r;
    }

    /**
     * 最近会话（按活跃顺序），每项 {chatType, peerUid, peerUin}。全库检索用它挑先搜哪些会话：
     * 常聊的群/好友排在前面，内存与内核都不用一次扫完所有联系人。
     */
    public List<String[]> recentPeers(int limit) {
        List<String[]> out = new ArrayList<>();
        try {
            Object svc = getRecentContactService();
            if (svc == null) return out;
            Object info;
            try { info = ref.call(svc, "getRecentContactListSyncLimit", Math.max(1, limit)); }
            catch (Throwable ignore) { info = ref.call(svc, "getRecentContactListSync"); }
            if (info == null) return out;
            Object list = ref.get(info, "changedList");
            if (!(list instanceof List<?> items)) return out;
            for (Object c : items) {
                if (c == null) continue;
                int type = Ref.asInt(ref.get(c, "chatType"));
                if (type != CT_C2C && type != CT_GROUP) continue;
                String uid = Ref.asStr(ref.get(c, "peerUid"));
                long uin = Ref.asLong(ref.get(c, "peerUin"));
                if (uid.isEmpty() && uin != 0) uid = String.valueOf(uin);
                if (uid.isEmpty()) continue;
                out.add(new String[]{String.valueOf(type), uid, String.valueOf(uin)});
            }
        } catch (Throwable t) {
            L.e("recentPeers", t);
        }
        return out;
    }

    public Anchor recentAnchor(int chatType, String peerUid) {
        Anchor a = new Anchor();
        try {
            Object svc = getRecentContactService();
            if (svc == null) return a;
            Object info;
            try { info = ref.call(svc, "getRecentContactListSyncLimit", 400); }
            catch (Throwable ignore) { info = ref.call(svc, "getRecentContactListSync"); }
            if (info == null) return a;
            Object list = ref.get(info, "changedList");
            if (!(list instanceof List<?> items)) return a;
            long wantUin = 0;
            try { wantUin = Long.parseLong(peerUid); } catch (Exception ignore) {}
            for (Object c : items) {
                if (c == null) continue;
                if (Ref.asInt(ref.get(c, "chatType")) != chatType) continue;
                String uid = Ref.asStr(ref.get(c, "peerUid"));
                long uin = Ref.asLong(ref.get(c, "peerUin"));
                boolean match = (peerUid != null && peerUid.equals(uid))
                        || (wantUin != 0 && uin == wantUin)
                        || (wantUin != 0 && String.valueOf(wantUin).equals(uid));
                if (!match) continue;
                a.msgId = Ref.asLong(ref.get(c, "msgId"));
                a.msgSeq = Ref.asLong(ref.get(c, "msgSeq"));
                a.msgTime = Ref.asLong(ref.get(c, "msgTime"));
                return a;
            }
        } catch (Throwable t) {
            L.e("recentAnchor", t);
        }
        return a;
    }

    /** Latest / paged history. Prefers the local NT DB over the in-memory AIO window. */
    public MsgListResult getHistory(int chatType, String peerUid, long messageSeq, int count,
                                    boolean queryOrder) {
        final boolean debug = L.verbose();
        StringBuilder trace = debug ? new StringBuilder("hist3 peer=").append(peerUid)
                .append(" seq=").append(messageSeq) : null;
        if (messageSeq > 0) {
            MsgListResult bySeq = hydrate(chatType, peerUid,
                    getMsgs(chatType, peerUid, messageSeq, count, queryOrder));
            if (debug) trace.append(" bySeq=").append(describeList(bySeq)).append(hasElements(bySeq) ? "+el" : "");
            if (hasElements(bySeq)) return finishHistory(bySeq, trace);
            // 游标查询成功但记录是空壳：这一页仍然属于请求的位置，不要退到「最新一页」，
            // 那会把旧游标悄悄变成第一页，客户端翻页时看到重复内容。
            if (hasRecords(bySeq) && messageSeq > 0 && bySeq.ok()) return finishHistory(bySeq, trace);
        }
        MsgListResult db = getLatestDbMsgs(chatType, peerUid, count);
        if (debug) trace.append(" db=").append(describeList(db)).append(hasElements(db) ? "+el" : "");
        if (hasElements(db)) return finishHistory(hydrate(chatType, peerUid, db), trace);
        MsgListResult include = hydrate(chatType, peerUid,
                getMsgsIncludeSelf(chatType, peerUid, 0, count, queryOrder));
        if (debug) trace.append(" inc0=").append(describeList(include)).append(hasElements(include) ? "+el" : "");
        if (hasElements(include)) return finishHistory(include, trace);
        MsgListResult aio = hydrate(chatType, peerUid, getAioFirstViewLatestMsgs(chatType, peerUid, count));
        if (debug) trace.append(" aio=").append(describeList(aio)).append(hasElements(aio) ? "+el" : "");
        if (hasElements(aio)) return finishHistory(aio, trace);
        MsgListResult last = getLastMessageList(chatType, peerUid);
        if (debug) trace.append(" last=").append(describeList(last));
        Anchor a = recentAnchor(chatType, peerUid);
        fillAnchor(a, db);
        fillAnchor(a, last);
        fillAnchor(a, include);
        if (debug) trace.append(" anchor=").append(a.msgId).append('/').append(a.msgSeq);
        if (a.msgId != 0) {
            MsgListResult fromId = hydrate(chatType, peerUid,
                    getMsgsIncludeSelf(chatType, peerUid, a.msgId, count, queryOrder));
            if (debug) trace.append(" incId=").append(describeList(fromId)).append(hasElements(fromId) ? "+el" : "");
            if (hasElements(fromId)) return finishHistory(fromId, trace);
        }
        if (a.msgSeq != 0) {
            MsgListResult bySeqA = hydrate(chatType, peerUid,
                    getMsgs(chatType, peerUid, a.msgSeq, count, queryOrder));
            if (debug) trace.append(" bySeqA=").append(describeList(bySeqA)).append(hasElements(bySeqA) ? "+el" : "");
            if (hasElements(bySeqA)) return finishHistory(bySeqA, trace);
        }
        MsgListResult queried = hydrate(chatType, peerUid,
                queryMsgs(chatType, peerUid, a.msgId, a.msgTime,
                        a.msgSeq != 0 ? a.msgSeq : messageSeq, count, queryOrder));
        if (debug) trace.append(" query=").append(describeList(queried)).append(hasElements(queried) ? "+el" : "");
        if (hasElements(queried)) return finishHistory(queried, trace);
        if (hasRecords(db)) return finishHistory(hydrate(chatType, peerUid, db), trace);
        if (hasRecords(last)) return finishHistory(hydrate(chatType, peerUid, last), trace);
        MsgListResult fallback = hydrate(chatType, peerUid, messageSeq > 0
                ? getMsgs(chatType, peerUid, messageSeq, count, queryOrder)
                : getMsgs(chatType, peerUid, 0, count, queryOrder));
        if (debug) trace.append(" get0=").append(describeList(fallback));
        return finishHistory(fallback, trace);
    }

    /** Plain text from a MsgRecord, using the same field reads as history sampling. */
    public String peekRecordText(Object rec) {
        if (rec == null) return "";
        try {
            Object els = ref.get(rec, "elements");
            if (!(els instanceof List<?> items)) return "";
            StringBuilder sb = new StringBuilder();
            for (Object e : items) {
                if (e == null) continue;
                if (Ref.asInt(ref.get(e, "elementType")) != 1) continue;
                Object t = ref.get(e, "textElement");
                String c = t == null ? "" : Ref.asStr(ref.get(t, "content"));
                if (c != null && !c.isEmpty()) sb.append(c);
            }
            return sb.toString();
        } catch (Throwable ignore) {
            return "";
        }
    }

    private String sampleRecord(MsgListResult r) {
        if (!hasRecords(r)) return "none";
        Object rec = r.records.get(0);
        try {
            Object els = ref.get(rec, "elements");
            int n = els instanceof List<?> list ? list.size() : -1;
            int et = -1;
            int textLen = -1;
            String textHead = "";
            if (els instanceof List && n > 0) {
                Object e0 = ((List<?>) els).get(0);
                et = e0 == null ? -2 : Ref.asInt(ref.get(e0, "elementType"));
                if (et == 1 && e0 != null) {
                    Object t = ref.get(e0, "textElement");
                    String c = t == null ? "" : Ref.asStr(ref.get(t, "content"));
                    textLen = c.length();
                    textHead = c.length() <= 24 ? c : c.substring(0, 24);
                    textHead = textHead.replace('\n', ' ').replace('\r', ' ');
                }
            }
            return rec.getClass().getSimpleName()
                    + " ct=" + ref.get(rec, "chatType")
                    + " mt=" + ref.get(rec, "msgType")
                    + " sub=" + ref.get(rec, "subMsgType")
                    + " time=" + ref.get(rec, "msgTime")
                    + " seq=" + ref.get(rec, "msgSeq")
                    + " id=" + ref.get(rec, "msgId")
                    + " suin=" + ref.get(rec, "senderUin")
                    + " peer=" + ref.get(rec, "peerUid")
                    + " puin=" + ref.get(rec, "peerUin")
                    + " els=" + n + " et0=" + et + " textLen=" + textLen
                    + " text=\"" + textHead + "\""
                    + " recall=" + ref.get(rec, "recallTime");
        } catch (Throwable t) {
            return "err:" + t;
        }
    }

    private MsgListResult finishHistory(MsgListResult r, StringBuilder trace) {
        if (r == null) r = new MsgListResult();
        if (r.records != null) {
            for (Object rec : r.records) {
                if (rec == null) continue;
                try {
                    long id = Ref.asLong(ref.get(rec, "msgId"));
                    String text = peekRecordText(rec);
                    if (id != 0 && text != null && !text.isEmpty())
                        r.texts.put(String.valueOf(id), text);
                } catch (Throwable ignore) {}
            }
        }
        if (trace != null) {
            trace.append(" sample=").append(sampleRecord(r));
            if (!r.texts.isEmpty()) trace.append(" texts=").append(r.texts.size());
            r.trace = trace.toString();
            L.d(r.trace);
            // Same reasoning as dumpSent: the trace belongs in logcat, not in a file in Android/data.
            try {
                File f = Paths.of("history.txt");
                try (FileWriter w = new FileWriter(f, false)) { w.write(r.trace); }
            } catch (Throwable ignore) {}
        }
        return r;
    }

    /** Local NT DB query; works when the in-memory AIO list is still empty after a cold start. */
    public MsgListResult queryMsgs(int chatType, String peerUid, long messageSeq, int count,
                                   boolean queryOrder) {
        return queryMsgs(chatType, peerUid, 0L, 0L, messageSeq, count, queryOrder);
    }

    public MsgListResult queryMsgs(int chatType, String peerUid, long msgId, long msgTime,
                                   long messageSeq, int count, boolean queryOrder) {
        MsgListResult r = new MsgListResult();
        Object msgService = getMsgService();
        if (msgService == null) {
            r.msg = "kernel session not ready";
            return r;
        }
        count = Math.max(1, Math.min(100, count));
        try {
            Object chat = ref.neu("com.tencent.qqnt.kernel.nativeinterface.ChatInfo",
                    chatType, peerUid == null ? "" : peerUid);
            Object params = ref.neu("com.tencent.qqnt.kernel.nativeinterface.QueryMsgsParams");
            ref.set(params, "chatInfo", chat);
            ref.set(params, "pageLimit", count);
            ref.set(params, "isReverseOrder", queryOrder);
            ref.set(params, "isIncludeCurrent", Boolean.TRUE);
            ref.set(params, "filterMsgFromTime", 0L);
            ref.set(params, "filterMsgToTime", System.currentTimeMillis() / 1000);
            ref.set(params, "filterMsgType", new ArrayList<>());
            ref.set(params, "filterSendersUid", new ArrayList<String>());
            final Object[] holder = new Object[1];
            final int[] code = new int[]{-1};
            final String[] wording = new String[]{""};
            CountDownLatch latch = new CountDownLatch(1);
            Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(MSG_OPERATE_CB)}, (p, m, a) -> {
                if ("onResult".equals(m.getName()) && a != null && a.length >= 1) {
                    code[0] = Ref.asInt(a[0]);
                    if (a.length >= 2) wording[0] = Ref.asStr(a[1]);
                    if (a.length >= 3) holder[0] = a[2];
                    latch.countDown();
                }
                return null;
            });
            try {
                ref.call(msgService, "queryMsgsWithFilterEx", msgId, msgTime, messageSeq, params, cb);
            } catch (Throwable first) {
                ref.call(msgService, "queryMsgsWithFilter", msgId, msgTime, params, cb);
            }
            if (!latch.await(15, TimeUnit.SECONDS)) {
                r.timedOut = true;
                r.msg = "queryMsgs timeout";
                return r;
            }
            r.code = code[0];
            r.msg = wording[0] == null ? "" : wording[0];
            r.records = takeRecords(holder[0]);
        } catch (Throwable t) {
            L.e("queryMsgs", t);
            r.msg = String.valueOf(t);
        }
        return r;
    }

    /** Retry getMsgsByMsgId; just-sent records are often not indexed on the first tick. */
    public Object fetchRecord(int chatType, String peerUid, long msgId) {
        if (msgId == 0) return null;
        for (int i = 0; i < 6; i++) {
            if (i > 0) {
                try { Thread.sleep(250); } catch (InterruptedException ignore) {}
            }
            MsgListResult got = getMsgsByMsgId(chatType, peerUid, msgId);
            if (got.ok() && got.records != null && !got.records.isEmpty())
                return got.records.get(0);
        }
        MsgListResult hist = getMsgsIncludeSelf(chatType, peerUid, 0, 20, true);
        if (hist.ok() && hist.records != null) {
            for (Object rec : hist.records) {
                if (Ref.asLong(ref.get(rec, "msgId")) == msgId) return rec;
            }
        }
        return null;
    }

    public MsgListResult getMsgsByMsgId(int chatType, String peerUid, long msgId) {
        return getMsgsByMsgIds(chatType, peerUid, msgId == 0 ? Collections.emptyList() : Collections.singletonList(msgId));
    }

    /** 批量按 msgId 取记录：整页空壳一次补齐，内部只发一条内核请求。 */
    public MsgListResult getMsgsByMsgIds(int chatType, String peerUid, Collection<Long> ids) {
        MsgListResult r = new MsgListResult();
        Object msgService = getMsgService();
        if (msgService == null) {
            r.msg = "kernel session not ready";
            return r;
        }
        if (ids == null || ids.isEmpty()) {
            r.msg = "missing msgId";
            return r;
        }
        try {
            Object contact = ref.neu(CONTACT, chatType, peerUid, "");
            ArrayList<Long> list = new ArrayList<>(ids.size());
            for (Long id : ids) if (id != null && id != 0) list.add(id);
            if (list.isEmpty()) { r.msg = "missing msgId"; return r; }
            final Object[] holder = new Object[1];
            final int[] code = new int[]{-1};
            final String[] wording = new String[]{""};
            CountDownLatch latch = new CountDownLatch(1);
            Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(MSG_OPERATE_CB)}, (p, m, a) -> {
                if ("onResult".equals(m.getName()) && a != null && a.length >= 1) {
                    code[0] = Ref.asInt(a[0]);
                    if (a.length >= 2) wording[0] = Ref.asStr(a[1]);
                    if (a.length >= 3) holder[0] = a[2];
                    latch.countDown();
                }
                return null;
            });
            ref.call(msgService, "getMsgsByMsgId", contact, list, cb);
            if (!latch.await(15, TimeUnit.SECONDS)) {
                r.timedOut = true;
                r.msg = "getMsgsByMsgId timeout";
                return r;
            }
            r.code = code[0];
            r.msg = wording[0] == null ? "" : wording[0];
            r.records = takeRecords(holder[0]);
        } catch (Throwable t) {
            L.e("getMsgsByMsgIds", t);
            r.msg = String.valueOf(t);
        }
        return r;
    }

    /** Ask QQ NT to materialize a received rich-media element and return its callback path. */
    public String downloadRichMedia(int chatType, String peerUid, long msgId, long elementId) {
        return downloadRichMedia(chatType, peerUid, msgId, elementId, 0L);
    }

    public String downloadRichMedia(int chatType, String peerUid, long msgId, long elementId,
                                    long fileModelId) {
        Object msgService = getMsgService();
        if (msgService == null || chatType == 0 || peerUid == null || peerUid.isEmpty()
                || msgId == 0) return "";
        String key = mediaDownloadKey(msgId, elementId);
        MediaDownload pending = new MediaDownload();
        mediaDownloads.put(key, pending);
        try {
            Class<?>[] types = new Class[]{long.class, String.class, int.class, long.class,
                    int.class, int.class, String.class, long.class, int.class, int.class};
            Object req = ref.neuTyped(RICH_MEDIA_GET_REQ, types,
                    new Object[]{msgId, peerUid, chatType, elementId,
                            1, 0, "", fileModelId, 0, 1});
            ref.call(msgService, "downloadRichMedia", req);
            if (!pending.latch.await(30, TimeUnit.SECONDS)) return "";
            if (pending.errorCode != 0) {
                L.e("downloadRichMedia code=" + pending.errorCode + " " + pending.errorMessage, null);
                return "";
            }
            if (pending.path == null || pending.path.isEmpty()) {
                L.e("downloadRichMedia empty path elem=" + elementId, null);
                return "";
            }
            File result = new File(pending.path);
            return result.isFile() && result.length() > 0 ? result.getAbsolutePath() : "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        } catch (Throwable t) {
            L.e("downloadRichMedia", t);
            return "";
        } finally {
            mediaDownloads.remove(key, pending);
        }
    }

    /**
     * Video original file is often missing from {@code downloadRichMedia}; NapCat uses
     * {@code getVideoPlayUrlV2} (codec H264, downSourceType=1, triggerType=1).
     */
    public String getVideoPlayUrl(int chatType, String peerUid, long msgId, long elementId) {
        Object rms = getRichMediaService();
        if (rms == null || chatType == 0 || peerUid == null || peerUid.isEmpty() || msgId == 0)
            return "";
        try {
            final CountDownLatch latch = new CountDownLatch(1);
            final String[] url = {""};
            final int[] code = {-1};
            Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(VIDEO_URL_CB)}, (p, m, args) -> {
                if ("onResult".equals(m.getName()) && args != null && args.length >= 1) {
                    code[0] = Ref.asInt(args[0]);
                    if (args.length >= 3 && args[2] != null) url[0] = firstVideoUrl(args[2]);
                    latch.countDown();
                }
                return defOf(m.getReturnType());
            });
            Object contact = ref.neu(CONTACT, chatType, peerUid, "");
            Object codec = ref.getStatic(VIDEO_CODEC, "KCODECFORMATH264");
            Object ex = ref.neu(RM_EX_PARAMS, 1, 1);
            ref.call(rms, "getVideoPlayUrlV2", contact, msgId, elementId, codec, ex, cb);
            if (!latch.await(20, TimeUnit.SECONDS)) return "";
            if (code[0] != 0) {
                L.e("getVideoPlayUrlV2 code=" + code[0], null);
                return "";
            }
            return url[0] == null ? "" : url[0];
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        } catch (Throwable t) {
            L.e("getVideoPlayUrl", t);
            return "";
        }
    }

    private String firstVideoUrl(Object result) {
        try {
            for (String field : new String[]{"domainUrl", "v4IpUrl", "v6IpUrl"}) {
                Object list = ref.get(result, field);
                if (!(list instanceof List<?> items)) continue;
                for (Object info : items) {
                    if (info == null) continue;
                    String u = Ref.asStr(ref.get(info, "url"));
                    if (u != null && !u.isEmpty()) return u;
                }
            }
        } catch (Throwable ignore) {}
        return "";
    }


    // ---------- group queries ----------
    private final Map<Long, Object> groupInfoCache = new ConcurrentHashMap<>();

    public long groupVersion() { return groupVersion.get(); }

    public long memberVersion(long groupCode) {
        Long v = memberVersions.get(groupCode);
        return v == null ? 0L : v;
    }

    private void bumpMemberVersion(long groupCode) {
        if (groupCode != 0) memberVersions.merge(groupCode, 1L, Long::sum);
    }
    private volatile boolean groupListenerRegistered;
    private volatile Object groupListenerSession;
    private volatile boolean buddyListenerRegistered;
    private volatile Object buddyListenerSession;

    private synchronized void tryRegisterGroupListener() {
        Object targetSession = session;
        if (targetSession == null) return;
        if (groupListenerRegistered && groupListenerSession == targetSession) return;
        Object gs = getGroupService();
        if (gs == null) return;
        try {
            Class<?> li = ref.cls(GROUP_LISTENER);
            Object proxy = Proxy.newProxyInstance(ref.cl, new Class[]{li}, (p, m, args) -> {
                try {
                    String name = m.getName();
                    if ("onGroupListUpdate".equals(name) && args != null && args.length >= 2
                            && args[1] instanceof List) {
                        String update = args[0] == null ? "" : String.valueOf(args[0]).toUpperCase();
                        groupVersion.incrementAndGet();
                        for (Object gi : (List<?>) args[1]) {
                            long code = Ref.asLong(ref.get(gi, "groupCode"));
                            if (code == 0) continue;
                            if (update.contains("DELETE") || update.contains("REMOVE")
                                    || update.contains("DEL") || update.contains("QUIT")
                                    || update.contains("EXIT")) {
                                groupInfoCache.remove(code);
                                groupNameCache.remove(code);
                            } else {
                                Object merged = mergeGroupInfo(groupInfoCache.get(code), gi);
                                groupInfoCache.put(code, merged);
                                String gname = groupNameFromInfo(merged);
                                if (!gname.isEmpty()) groupNameCache.put(code, gname);
                                noteOwnRole(code, merged);
                            }
                        }
                    }
                    if ("onMemberInfoChange".equals(name) && args != null && args.length >= 3
                            && args[2] instanceof Map<?, ?> changed) {
                        memberInfoChanged(Ref.asLong(args[0]), changed);
                    }
                    if ("onShutUpMemberListChanged".equals(name) && args != null && args.length >= 2
                            && args[0] instanceof Number) {
                        deliverGroupEvent("shutup", Ref.asLong(args[0]), args[1]);
                    }
                    if ("onGroupMemberLevelInfoChange".equals(name) && args != null && args.length >= 2
                            && args[0] instanceof Number) {
                        deliverGroupEvent("level", Ref.asLong(args[0]), args[1]);
                    }
                    if ("onGroupExtListUpdate".equals(name) && args != null && args.length >= 2) {
                        deliverGroupEvent("ext", 0, args[1]);
                    }
                    Listener l = listener;
                    if (l != null && args != null) {
                        if ("onMemberListChange".equals(name) && args.length >= 1 && args[0] != null) {
                            try {
                                bumpMemberEpoch(Ref.asLong(ref.get(args[0], "groupCode")));
                            } catch (Throwable ignore) {}
                            l.onMemberListChange(args[0]);
                        }
                        if ("onGroupListUpdate".equals(name) && args.length >= 2
                                && args[1] instanceof List)
                            l.onGroupListUpdate(args[0], (List<?>) args[1]);
                        List<?> notifies = extractGroupNotifies(name, args);
                        if (notifies != null && !notifies.isEmpty()) l.onGroupNotifies(notifies);
                    }
                } catch (Throwable t) {
                    L.e("groupListener." + m.getName(), t);
                }
                return defOf(m.getReturnType());
            });
            ref.call(gs, "addKernelGroupListener", proxy);
            if (session != targetSession) return;
            groupListenerSession = targetSession;
            groupListenerRegistered = true;
            L.i("Registered IKernelGroupListener (group list + notifies)");
        } catch (Throwable t) {
            L.e("register group listener", t);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<?> extractGroupNotifies(String name, Object[] args) {
        Object list = null;
        if ("onGroupNotifiesUpdated".equals(name) && args.length >= 2) list = args[1];
        else if ("onGroupNotifiesUpdatedV2".equals(name) && args.length >= 3) list = args[2];
        else if ("onGroupSingleScreenNotifies".equals(name) && args.length >= 3) list = args[2];
        else if ("onGroupSingleScreenNotifiesV2".equals(name) && args.length >= 6) list = args[5];
        return list instanceof List<?> items ? items : null;
    }

    private synchronized void tryRegisterBuddyListener() {
        Object targetSession = session;
        if (targetSession == null) return;
        if (buddyListenerRegistered && buddyListenerSession == targetSession) return;
        Object buddy = getBuddyService();
        if (buddy == null) return;
        try {
            Class<?> li = ref.cls(BUDDY_LISTENER);
            Object proxy = Proxy.newProxyInstance(ref.cl, new Class[]{li}, (p, m, args) -> {
                try {
                    if ("onBuddyReqChange".equals(m.getName()) && args != null && args.length >= 1
                            && args[0] != null) {
                        Listener l = listener;
                        if (l != null) l.onBuddyReq(args[0]);
                    }
                } catch (Throwable t) {
                    L.e("buddyListener." + m.getName(), t);
                }
                return defOf(m.getReturnType());
            });
            ref.call(buddy, "addKernelBuddyListener", proxy);
            if (session != targetSession) return;
            buddyListenerSession = targetSession;
            buddyListenerRegistered = true;
            L.i("Registered IKernelBuddyListener (friend requests)");
        } catch (Throwable t) {
            L.e("register buddy listener", t);
        }
    }

    /** Pull existing buddy/group requests so set_*_add_request works without a live push. */
    public void refreshPendingRequestsAsync() {
        Thread t = new Thread(() -> {
            try { Thread.sleep(1500); } catch (InterruptedException e) { return; }
            refreshBuddyReqs();
            refreshGroupNotifies();
        }, "pool-6-thread-3");
        t.setDaemon(true);
        t.start();
    }

    public boolean refreshBuddyReqs() {
        Object buddy = getBuddyService();
        if (buddy == null) return false;
        try {
            final CountDownLatch latch = new CountDownLatch(1);
            Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(OPERATE_CB)}, (p, m, args) -> {
                if ("onResult".equals(m.getName())) latch.countDown();
                return defOf(m.getReturnType());
            });
            ref.call(buddy, "getBuddyReq", cb);
            return latch.await(8, TimeUnit.SECONDS);
        } catch (Throwable t) {
            L.e("getBuddyReq", t);
            return false;
        }
    }

    public boolean refreshGroupNotifies() {
        Object gs = getGroupService();
        if (gs == null) return false;
        try {
            final CountDownLatch latch = new CountDownLatch(1);
            Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(OPERATE_CB)}, (p, m, args) -> {
                if ("onResult".equals(m.getName())) latch.countDown();
                return defOf(m.getReturnType());
            });
            ref.call(gs, "getSingleScreenNotifies", false, 0L, 50, cb);
            return latch.await(8, TimeUnit.SECONDS);
        } catch (Throwable t) {
            L.e("getSingleScreenNotifies", t);
            return false;
        }
    }

    private static Object defOf(Class<?> r) {
        if (!r.isPrimitive() || r == void.class) return null;
        if (r == boolean.class) return false;
        if (r == long.class) return 0L; if (r == int.class) return 0;
        if (r == double.class) return 0d; if (r == float.class) return 0f;
        if (r == short.class) return (short) 0; if (r == byte.class) return (byte) 0;
        if (r == char.class) return (char) 0;
        return null;
    }

    /** All members of a group: HashMap<uid, MemberInfo>. Blocks up to 15s. Null on failure. */
    public Map<String, Object> getAllMembers(long groupCode) {
        return getAllMembers(groupCode, false);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> getAllMembers(long groupCode, boolean force) {
        return getAllMembers(groupCode, force, 15_000L);
    }

    /**
     * 同 {@link #getAllMembers(long, boolean)}，但最多等 {@code waitMs} 毫秒。
     *
     * <p>单查一个人不该按「整份名单重拉」的耐心等：入群欢迎这类场景只想要一个昵称，
     * 等 15 秒等于把欢迎拖到没人愿意看的时候。超时返回 null，调用方照「问不到」处理。</p>
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> getAllMembers(long groupCode, boolean force, long waitMs) {
        Object gs = getGroupService();
        if (gs == null) return null;
        // 不要求重拉时只读内存里的那一份。复核对一批人逐人复核，每次都让服务器重拉整份
        // 名单既慢，又会被 QQ 当成刷接口——几次之后名单就再也读不出来。缓存由登录、
        // 成员变动事件与后台刷新维护，逐人复核读它已经够新。
        Map<String, Object> cached = groupMemberCache.get(groupCode);
        if (!force && cached != null) return cached;
        Object lock = groupMemberLocks.computeIfAbsent(groupCode, ignore -> new Object());
        synchronized (lock) {
            if (!force) {
                cached = groupMemberCache.get(groupCode);
                if (cached != null) return cached;
            }
            try {
                final Object[] holder = new Object[2]; // [0] infos；[1] 失败原因
                final CountDownLatch latch = new CountDownLatch(1);
                Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(MEMBER_LIST_CB)}, (p, m, args) -> {
                    if ("onResult".equals(m.getName())) {
                        if (args != null && args.length >= 3 && args[2] != null) {
                            try { holder[0] = ref.get(args[2], "infos"); } catch (Throwable ignore) {}
                        }
                        if (holder[0] == null) {
                            String code = args != null && args.length > 0 && args[0] != null ? String.valueOf(args[0]) : "?";
                            String msg = args != null && args.length > 1 && args[1] != null ? String.valueOf(args[1]) : "";
                            holder[1] = "code=" + code + (msg.isEmpty() ? "" : " " + msg);
                        }
                        latch.countDown();
                    }
                    return null;
                });
                ref.call(gs, "getAllMemberList", groupCode, force, cb);
                if (!latch.await(Math.max(1, waitMs), TimeUnit.MILLISECONDS)) {
                    holder[1] = "timed out after " + waitMs + "ms";
                }
                Map<String, Object> result = (Map<String, Object>) holder[0];
                if (result != null) {
                    // 一个 2000 人群的成员表不小；只保留最近用到的几十个群，别让长期运行的进程
                    // 因为见过几百个群而把成员对象一直攒着。
                    if (groupMemberCache.size() >= 48 && !groupMemberCache.containsKey(groupCode)) {
                        Long oldest = null;
                        for (Map.Entry<Long, Long> e : groupMemberFetchedAt.entrySet()) {
                            if (oldest == null || e.getValue() < groupMemberFetchedAt.get(oldest)) oldest = e.getKey();
                        }
                        if (oldest != null) {
                            groupMemberCache.remove(oldest);
                            groupMemberByUin.remove(oldest);
                            groupMemberFetchedAt.remove(oldest);
                            ownRoles.remove(oldest);
                            memberVersions.remove(oldest);
                        }
                    }
                    Map<String, Object> previous = groupMemberCache.put(groupCode, result);
                    groupMemberByUin.put(groupCode, indexByUin(result));
                    groupMemberFetchedAt.put(groupCode, System.currentTimeMillis());
                    bumpMemberVersion(groupCode);
                    if (previous != null) compareRoles(groupCode, previous, result.values());
                    return result;
                }
                L.w("getAllMembers " + groupCode + " failed: " + holder[1]);
                return null;
            } catch (Throwable t) {
                L.e("getAllMembers " + groupCode, t);
                return null;
            }
        }
    }

    /**
     * 成员表缓存里的这个人：只读内存，不等内核、不发请求；没有就是 null。
     *
     * <p>按 uid 找优先（内核就是这么索引的），没有 uid 或命中不了再按 uin 扫一遍。</p>
     */
    public Object cachedGroupMember(long groupCode, String uid, long uin) {
        Map<String, Object> members = groupMemberCache.get(groupCode);
        if (members == null) return null;
        if (uid != null && !uid.isEmpty()) {
            Object hit = members.get(uid);
            if (hit != null) return hit;
        }
        if (uin == 0) return null;
        Map<Long, Object> byUin = groupMemberByUin.get(groupCode);
        if (byUin != null) return byUin.get(uin);
        for (Object candidate : members.values()) {
            if (candidate != null && ref.getLong(candidate, "uin") == uin) return candidate;
        }
        return null;
    }

    /** 成员表按号码建索引；一次 O(n)，之后每条消息、每个 @ 都是 O(1)。 */
    private Map<Long, Object> indexByUin(Map<String, Object> members) {
        Map<Long, Object> index = new HashMap<>(Math.max(16, members.size() * 2));
        for (Object member : members.values()) {
            if (member == null) continue;
            long uin = ref.getLong(member, "uin");
            if (uin != 0) index.put(uin, member);
        }
        return index;
    }

    /** 成员表缓存里这个人的 uid：只读内存、不等内核；没有就是空串。 */
    public String cachedGroupMemberUid(long groupCode, long uin) {
        Object member = cachedGroupMember(groupCode, null, uin);
        return member == null ? "" : Ref.asStr(ref.getOrNull(member, "uid"));
    }

    /** Resolve a message sender's role from an already fetched QQ member map, without blocking. */
    public String cachedGroupMemberRole(long groupCode, String uid, long uin) {
        Object info = cachedGroupMember(groupCode, uid, uin);
        if (info == null) return "";
        Object role = ref.getOrNull(info, "role");
        String name = "";
        try {
            if (role instanceof Enum<?> named) name = named.name();
            else if (role != null) name = String.valueOf(ref.call(role, "name"));
        } catch (Throwable ignore) {}
        name = name.toUpperCase(Locale.ROOT);
        if (name.contains("OWNER")) return "owner";
        if (name.contains("ADMIN")) return "admin";
        if (name.contains("MEMBER")) return "member";
        return "";
    }

    /** Prime one group's member map off the kernel callback thread. */
    public void warmGroupMembersAsync(long groupCode) {
        if (groupCode == 0 || groupMemberCache.containsKey(groupCode)) return;
        refreshGroupMembersAsync(groupCode, false);
    }

    /** 成员表拉了超过 {@link #MEMBER_CACHE_FRESH_MS}（或从没拉过）。 */
    public boolean groupMembersStale(long groupCode) {
        Long at = groupMemberFetchedAt.get(groupCode);
        return at == null || System.currentTimeMillis() - at > MEMBER_CACHE_FRESH_MS;
    }

    /** 后台重拉一个群的成员表；同一个群同时只跑一次。force 时向服务器要最新的。 */
    public void refreshGroupMembersAsync(long groupCode, boolean force) {
        if (groupCode == 0 || !groupMemberWarmups.add(groupCode)) return;
        Thread t = new Thread(() -> {
            try { getAllMembers(groupCode, force); }
            finally { groupMemberWarmups.remove(groupCode); }
        }, "pool-4-thread-2");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 账号自己在这个群的身份：群资料里的 memberRole。群资料由内核推送维护，被设成管理员时
     * 会跟着变，比成员表里自己那一行（可能是几小时前拉的）可靠。读不出时为空串。
     */
    public String ownRole(long groupCode) {
        Object info = groupInfo(groupCode);
        if (info == null) return "";
        return Convert.mapRole(ref.getOrNull(info, "memberRole"));
    }

    private void noteOwnRole(long groupCode, Object info) {
        String role = Convert.mapRole(ref.getOrNull(info, "memberRole"));
        if (role.isEmpty()) return;
        String previous = ownRoles.put(groupCode, role);
        if (previous == null || previous.equals(role)) return;
        long self = 0;
        try { self = Long.parseLong(selfUin()); } catch (Exception ignore) {}
        L.i("own role in " + groupCode + ": " + previous + " -> " + role);
        Listener l = listener;
        if (l != null && self != 0) l.onMemberRoleChange(groupCode, self, role);
    }

    /** 内核推来的成员资料变更：并进成员表，身份变了的报出去。 */
    public long memberEpoch(long groupCode) {
        Long v = memberEpoch.get(groupCode);
        return v == null ? 0 : v;
    }

    private void bumpMemberEpoch(long groupCode) {
        if (groupCode != 0) memberEpoch.merge(groupCode, 1L, Long::sum);
    }

    private void memberInfoChanged(long groupCode, Map<?, ?> changed) {
        if (groupCode == 0 || changed.isEmpty()) return;
        bumpMemberEpoch(groupCode);
        bumpMemberVersion(groupCode);
        Map<String, Object> members = groupMemberCache.get(groupCode);
        if (members == null) return;
        Map<String, Object> merged = new HashMap<>(members);
        for (Map.Entry<?, ?> entry : changed.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) merged.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        groupMemberCache.put(groupCode, merged);
        groupMemberByUin.put(groupCode, indexByUin(merged));
        compareRoles(groupCode, members, changed.values());
    }

    private void compareRoles(long groupCode, Map<String, Object> before, Collection<?> after) {
        Listener l = listener;
        if (l == null) return;
        for (Object member : after) {
            if (member == null) continue;
            String uid = Ref.asStr(ref.getOrNull(member, "uid"));
            Object old = uid.isEmpty() ? null : before.get(uid);
            if (old == null) continue;
            String was = Convert.mapRole(ref.getOrNull(old, "role"));
            String now = Convert.mapRole(ref.getOrNull(member, "role"));
            if (was.isEmpty() || now.isEmpty() || was.equals(now)) continue;
            long uin = ref.getLong(member, "uin");
            if (uin != 0) l.onMemberRoleChange(groupCode, uin, now);
        }
    }

    /**
     * History conversion may wait briefly so its role metadata is correct on the first page.
     * It used to wait the full 15s member-list timeout; a first message.list after restart
     * then looked like a timeout. Cap the blocking wait at 2s and refresh in the background.
     */
    public void ensureGroupMembers(long groupCode) {
        if (groupCode == 0 || groupMemberCache.containsKey(groupCode)) return;
        if (getAllMembers(groupCode, false, 2_000L) == null) refreshGroupMembersAsync(groupCode, true);
    }

    /** Cached group simple-infos; triggers a refresh and waits briefly if the cache is empty. */
    public Collection<Object> getGroupList() {
        if (groupInfoCache.isEmpty()) {
            Object gs = getGroupService();
            if (gs != null) {
                try {
                    Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(OPERATE_CB)}, (p, m, a) -> null);
                    ref.call(gs, "getGroupList", false, cb);
                    for (int i = 0; i < 30 && groupInfoCache.isEmpty(); i++) Thread.sleep(100);
                } catch (Throwable t) { L.e("getGroupList", t); }
            }
        }
        return groupInfoCache.values();
    }

    // ---------- group management (wait on kernel IOperateCallback / IKickMemberOperateCallback) ----------
    public static final class OpResult {
        public int code = -1;
        public String msg = "";
        public boolean timedOut;
        public boolean ok() { return !timedOut && code == 0; }
        public String describe() {
            if (timedOut) return msg == null || msg.isEmpty() ? "timeout" : msg;
            if (msg == null || msg.isEmpty()) return "code=" + code;
            return "code=" + code + " " + msg;
        }
    }

    private interface GroupCall {
        void run(Object gs, Object cb) throws Exception;
    }

    private OpResult awaitGroup(String cbClass, String label, GroupCall call) {
        OpResult r = new OpResult();
        Object gs = getGroupService();
        if (gs == null) {
            r.msg = "group service not ready";
            return r;
        }
        try {
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicInteger code = new AtomicInteger(-1);
            final String[] wording = new String[]{""};
            Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(cbClass)}, (p, m, args) -> {
                if ("onResult".equals(m.getName()) && args != null && args.length >= 1) {
                    int c = Ref.asInt(args[0]);
                    if (args.length >= 2) wording[0] = Ref.asStr(args[1]);
                    if (args.length >= 3 && args[2] instanceof List) {
                        for (Object kr : (List<?>) args[2]) {
                            try {
                                int krCode = Ref.asInt(ref.get(kr, "result"));
                                if (krCode != 0) {
                                    c = krCode;
                                    if (wording[0] == null || wording[0].isEmpty())
                                        wording[0] = "kick result " + krCode;
                                }
                            } catch (Throwable ignore) {}
                        }
                    }
                    code.set(c);
                    latch.countDown();
                }
                return defOf(m.getReturnType());
            });
            call.run(gs, cb);
            if (!latch.await(15, TimeUnit.SECONDS)) {
                r.timedOut = true;
                r.msg = label + " timeout";
                return r;
            }
            r.code = code.get();
            r.msg = wording[0] == null ? "" : wording[0];
        } catch (Throwable t) {
            L.e(label, t);
            r.msg = String.valueOf(t);
        }
        return r;
    }

    public OpResult kickMember(long groupCode, String uid, boolean rejectAddReq) {
        return awaitGroup(KICK_CB, "kickMember", (gs, cb) -> {
            ArrayList<String> uids = new ArrayList<>();
            uids.add(uid);
            ref.call(gs, "kickMember", groupCode, uids, rejectAddReq, "", cb);
        });
    }
    public OpResult inviteToGroup(long groupCode, String uid) {
        return awaitGroup(OPERATE_CB, "inviteToGroup", (gs, cb) -> {
            ArrayList<String> uids = new ArrayList<>();
            uids.add(uid);
            ref.call(gs, "inviteToGroup", groupCode, uids, cb);
        });
    }
    public OpResult banMember(long groupCode, String uid, int seconds) {
        return awaitGroup(OPERATE_CB, "setMemberShutUp", (gs, cb) -> {
            Object info = ref.neu(SHUTUP_INFO);
            ref.set(info, "uid", uid);
            ref.set(info, "timeStamp", seconds);
            ArrayList<Object> list = new ArrayList<>();
            list.add(info);
            ref.call(gs, "setMemberShutUp", groupCode, list, cb);
        });
    }
    public OpResult wholeBan(long groupCode, boolean enable) {
        return awaitGroup(OPERATE_CB, "setGroupShutUp",
                (gs, cb) -> ref.call(gs, "setGroupShutUp", groupCode, enable, cb));
    }
    public OpResult setCard(long groupCode, String uid, String card) {
        return awaitGroup(OPERATE_CB, "modifyMemberCardName",
                (gs, cb) -> ref.call(gs, "modifyMemberCardName", groupCode, uid, card == null ? "" : card, cb));
    }
    public OpResult setAdmin(long groupCode, String uid, boolean enable) {
        return awaitGroup(OPERATE_CB, "modifyMemberRole", (gs, cb) -> {
            Object role = ref.getStatic(MEMBER_ROLE, enable ? "ADMIN" : "MEMBER");
            ref.call(gs, "modifyMemberRole", groupCode, uid, role, cb);
        });
    }
    /**
     * 改群名（照 NapCat 的做法）。
     *
     * <p>**只有一条内核写入路径**：`modifyGroupName(group, name, isNormalMember)`。NapCat
     * （`packages/napcat-core/apis/group.ts`）先按 `isNormalMember=false` 调一次，结果码是
     * **1287**（身份参数不对）时把它翻成 `true` 再来一次；我们不自己猜身份，照它的顺序试。
     *
     * <p>以前这里在 `modifyGroupName` 之后还补过一条 `modifyGroupDetailInfoV2` 兜底写（原意是绕开
     * QQ「只更新会话缓存、群资料页读不到名字」的老毛病）。审计实测那会让**一次改名产生两次群资料
     * 修改**，正是 QQ 改名频率限制（`code=1010`）与平台侧处置的触发形状，已删除且不再回来。
     *
     * <p>空名字一律拒绝：那是「把群名清掉」，不可逆。
     */
    public OpResult setGroupName(long groupCode, String name) {
        OpResult refused = new OpResult();
        final String wanted = name == null ? "" : name.trim();
        if (wanted.isEmpty()) {
            refused.msg = "refusing to set an empty group name";
            audit("groupName refused empty group=" + groupCode);
            return refused;
        }
        OpResult r = modifyGroupName(groupCode, wanted, false);
        audit("groupName modifyGroupName group=" + groupCode + " name=" + wanted
                + " normal=false -> " + r.describe());
        if (r.ok() || r.code != 1287) return r;
        OpResult retry = modifyGroupName(groupCode, wanted, true);
        audit("groupName modifyGroupName group=" + groupCode + " name=" + wanted
                + " normal=true -> " + retry.describe());
        return retry;
    }

    /** 内核 `IKernelGroupService.modifyGroupName(groupCode, name, isNormalMember)`。 */
    private OpResult modifyGroupName(long groupCode, String name, boolean isNormalMember) {
        return awaitGroup(OPERATE_CB, "modifyGroupName",
                (gs, cb) -> ref.call(gs, "modifyGroupName", groupCode, name, isNormalMember, cb));
    }

    private static final File AUDIT_FILE = Paths.of("writes.log");

    /**
     * 会改群资料的写操作记一行。
     *
     * <p>群名被清空这类事事后只能靠这一行定性：谁写的、写的什么值、内核怎么回的。logcat 主缓冲
     * 只有 256KiB，QQ 几秒就刷掉了（native 侧早就因为同样的理由落盘）。
     */
    private static void audit(String line) {
        try {
            File f = AUDIT_FILE;
            Paths.ensure();
            if (f.exists() && f.length() > 256 * 1024) f.delete();
            FileWriter w = new FileWriter(f, true);
            w.write(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
                    .format(new Date()) + " " + line + "\n");
            w.close();
        } catch (Throwable ignore) { }
    }

    /** NT IKernelGroupService.setHeader(groupCode, localPath). Owner/admin only. */
    public OpResult setGroupHeader(long groupCode, String path) {
        OpResult r = awaitGroup(OPERATE_CB, "setHeader",
                (gs, cb) -> ref.call(gs, "setHeader", groupCode, path == null ? "" : path, cb));
        audit("groupHeader group=" + groupCode + " path=" + path + " -> " + r.describe());
        return r;
    }

    /**
     * groupFlagExt3 bit 0x2000000 = 群标识 / 群荣誉 AIO.
     * The bit SET means the honor badge switch is OFF. This is NOT 成员群头衔.
     */
    public static final int HONOR_AIO_FLAG = 33554432;

    /** Result of getMemberExtInfo: group-level title display flags. */
    public static final class MemberExtFlags {
        public int code = -1;
        public String msg = "";
        public int userShowFlag;
        public int userShowFlagNew;
        public int sysShowFlag;
        public final List<int[]> levelIds = new ArrayList<>();
        public final List<String> levelNames = new ArrayList<>();
        public final List<int[]> levelIdsNew = new ArrayList<>();
        public final List<String> levelNamesNew = new ArrayList<>();
        public boolean ok() { return code == 0; }
        /** AIO 专属/成员群头衔: cGroupRankUserFlag == 1. */
        public boolean titleOpen() { return userShowFlag == 1; }
    }

    private void copyLevelNames(Object result, String field,
                                List<int[]> ids, List<String> names) {
        try {
            Object list = ref.get(result, field);
            if (!(list instanceof Collection<?> items)) return;
            for (Object item : items) {
                ids.add(new int[]{Ref.asInt(ref.get(item, "level"))});
                names.add(Ref.asStr(ref.get(item, "strName")));
            }
        } catch (Throwable ignore) {}
    }

    public OpResult setHonorAioSwitch(long groupCode, boolean open) {
        return awaitGroup(OPERATE_CB, "modifyGroupDetailInfo", (gs, cb) -> {
            Object info = ref.neu("com.tencent.qqnt.kernel.nativeinterface.GroupModifyInfo");
            ref.put(info, "groupFlagExt3", open ? 0 : HONOR_AIO_FLAG);
            ref.put(info, "groupFlagExt3Mask", HONOR_AIO_FLAG);
            ref.call(gs, "modifyGroupDetailInfo", groupCode, info, cb);
        });
    }


    public boolean callHonorAioService(long groupCode, boolean open) {
        try {
            Object runtime = appRuntime();
            if (runtime == null) return false;
            Class<?> svc = ref.cls("com.tencent.mobileqq.troop.honor.api.ITroopHonorService");
            Object honor = ref.call(runtime, "getRuntimeService", svc, "");
            if (honor == null) return false;
            ref.call(honor, "updateTroopHonorAIOSwitch", String.valueOf(groupCode), open);
            return true;
        } catch (Throwable t) {
            L.e("callHonorAioService", t);
            return false;
        }
    }

    public int groupFlagExt3(long groupCode) {
        Object gi = groupInfo(groupCode);
        return gi == null ? 0 : Ref.asInt(ref.get(gi, "groupFlagExt3"));
    }


    /**
     * Force-read group title-display flags via IKernelGroupService.getMemberExtInfo.
     * userShowFlag=1 means 成员群头衔 / 专属头衔 is on (cGroupRankUserFlag).
     * userShowFlagNew=0 means 等级头衔 is on (inverted).
     */
    public MemberExtFlags getMemberExtInfo(long groupCode) {
        MemberExtFlags out = new MemberExtFlags();
        Object gs = getGroupService();
        if (gs == null) {
            out.msg = "group service not ready";
            return out;
        }
        try {
            Object req = ref.neu("com.tencent.qqnt.kernel.nativeinterface.GroupMemberExtReq");
            Object titleType = ref.getStatic(
                    "com.tencent.qqnt.kernel.nativeinterface.MemberExtSourceType", "TITLETYPE");
            ref.put(req, "sourceType", ref.call(titleType, "ordinal"));
            ref.put(req, "groupCode", groupCode);
            ref.set(req, "beginUin", "0");
            ref.set(req, "dataTime", "0");
            ArrayList<Long> uins = new ArrayList<>();
            try { uins.add(Long.parseLong(selfUin())); } catch (Exception ignore) { uins.add(0L); }
            ref.set(req, "uinList", uins);
            Object filter = ref.neu("com.tencent.qqnt.kernel.nativeinterface.MemberExtInfoFilter");
            ref.put(filter, "userShowFlag", 1);
            ref.put(filter, "userShowFlagNew", 1);
            ref.put(filter, "sysShowFlag", 1);
            ref.put(filter, "levelName", 1);
            ref.put(filter, "levelNameNew", 1);
            ref.put(filter, "dataTime", 1);
            ref.put(filter, "specialTitle", 1);
            ref.set(req, "memberExtFilter", filter);
            final CountDownLatch latch = new CountDownLatch(1);
            final Object[] holder = new Object[1];
            final int[] code = new int[]{-1};
            final String[] msg = new String[]{""};
            Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(MEMBER_EXT_CB)}, (p, m, args) -> {
                if ("onResult".equals(m.getName()) && args != null && args.length >= 2) {
                    code[0] = Ref.asInt(args[0]);
                    msg[0] = Ref.asStr(args[1]);
                    if (args.length >= 3) holder[0] = args[2];
                    latch.countDown();
                }
                return null;
            });
            ref.call(gs, "getMemberExtInfo", req, cb);
            if (!latch.await(15, TimeUnit.SECONDS)) {
                out.msg = "getMemberExtInfo timeout";
                return out;
            }
            out.code = code[0];
            out.msg = msg[0] == null ? "" : msg[0];
            if (holder[0] != null) {
                out.userShowFlag = Ref.asInt(ref.get(holder[0], "userShowFlag"));
                out.userShowFlagNew = Ref.asInt(ref.get(holder[0], "userShowFlagNew"));
                out.sysShowFlag = Ref.asInt(ref.get(holder[0], "sysShowFlag"));
                copyLevelNames(holder[0], "msgLevelName", out.levelIds, out.levelNames);
                copyLevelNames(holder[0], "msgLevelNameNew", out.levelIdsNew, out.levelNamesNew);
            }
        } catch (Throwable t) {
            L.e("getMemberExtInfo " + groupCode, t);
            out.msg = String.valueOf(t);
        }
        return out;
    }


    public OpResult setIdentityTitleInfo(long groupCode, boolean show) {
        return awaitGroup(OPERATE_CB, "setIdentityTitleInfo", (gs, cb) -> {
            Object req = ref.neu("com.tencent.qqnt.kernel.nativeinterface.SetIdentityTitleInfoReq");
            ref.put(req, "groupId", groupCode);
            ref.put(req, "titleId", show ? 1 : 0);
            ref.call(gs, "setIdentityTitleInfo", req, cb);
        });
    }

    public OpResult setGroupIdentityLevelInfo(long groupCode, boolean show) {
        OpResult r = new OpResult();
        Object gs = getGroupService();
        if (gs == null) {
            r.msg = "group service not ready";
            return r;
        }
        try {
            final CountDownLatch latch = new CountDownLatch(1);
            final int[] code = new int[]{-1};
            final String[] wording = new String[]{""};
            Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls("com.tencent.qqnt.kernel.nativeinterface.ISetGroupIdentityLevelInfoCallback")},
                    (p, m, args) -> {
                if (args != null && args.length >= 1) {
                    code[0] = Ref.asInt(args[0]);
                    if (args.length >= 2) wording[0] = Ref.asStr(args[1]);
                    if (args.length >= 3 && args[2] != null) {
                        wording[0] = wording[0] + " rsp=" + args[2];
                        try {
                            for (Field f : args[2].getClass().getDeclaredFields()) {
                                f.setAccessible(true);
                                wording[0] = wording[0] + " " + f.getName() + "=" + f.get(args[2]);
                            }
                        } catch (Throwable ignore) {}
                    }
                    latch.countDown();
                }
                return defOf(m.getReturnType());
            });
            Object req = ref.neu("com.tencent.qqnt.kernel.nativeinterface.GIMSetGroupLevelInfoReq");
            ref.put(req, "groupCode", groupCode);
            ref.put(req, "levelFlag", show ? 1 : 0);
            ref.put(req, "levelNewFlag", show ? 0 : 1);
            ref.put(req, "useNewLevel", 1);
            ref.call(gs, "setGroupIdentityLevelInfo", req, cb);
            if (!latch.await(15, TimeUnit.SECONDS)) {
                r.timedOut = true;
                r.msg = "setGroupIdentityLevelInfo timeout";
                return r;
            }
            r.code = code[0];
            r.msg = wording[0] == null ? "" : wording[0];
        } catch (Throwable t) {
            L.e("setGroupIdentityLevelInfo", t);
            r.msg = String.valueOf(t);
        }
        return r;
    }

    public MemberExtFlags getGroupMemberLevelInfo(long groupCode) {
        MemberExtFlags out = new MemberExtFlags();
        Object gs = getGroupService();
        if (gs == null) {
            out.msg = "group service not ready";
            return out;
        }
        try {
            final CountDownLatch latch = new CountDownLatch(1);
            final int[] code = new int[]{-1};
            final String[] msg = new String[]{""};
            Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(OPERATE_CB)}, (p, m, args) -> {
                if (args != null && args.length >= 1) {
                    Object a0 = args[0];
                    if (a0 instanceof Boolean flag) code[0] = flag ? 0 : 1;
                    else code[0] = Ref.asInt(a0);
                    if (args.length >= 2) msg[0] = Ref.asStr(args[1]);
                    latch.countDown();
                }
                return null;
            });
            ref.call(gs, "getGroupMemberLevelInfo", groupCode, cb);
            if (!latch.await(15, TimeUnit.SECONDS)) {
                out.msg = "getGroupMemberLevelInfo timeout";
                return out;
            }
            out.code = code[0];
            out.msg = msg[0];
        } catch (Throwable t) {
            L.e("getGroupMemberLevelInfo", t);
            out.msg = String.valueOf(t);
        }
        return out;
    }

    /** TroopInfo.extDBInfo title flags as AIO/群管理 actually read them. */
    public int[] troopExtRankFlags(long groupCode) {
        int[] out = new int[]{-1, -1};
        try {
            Object runtime = appRuntime();
            if (runtime == null) return out;
            Class<?> svc = ref.cls("com.tencent.mobileqq.troop.api.ITroopInfoService");
            Object infoSvc = ref.call(runtime, "getRuntimeService", svc, "");
            if (infoSvc == null) return out;
            Object troop = ref.call(infoSvc, "findTroopInfo", String.valueOf(groupCode));
            if (troop == null) return out;
            Object ext = ref.get(troop, "extDBInfo");
            if (ext == null) return out;
            out[0] = Ref.asInt(ref.get(ext, "cGroupRankUserFlag"));
            out[1] = Ref.asInt(ref.get(ext, "cNewGroupRankUserFlag"));
        } catch (Throwable t) {
            L.e("troopExtRankFlags", t);
        }
        return out;
    }

    /** Local DB write so AIO reads cGroupRankUserFlag without waiting for a push. */
    public boolean updateLocalRankSwitch(long groupCode, boolean show) {
        try {
            Class<?> apiCls = ref.cls("com.tencent.qqnt.troop.ITroopExtInfoDBApi");
            Object api = ref.callS("com.tencent.mobileqq.qroute.QRoute", "api", apiCls);
            if (api == null) return false;
            Byte rank = show ? (byte) 1 : (byte) 0;
            ref.call(api, "updateTroopLevelSwitch", String.valueOf(groupCode), rank, null);
            return true;
        } catch (Throwable t) {
            L.e("updateLocalRankSwitch", t);
            return false;
        }
    }

    /**
     * 群列表增量更新里的 `GroupSimpleInfo` 可能只带变化了的字段——没变化的名字就是空的。
     * 直接 put 会把已经知道的名字覆盖成空：实测测试群在活跃一段时间后会从 `guild.get` /
     * `guild.list` 里把名字丢掉，直到下一次全量刷新才回来（2026-09-19 排查了两轮，最后靠
     * `satori-writes.log` 里**没有**任何写入记录才定位到是这里，不是有谁把名字改空了）。
     *
     * <p>所以更新按「合并」处理：新值非空就用新值，旧的非空值留住。
     */
    private Object mergeGroupInfo(Object existing, Object incoming) {
        if (existing == null || incoming == null) return incoming;
        try {
            for (String field : new String[]{"groupName", "remarkName"}) {
                String fresh = Ref.asStr(ref.get(incoming, field));
                if (fresh != null && !fresh.isEmpty()) continue;
                String old = Ref.asStr(ref.get(existing, field));
                if (old == null || old.isEmpty()) continue;
                ref.put(incoming, field, old);
            }
        } catch (Throwable t) {
            L.e("mergeGroupInfo", t);
        }
        return incoming;
    }

    public void refreshGroupList() {
        Object gs = getGroupService();
        if (gs == null) return;
        try {
            Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(OPERATE_CB)}, (p, m, a) -> null);
            ref.call(gs, "getGroupList", true, cb);
            for (int i = 0; i < 20; i++) Thread.sleep(100);
        } catch (Throwable t) {
            L.e("refreshGroupList", t);
        }
    }

    public OpResult setGroupEssence(long groupCode, long msgSeq, long msgRandom, boolean add) {
        String method = add ? "addGroupEssence" : "removeGroupEssence";
        return awaitGroup("com.tencent.qqnt.kernel.nativeinterface.IDigestCallback", method, (gs, cb) -> {
            Object req = ref.neu("com.tencent.qqnt.kernel.nativeinterface.DigestReq");
            ref.put(req, "groupCode", groupCode);
            ref.put(req, "msgSeq", (int) msgSeq);
            ref.put(req, "msgRandom", (int) msgRandom);
            ref.call(gs, method, req, cb);
        });
    }

    /** Cached GroupSimpleInfo for one group, or null. */
    public Object groupInfo(long groupCode) {
        if (groupInfoCache.isEmpty()) getGroupList();
        return groupInfoCache.get(groupCode);
    }

    /**
     * 见过的群名（群号 → 名字）。只记非空的，用来判断「名字变空了」是不是真空了。
     *
     * <p>落盘一份：名字守卫要能对付「重启之后名字是空的」这种情形，而进程内的记忆一重启就没了
     * （2026-09-19 用户两次都是在重启后发现名字变空）。文件很小（一百来个群），改动时整体重写。
     */
    private final ConcurrentHashMap<Long, String> knownGroupNames =
            new ConcurrentHashMap<>();
    private volatile boolean groupNamesLoaded;
    private volatile long groupNamesSavedAt;

    private static final File GROUP_NAMES_FILE = Paths.of("group-names.tsv");

    public void rememberGroupName(long groupCode, String name) {
        if (groupCode == 0 || name == null || name.isEmpty()) return;
        ensureGroupNamesLoaded();
        String prev = knownGroupNames.put(groupCode, name);
        String oldCached = groupNameCache.put(groupCode, name);
        if (prev != null && !prev.equals(name)) L.i("group name " + groupCode + ": " + prev + " -> " + name);
        if ((prev == null || !prev.equals(name)) && (oldCached == null || !oldCached.equals(name))) {
            groupVersion.incrementAndGet();
            saveGroupNames();
        } else if (prev == null || !prev.equals(name)) {
            saveGroupNames();
        }
    }

    private synchronized void ensureGroupNamesLoaded() {
        if (groupNamesLoaded) return;
        groupNamesLoaded = true;
        try {
            File f = GROUP_NAMES_FILE;
            if (!f.exists()) return;
            BufferedReader r = new BufferedReader(new FileReader(f));
            try {
                String line;
                while ((line = r.readLine()) != null) {
                    int tab = line.indexOf('\t');
                    if (tab <= 0) continue;
                    long gid = parseLongSafe(line.substring(0, tab));
                    String nm = line.substring(tab + 1);
                    if (gid != 0 && !nm.isEmpty()) knownGroupNames.put(gid, nm);
                }
            } finally {
                r.close();
            }
        } catch (Throwable t) {
            L.e("loadGroupNames", t);
        }
    }

    /** 整体重写；同一分钟内最多写一次，别让列表刷新把磁盘写热。 */
    private synchronized void saveGroupNames() {
        long now = System.currentTimeMillis();
        if (now - groupNamesSavedAt < 60_000L) return;
        groupNamesSavedAt = now;
        try {
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<Long, String> e : knownGroupNames.entrySet()) {
                sb.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
            }
            Paths.ensure();
            FileWriter w = new FileWriter(GROUP_NAMES_FILE, false);
            try {
                w.write(sb.toString());
            } finally {
                w.close();
            }
        } catch (Throwable t) {
            L.e("saveGroupNames", t);
        }
    }

    private static long parseLongSafe(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 我们见过的这个群的名字；没见过（或一直是空）返回 null。 */
    public String knownGroupName(long groupCode) {
        ensureGroupNamesLoaded();
        return knownGroupNames.get(groupCode);
    }

    /** 见过名字的群号。名字守卫只处理这些群——本来就没名字的群不该被改名。 */
    public Set<Long> knownGroupCodes() {
        ensureGroupNamesLoaded();
        return knownGroupNames.keySet();
    }

    /**
     * 群名：读内核 simple-info 的 `groupName`，空了退到 `remarkName`（本地备注名）。
     *
     * <p>2026-09-19 这里一度套了一层「名字为空就去要群详情」的兜底，追的是当时看到的空名字；
     * 事后查明那个空名字是测试自己改坏的（见 `tests/ws-write-sweep.js` 的改名用例），不是内核
     * 缺数据，兜底本身也就没有存在的理由——三个内核接口、一百多行，全是给一个不存在的问题写的。
     */
    private String groupNameFromInfo(Object gi) {
        if (gi == null) return "";
        try {
            String name = Ref.asStr(ref.get(gi, "groupName"));
            if (name != null && !name.isEmpty()) return name;
            String remark = Ref.asStr(ref.get(gi, "remarkName"));
            return remark == null ? "" : remark;
        } catch (Throwable t) {
            return "";
        }
    }

    public String groupName(long groupCode) {
        String cached = groupNameCache.get(groupCode);
        if (cached != null) return cached;
        Object gi = groupInfoCache.get(groupCode);
        if (gi == null) return "";
        String name = groupNameFromInfo(gi);
        if (!name.isEmpty()) groupNameCache.put(groupCode, name);
        return name;
    }

    /** Resolve a uin to its QQNT uid via the profile service (synchronous). Empty on failure. */
    @SuppressWarnings("unchecked")
    public String resolveUid(long uin) {
        if (uin == 0) return "";
        String cached = uidCache.get(uin);
        if (cached != null) return cached;
        try {
            Object profile = getProfileService();
            if (profile == null) return "";
            ArrayList<Long> uins = new ArrayList<>();
            uins.add(uin);
            Object res = ref.call(profile, "getUidByUin", "", uins);
            if (res instanceof Map) {
                Object uid = ((Map<Object, Object>) res).get(uin);
                if (uid == null) uid = ((Map<Object, Object>) res).get(Long.valueOf(uin));
                String value = uid == null ? "" : String.valueOf(uid);
                if (!value.isEmpty()) {
                    if (uidCache.size() > 8192) uidCache.clear();
                    uidCache.put(uin, value);
                }
                return value;
            }
        } catch (Throwable t) {
            L.e("resolveUid " + uin, t);
        }
        return "";
    }

    /** Resolve a QQNT uid to uin via the profile service (synchronous). 0 on failure. */
    @SuppressWarnings("unchecked")
    public long resolveUin(String uid) {
        if (uid == null || uid.isEmpty()) return 0;
        Long cached = uinCache.get(uid);
        if (cached != null) return cached;
        try {
            Object profile = getProfileService();
            if (profile == null) return 0;
            ArrayList<String> uids = new ArrayList<>();
            uids.add(uid);
            Object res = ref.call(profile, "getUinByUid", "", uids);
            if (res instanceof Map) {
                Object uin = ((Map<Object, Object>) res).get(uid);
                long value = uin == null ? 0 : Ref.asLong(uin);
                if (value != 0) {
                    if (uinCache.size() > 8192) uinCache.clear();
                    uinCache.put(uid, value);
                }
                return value;
            }
        } catch (Throwable t) {
            L.e("resolveUin", t);
        }
        return 0;
    }

    /** Approve or refuse a friend request. flag/reqTime is BuddyReq.reqTime. */
    public OpResult approvalFriendRequest(String friendUid, boolean accept, String refuseMsg, long reqTime) {
        OpResult r = new OpResult();
        Object buddy = getBuddyService();
        if (buddy == null) {
            r.msg = "buddy service not ready";
            return r;
        }
        try {
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicInteger code = new AtomicInteger(-1);
            final String[] wording = new String[]{""};
            Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(OPERATE_CB)}, (p, m, args) -> {
                if ("onResult".equals(m.getName()) && args != null && args.length >= 1) {
                    code.set(Ref.asInt(args[0]));
                    if (args.length >= 2) wording[0] = Ref.asStr(args[1]);
                    latch.countDown();
                }
                return defOf(m.getReturnType());
            });
            Object req = ref.neu("com.tencent.qqnt.kernel.nativeinterface.ApprovalBuddyRequest",
                    friendUid == null ? "" : friendUid, accept,
                    refuseMsg == null ? "" : refuseMsg, reqTime);
            ref.call(buddy, "approvalFriendRequest", req, cb);
            invalidateFriendCache();
            if (!latch.await(15, TimeUnit.SECONDS)) {
                r.timedOut = true;
                r.msg = "approvalFriendRequest timeout";
                return r;
            }
            r.code = code.get();
            r.msg = wording[0] == null ? "" : wording[0];
        } catch (Throwable t) {
            L.e("approvalFriendRequest", t);
            r.msg = String.valueOf(t);
        }
        return r;
    }

    /** Delete one buddy without additionally blocking the account. */
    public OpResult deleteFriend(long uin) {
        OpResult r = new OpResult();
        Object buddy = getBuddyService();
        if (buddy == null) { r.msg = "buddy service not ready"; return r; }
        String uid = resolveUid(uin);
        if (uid == null || uid.isEmpty()) { r.msg = "cannot resolve friend uid"; return r; }
        try {
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicInteger code = new AtomicInteger(-1);
            final String[] wording = new String[]{""};
            Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(OPERATE_CB)}, (p, m, args) -> {
                if ("onResult".equals(m.getName()) && args != null && args.length >= 1) {
                    code.set(Ref.asInt(args[0]));
                    if (args.length >= 2) wording[0] = Ref.asStr(args[1]);
                    latch.countDown();
                }
                return defOf(m.getReturnType());
            });
            Object info = ref.neu("com.tencent.qqnt.kernel.nativeinterface.DelBuddyInfo",
                    uid, false, false);
            ref.call(buddy, "delBuddy", info, cb);
            invalidateFriendCache();
            if (!latch.await(15, TimeUnit.SECONDS)) {
                r.timedOut = true;
                r.msg = "delBuddy timeout";
                return r;
            }
            r.code = code.get();
            r.msg = wording[0] == null ? "" : wording[0];
        } catch (Throwable t) {
            L.e("delBuddy", t);
            r.msg = String.valueOf(t);
        }
        return r;
    }

    /**
     * Approve or refuse a group join/invite notify.
     * typeEnum is the original GroupNotifyMsgType instance from the kernel notify.
     */
    public OpResult operateGroupNotify(long seq, long groupCode, Object typeEnum, boolean agree, String reason) {
        return awaitGroup(OPERATE_CB, "operateSysNotify", (gs, cb) -> {
            Object target = ref.neu("com.tencent.qqnt.kernel.nativeinterface.GroupNotifyTargetMsg");
            ref.set(target, "seq", seq);
            if (typeEnum != null) ref.set(target, "type", typeEnum);
            ref.set(target, "groupCode", groupCode);
            ref.set(target, "postscript", reason == null || reason.isEmpty() ? " " : reason);
            Object op = ref.neu("com.tencent.qqnt.kernel.nativeinterface.GroupNotifyOperateMsg");
            String opName = agree ? "KAGREE" : "KREFUSE";
            ref.set(op, "operateType",
                    ref.getStatic("com.tencent.qqnt.kernel.nativeinterface.GroupNotifyOperateType", opName));
            ref.set(op, "targetMsg", target);
            ref.call(gs, "operateSysNotify", false, op, cb);
        });
    }

    /** Ordered map uid -> CoreInfo for the current account's complete buddy list. */
    public void invalidateFriendCache() { friendCoreCache = null; friendCoreAtMs = 0; }

    @SuppressWarnings("unchecked")
    public Map<String, Object> getFriendCoreInfos() {
        Map<String, Object> cached = friendCoreCache;
        if (cached != null && System.currentTimeMillis() - friendCoreAtMs < FRIEND_CACHE_MS) {
            return cached;
        }
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        Object buddy = getBuddyService();
        Object profile = getProfileService();
        if (buddy == null || profile == null) return out;
        try {
            Object reqType = ref.getStatic(BUDDY_REQ_TYPE, "KNOMAL"); // spelling is QQ 9.3.50's enum
            List<?> categories = (List<?>) ref.call(buddy, "getBuddyListFromCache", "", reqType);
            if (categories == null || categories.isEmpty()) {
                CountDownLatch latch = new CountDownLatch(1);
                Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(OPERATE_CB)}, (p, m, a) -> {
                    if ("onResult".equals(m.getName())) latch.countDown();
                    return null;
                });
                ref.call(buddy, "getBuddyList", true, cb);
                latch.await(10, TimeUnit.SECONDS);
                categories = (List<?>) ref.call(buddy, "getBuddyListFromCache", "", reqType);
            }
            LinkedHashSet<String> uidSet = new LinkedHashSet<>();
            if (categories != null) {
                for (Object category : categories) {
                    Object raw = ref.get(category, "buddyUids");
                    if (!(raw instanceof List<?> items)) continue;
                    for (Object uid : items) {
                        String value = Ref.asStr(uid);
                        if (!value.isEmpty()) uidSet.add(value);
                    }
                }
            }
            ArrayList<String> all = new ArrayList<>(uidSet);
            for (int from = 0; from < all.size(); from += 200) {
                ArrayList<String> chunk = new ArrayList<>(all.subList(from, Math.min(from + 200, all.size())));
                Object rawMap = ref.call(profile, "getCoreInfo", "", chunk);
                if (!(rawMap instanceof Map<?, ?> entries)) continue;
                for (String uid : chunk) {
                    Object info = entries.get(uid);
                    if (info != null) out.put(uid, info);
                }
            }
        } catch (Throwable t) {
            L.e("getFriendCoreInfos", t);
        }
        friendCoreCache = out;
        friendCoreAtMs = System.currentTimeMillis();
        return out;
    }

    /** CoreInfo for any resolvable uin (friend or stranger), or null when QQ has no cached profile. */
    @SuppressWarnings("unchecked")
    public Object getCoreInfo(long uin) {
        if (uin == 0) return null;
        CachedCore hit = coreInfoCache.get(uin);
        if (hit != null && hit.usable()) return hit.value;
        try {
            String uid = resolveUid(uin);
            Object profile = getProfileService();
            if (uid.isEmpty() || profile == null) return null;
            ArrayList<String> uids = new ArrayList<>();
            uids.add(uid);
            Object raw = ref.call(profile, "getCoreInfo", "", uids);
            if (!(raw instanceof Map)) return null;
            Object value = ((Map<Object, Object>) raw).get(uid);
            if (coreInfoCache.size() > 4096) coreInfoCache.clear();
            coreInfoCache.put(uin, new CachedCore(value));
            return value;
        } catch (Throwable t) {
            L.e("getCoreInfo " + uin, t);
            return null;
        }
    }

}

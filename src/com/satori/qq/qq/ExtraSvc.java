package com.satori.qq.qq;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import com.satori.qq.L;
import com.satori.qq.core.ApiError;
import com.satori.qq.core.Json;
import com.satori.qq.packet.Jce;
import com.satori.qq.packet.PacketSvc;
import com.satori.qq.packet.Pb;
import com.satori.qq.satori.Codec;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Thin wrappers over the QQNT kernel services that the Satori core does not need but the
 * module exposes as QQ-only extensions: profile self-service, group settings, buddy remarks
 * and session flags, and the recent-contact snapshot.
 *
 * <p>Every kernel call here is asynchronous and reports back through a three-argument
 * {@code onResult(int code, String msg, Object payload)}. {@link #call} performs that wait
 * and keeps the payload, so callers can either surface it verbatim or pick fields out of it.
 * The services themselves are obtained from the already-captured session in {@link QQClient};
 * this class never hooks anything.</p>
 */
public final class ExtraSvc {
    private static final String NS = "com.tencent.qqnt.kernel.nativeinterface.";
    private static final String OPERATE_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IOperateCallback";
    private static final String GROUP_INFO_SOURCE =
            "com.tencent.qqnt.kernel.nativeinterface.GroupInfoSource";
    private static final String GROUP_ESSENCE_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IFetchGroupEssenceListCallback";
    private static final String IDENTITY_LIST_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IGetIdentityListCallback";
    private static final String DETAIL_BY_UIN_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IDetailInfoByUinCallback";
    /** QQ 网页业务取 p_skey 的运行时服务（见 {@link #runtimePskey}）。 */
    private static final String PSKEY_MANAGER = "com.tencent.mobileqq.pskey.api.IPskeyManager";

    // --- 0.8.9.39: kernel types used by the extended group/message/media/profile actions ---
    private static final String JOIN_LINK_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IGetJoinGroupLinkCallback";
    private static final String MEMBER_CARD_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IGetGroupMemberCardInfoCallback";
    private static final String MSG_OPERATE_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IMsgOperateCallback";
    private static final String DRAFT_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IGetDraftOperateCallback";
    private static final String TEMP_CHAT_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IGetTempChatInfoCallback";
    private static final String MSG_ABSTRACT_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IGetMsgAbstractsCallback";
    private static final String BATCH_FILE_COUNT_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IBatchGroupFileCountCallback";

    private static final long TIMEOUT_MS = 15_000L;

    /** Outcome of one kernel call: transport-level code plus the callback's payload. */
    public static final class Result {
        public int code = -1;
        public String msg = "";
        public boolean timedOut;
        public Object payload;

        public boolean ok() { return !timedOut && code == 0; }

        public String describe() {
            if (timedOut) return msg == null || msg.isEmpty() ? "timeout" : msg;
            if (msg == null || msg.isEmpty()) return "code=" + code;
            return "code=" + code + " " + msg;
        }
    }

    /** One kernel invocation: hand the service and a callback proxy to {@code run}. */
    public interface Call {
        void run(Object svc, Object cb) throws Exception;
    }

    private final QQClient qq;
    private final Ref ref;

    public ExtraSvc(QQClient qq) {
        this.qq = qq;
        this.ref = qq.ref;
    }

    /**
     * Invoke {@code call} and wait for {@code onResult}. The payload (third argument) is kept
     * even when the code is non-zero, so diagnostics can show what QQ returned.
     */
    public Result call(Object svc, String cbClass, String label, Call call) {
        return call(svc, cbClass, label, call, TIMEOUT_MS);
    }

    /** 同样的等待，但给交互类动作一个更短的时限：群头衔这类动作不该让 HTTP 线程卡 15 秒。 */
    public Result call(Object svc, String cbClass, String label, Call call, long timeoutMs) {
        Result r = new Result();
        if (svc == null) {
            r.msg = label + ": service not ready";
            Compat.observe(label, "failed");
            return r;
        }
        try {
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicInteger code = new AtomicInteger(-1);
            final String[] wording = new String[]{""};
            final Object[] payload = new Object[]{null};
            Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(cbClass)}, (p, m, args) -> {
                // Kernel callbacks come in two shapes. Most report `(int code, String msg,
                // <payload>...)`; a few carry the payload alone, e.g.
                // `IBatchQueryCachedGroupDetailInfoCallback.onResult(ArrayList<GroupDetailInfo>)`.
                // Both have to complete the wait, or the second shape silently times out.
                //
                // Only methods named `on*` count as callbacks: `Object.equals` hands the proxy a
                // single non-numeric argument too, and treating that as a payload would let a
                // bookkeeping call complete the wait with the wrong value.
                String cbName = m.getName();
                boolean isCallback = cbName != null && cbName.startsWith("on");
                if (isCallback && args != null && args.length >= 2 && args[0] instanceof Number) {
                    code.set(Ref.asInt(args[0]));
                    wording[0] = Ref.asStr(args[1]);
                    if (args.length >= 3 && args[2] != null) payload[0] = args[2];
                    latch.countDown();
                } else if (isCallback && args != null && args.length == 1 && args[0] != null
                        && !(args[0] instanceof Number)) {
                    code.set(0);
                    wording[0] = "payload";
                    payload[0] = args[0];
                    latch.countDown();
                } else if (L.verbose()) {
                    L.i("ExtraSvc " + label + " cb." + cbName + " args="
                            + (args == null ? 0 : args.length));
                }
                return defOf(m.getReturnType());
            });
            if (L.verbose()) L.i("ExtraSvc invoke " + label + " on " + svc.getClass().getName());
            // QQ's kernel services are main-thread affine: invoking them from an HTTP worker
            // thread returns immediately but the callback never fires. Post the invocation to the
            // main looper (which returns at once) and keep waiting here on the worker thread.
            Looper main = Looper.getMainLooper();
            if (main != null && Looper.myLooper() != main) {
                new Handler(main).post(() -> {
                    try {
                        call.run(svc, cb);
                        if (L.verbose()) L.i("ExtraSvc dispatched " + label);
                    } catch (Throwable t) {
                        L.e("ExtraSvc " + label + " dispatch", t);
                        latch.countDown();
                    }
                });
            } else {
                call.run(svc, cb);
                if (L.verbose()) L.i("ExtraSvc dispatched " + label);
            }
            if (!latch.await(Math.max(1_000L, timeoutMs), TimeUnit.MILLISECONDS)) {
                r.timedOut = true;
                r.msg = label + " timeout";
                Compat.observe(label, "timeout");
                if (L.verbose()) L.i("ExtraSvc " + label + " -> timeout");
                return r;
            }
            r.code = code.get();
            r.msg = wording[0] == null ? "" : wording[0];
            r.payload = payload[0];
            Compat.observe(label, r.ok() ? "ok" : "failed");
            if (L.verbose()) {
                L.i("ExtraSvc " + label + " -> " + r.describe()
                        + (r.payload == null ? "" : " payload=" + r.payload.getClass().getName()));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            r.msg = label + " interrupted";
        } catch (Throwable t) {
            L.e(label, t);
            r.msg = String.valueOf(t);
            Compat.observe(label, "failed");
        }
        return r;
    }

    private static Object defOf(Class<?> r) {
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

    /**
     * Whether a callback payload actually carries something. An empty list or map is what a kernel
     * cache answers when it has nothing — treating that as data would stop the caller from trying
     * the next entry.
     */
    private static boolean hasData(Object payload) {
        if (payload == null) return false;
        if (payload instanceof Collection<?> items) return !items.isEmpty();
        if (payload instanceof Map<?, ?> entries) return !entries.isEmpty();
        if (payload instanceof String text) return !text.trim().isEmpty();
        return true;
    }

    private String selfUid() {
        try {
            return qq.resolveUid(parseUin(qq.selfUin()));
        } catch (Throwable t) {
            return "";
        }
    }

    private static long parseUin(String uin) {
        if (uin == null) return 0;
        try { return Long.parseLong(uin.trim()); } catch (NumberFormatException e) { return 0; }
    }

    // ---------------------------------------------------------------- profile

    // --------------------------------------------------------- group settings

    // ------------------------------------------------------------------ buddy


    // --------------------------------------------------------------- recent

    // ------------------------------------------------------------ group reads


    /**
     * The enum constant is passed straight to native code, so a null here silently returns
     * nothing. Probe the spellings this client knows instead of trusting one.
     */
    private Object groupInfoSource(String name) {
        String[] candidates = name == null || name.trim().isEmpty()
                ? new String[]{"KDATACARD", "KAIO", "KUNSPECIFIED"}
                : new String[]{name.trim(), "KDATACARD", "KUNSPECIFIED"};
        for (String candidate : candidates) {
            try {
                Object value = ref.getStatic(GROUP_INFO_SOURCE, candidate);
                if (value != null) return value;
            } catch (Throwable ignore) {}
        }
        return null;
    }


    // ------------------------------------------------------------------ buddy


    // ---------------------------------------------------------------- profile


    // ----------------------------------------------------------------- message

    // -------------------------------------------------------------- rich media

    // ------------------------------------------------------- group administration

    // ------------------------------------------------------------------ message

    /** The conversation's draft. */
    public Result draft(Object contact) {
        return call(qq.getMsgService(), DRAFT_CB, "getDraft",
                (svc, cb) -> ref.call(svc, "getDraft", contact, cb));
    }

    // ----------------------------------------------------------- 转发 / 语音转文字

    private static final String FORWARD_CB = "com.tencent.qqnt.kernel.nativeinterface.IForwardOperateCallback";

    /**
     * 原生逐条转发：{@code forwardMsg(ArrayList<Long> msgIds, Contact 来源, ArrayList<Contact> 目标,
     * HashMap 附加, IForwardOperateCallback)}。QQ 自己的「转发」菜单走的就是它：图片、文件、语音不重新
     * 上传，消息在目标会话里是新的一条（发送者是本号）。目标可以有多个。
     */
    public Result forward(int srcType, String srcPeer, List<Long> msgIds, List<Object> targets) throws Exception {
        Object src = ref.neu(QQClient.CONTACT, srcType, srcPeer, "");
        ArrayList<Long> ids = new ArrayList<>(msgIds);
        ArrayList<Object> dst = new ArrayList<>(targets);
        return call(qq.getMsgService(), FORWARD_CB, "forwardMsg",
                (svc, cb) -> ref.call(svc, "forwardMsg", ids, src, dst, new HashMap<>(), cb));
    }

    /** 目标会话的 Contact：群号，或私聊对象的 uid。 */
    public Object contact(int chatType, String peer) throws Exception {
        return ref.neu(QQClient.CONTACT, chatType, peer, "");
    }

    /**
     * 语音转文字：{@code translatePtt2Text(msgId, Contact, MsgElement, IOperateCallback)}，就是长按语音点
     * 「转文字」那一下。结果不在回调里，内核把识别出的文字写回那条消息的 {@code pttElement.text}，
     * 所以回调之后重读消息，最多等 {@code waitMs}。
     */
    public JSONObject pttToText(int chatType, String peer, long msgId, Object record, long waitMs) throws Exception {
        Object element = null;
        Object elements = ref.get(record, "elements");
        if (elements instanceof Collection<?> list) {
            for (Object e : list) {
                if (e != null && Ref.asInt(ref.get(e, "elementType")) == 4) { element = e; break; }
            }
        }
        if (element == null) throw new IllegalArgumentException("message has no voice element");
        String ready = pttText(element);
        if (!ready.isEmpty()) return new JSONObject().put("text", ready).put("cached", true);
        Object contact = contact(chatType, peer);
        Object msgElement = element;
        Result r = call(qq.getMsgService(), OPERATE_CB, "translatePtt2Text",
                (svc, cb) -> ref.call(svc, "translatePtt2Text", msgId, contact, msgElement, cb));
        if (!r.ok()) throw ApiError.failed("translatePtt2Text: " + r.describe());
        long deadline = System.currentTimeMillis() + Math.max(1_000L, waitMs);
        while (System.currentTimeMillis() < deadline) {
            QQClient.MsgListResult got = qq.getMsgsByMsgId(chatType, peer, msgId);
            if (got.ok() && got.records != null && !got.records.isEmpty()) {
                Object el = null;
                Object again = ref.get(got.records.get(0), "elements");
                if (again instanceof Collection<?> list) {
                    for (Object e : list) {
                        if (e != null && Ref.asInt(ref.get(e, "elementType")) == 4) { el = e; break; }
                    }
                }
                String text = el == null ? "" : pttText(el);
                if (!text.isEmpty()) return new JSONObject().put("text", text).put("cached", false);
            }
            Thread.sleep(600);
        }
        throw ApiError.failed("voice recognition returned no text in " + waitMs / 1000 + "s");
    }

    private String pttText(Object element) {
        Object ptt = ref.get(element, "pttElement");
        String text = ptt == null ? "" : Ref.asStr(ref.get(ptt, "text"));
        return text == null ? "" : text.trim();
    }

    // --------------------------------------------------------- recent contacts

    // ------------------------------------------------------------------- robot

    // ------------------------------------------------------------ group identity

    /** 群主 / 管理员身份头衔的内置 id（QQ 的群身份目录固定给这两枚）。 */
    static final int TITLE_OWNER = 300;
    static final int TITLE_ADMIN = 301;
    /** 群等级头衔的内置 id：同一 id 在不同群里显示不同的等级名（青铜、彗星……）。 */
    static final int TITLE_LEVEL = 315;
    /** 群主授予的专属头衔：目录里固定是 302，名字就是那段自定义文字。 */
    static final int TITLE_CUSTOM = 302;

    /** 读一次内核 getIdentityList：群头衔、互动标签、群等级都在里面。 */
    public ExtraSvc.Result identityList(long groupCode, long memberUin) {
        return identityList(groupCode, memberUin, TIMEOUT_MS);
    }

    public ExtraSvc.Result identityList(long groupCode, long memberUin, long timeoutMs) {
        if (groupCode == 0) throw new IllegalArgumentException("missing guild_id");
        Object req = neu(NS + "GetIdentityListReq");
        put(req, "groupCode", groupCode);
        put(req, "memberUin", memberUin);
        return call(svc("group"), IDENTITY_LIST_CB, "getIdentityList",
                (svc2, cb) -> ref.call(svc2, "getIdentityList", req, true, cb), timeoutMs);
    }

    /** 把 getIdentityList 的回包整理成调用方看得懂的样子。 */
    JSONObject titleListJson(long groupCode, long memberUin) throws Exception {
        ExtraSvc.Result r = identityList(groupCode, memberUin, 8_000L);
        if (!r.ok()) throw ApiError.failed("getIdentityList: " + r.describe());
        JSONArray titles = new JSONArray();
        Object list = r.payload == null ? null : ref.get(r.payload, "titles");
        if (list instanceof Collection<?> items) {
            for (Object t : items) {
                if (t == null) continue;
                int id = intField(ref.get(t, "titleId"));
                String kind = id == TITLE_OWNER || id == TITLE_ADMIN ? "role"
                        : id == TITLE_CUSTOM ? "custom"
                        : id == TITLE_LEVEL ? "level" : "other";
                titles.put(new JSONObject()
                        .put("title_id", id)
                        .put("name", Ref.asStr(ref.get(t, "name")))
                        .put("worn", Ref.asBool(ref.get(t, "isSet")))
                        .put("kind", kind)
                        .put("pop_text", Ref.asStr(ref.get(t, "popText")))
                        .put("spec_value", Ref.asInt(ref.get(t, "specValue"))));
            }
        }
        String role = roleOf(titles);
        int wornId = 0;
        String worn = "";
        for (int i = 0; i < titles.length(); i++) {
            JSONObject t = titles.optJSONObject(i);
            if (t != null && t.optBoolean("worn")) {
                worn = t.optString("name", "");
                wornId = t.optInt("title_id");
                break;
            }
        }
        JSONObject out = new JSONObject()
                .put("guild_id", String.valueOf(groupCode))
                .put("user_id", String.valueOf(memberUin))
                .put("role", role)
                .put("can_set_special", "owner".equals(role))
                .put("can_wear_role", !"member".equals(role))
                .put("role_title_ids", new JSONObject()
                        .put("owner", TITLE_OWNER).put("admin", TITLE_ADMIN)
                        .put("custom", TITLE_CUSTOM).put("level", TITLE_LEVEL))
                .put("titles", titles)
                .put("default_title_id", defaultTitleId(titles, role))
                .put("special_title", customTitle(titles))
                .put("worn", worn)
                .put("worn_title_id", wornId);
        Object level = r.payload == null ? null : ref.get(r.payload, "level");
        if (level != null) {
            out.put("level", new JSONObject()
                    .put("cur", Ref.asInt(ref.get(level, "curLevel")))
                    .put("name", Ref.asStr(ref.get(level, "name")))
                    .put("progress", Ref.asInt(ref.get(level, "progress"))));
        }
        return out;
    }

    /** 300/301 出现时，对应身份真的在这个账号身上；否则就不是靠猜。 */
    private static String roleOf(JSONArray titles) {
        boolean admin = false;
        for (int i = 0; i < titles.length(); i++) {
            JSONObject t = titles.optJSONObject(i);
            if (t == null) continue;
            int id = t.optInt("title_id");
            if (id == TITLE_OWNER) return "owner";
            if (id == TITLE_ADMIN) admin = true;
        }
        return admin ? "admin" : "member";
    }

    /** 群主授予的专属头衔在身份目录里是 302，名字就是那段自定义文字。 */
    private static String customTitle(JSONArray titles) {
        for (int i = 0; i < titles.length(); i++) {
            JSONObject t = titles.optJSONObject(i);
            if (t != null && t.optInt("title_id") == TITLE_CUSTOM) return t.optString("name", "");
        }
        return "";
    }

    private static int defaultTitleId(JSONArray titles, String role) {
        if ("owner".equals(role)) {
            int owner = findTitle(titles, TITLE_OWNER);
            if (owner > 0) return owner;
        }
        if ("admin".equals(role) || "owner".equals(role)) {
            int admin = findTitle(titles, TITLE_ADMIN);
            if (admin > 0) return admin;
        }
        int level = firstKind(titles, "level");
        if (level > 0) return level;
        return firstWearable(titles);
    }

    private static int findTitle(JSONArray titles, int wanted) {
        for (int i = 0; i < titles.length(); i++) {
            JSONObject t = titles.optJSONObject(i);
            if (t != null && t.optInt("title_id") == wanted) return wanted;
        }
        return -1;
    }

    private static int firstKind(JSONArray titles, String kind) {
        for (int i = 0; i < titles.length(); i++) {
            JSONObject t = titles.optJSONObject(i);
            if (t != null && kind.equals(t.optString("kind"))) return t.optInt("title_id");
        }
        return -1;
    }

    private static int firstWearable(JSONArray titles) {
        for (int i = 0; i < titles.length(); i++) {
            JSONObject t = titles.optJSONObject(i);
            if (t == null) continue;
            int id = t.optInt("title_id");
            if (id > 0) return id;
        }
        return -1;
    }

    private static int findTitleByName(JSONArray titles, String wanted) {
        if (wanted == null || wanted.isEmpty()) return -1;
        for (int i = 0; i < titles.length(); i++) {
            JSONObject t = titles.optJSONObject(i);
            if (t != null && wanted.equalsIgnoreCase(t.optString("name", "").trim())) {
                return t.optInt("title_id");
            }
        }
        return -1;
    }

    private static boolean isOff(String value) {
        String v = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        return v.equals("off") || v.equals("none") || v.equals("clear") || v.equals("摘")
                || v.equals("取消") || v.equals("下掉") || v.equals("关");
    }

    private static boolean isOwnerRole(String value) {
        String v = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        return v.equals("owner") || v.equals("群主") || v.equals("主人");
    }

    private static boolean isAdminRole(String value) {
        String v = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        return v.equals("admin") || v.equals("管理员") || v.equals("管理");
    }

    private static boolean isLevelRole(String value) {
        String v = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        return v.equals("level") || v.equals("等级") || v.equals("群等级");
    }

    /** 内核把 id 写成 String（"300"）的情况很常见，别直接 Number 强转。 */
    private static int intField(Object value) {
        if (value instanceof Number n) return n.intValue();
        if (value == null) return 0;
        try { return Integer.parseInt(String.valueOf(value).trim()); }
        catch (NumberFormatException e) { return 0; }
    }

    private static JSONObject attempt(String strategy, boolean ok, String msg) throws Exception {
        return new JSONObject().put("strategy", strategy).put("ok", ok).put("msg", msg == null ? "" : msg);
    }

    private static String attemptsText(JSONArray attempts) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < attempts.length(); i++) {
            JSONObject a = attempts.optJSONObject(i);
            if (a == null) continue;
            if (out.length() > 0) out.append("; ");
            out.append(a.optString("strategy", "?"));
            if (a.optBoolean("ok")) out.append(" ok");
            else out.append(" failed ").append(a.optString("msg", ""));
        }
        return out.toString();
    }

    /**
     * 按 role / name / title_id 解析要戴哪一枚头衔。
     *
     * <p>300/301 不是“随便填就能上报”的编号：它们只有真的群主/管理员才会出现在身份目录里。
     * 不在目录里就说明服务器不会接受，返回 -1，由调用方决定是写专属头衔还是把原因说清楚。
     * 返回 -2 表示“摘”：清掉专属头衔，再回到身份目录里的默认头衔。
     */
    private static int resolveTitleId(JSONArray titles, int explicit, String role, String name) {
        if (explicit > 1) return explicit;
        String r = role == null ? "" : role.trim().toLowerCase(Locale.ROOT);
        String wanted = name == null ? "" : name.trim();
        if (isOff(r) || isOff(wanted)) return -2;
        if (isOwnerRole(r) || "群主".equals(wanted)) {
            int id = findTitle(titles, TITLE_OWNER);
            if (id > 0) return id;
            id = findTitleByName(titles, "群主");
            return id > 0 ? id : -1;
        }
        if (isAdminRole(r) || "管理员".equals(wanted)) {
            int id = findTitle(titles, TITLE_ADMIN);
            if (id > 0) return id;
            id = findTitleByName(titles, "管理员");
            return id > 0 ? id : -1;
        }
        if (isLevelRole(r) || "等级".equals(wanted) || "群等级".equals(wanted)) {
            int id = findTitle(titles, TITLE_LEVEL);
            if (id > 0) return id;
            id = firstKind(titles, "level");
            if (id > 0) return id;
            return firstWearable(titles);
        }
        if (!wanted.isEmpty()) {
            return findTitleByName(titles, wanted);
        }
        return defaultTitleId(titles, roleOf(titles));
    }

    private static String titleName(JSONArray titles, int titleId) {
        for (int i = 0; i < titles.length(); i++) {
            JSONObject t = titles.optJSONObject(i);
            if (t != null && t.optInt("title_id") == titleId) return t.optString("name", "");
        }
        return "";
    }

    private static boolean hasTitle(JSONArray titles, int titleId) {
        return titleId > 0 && findTitle(titles, titleId) > 0;
    }

    private static String hintFor(String reason, String role, String display) {
        String label = display == null || display.isEmpty() ? "这枚头衔" : "「" + display + "」";
        return switch (reason) {
            case "owner_required" -> "owner".equals(role)
                    ? "你是群主，但 QQ 这次没有接受" + label + "；检查一下头衔长度（最多六字）或稍后再试。"
                    : "你在这个群是" + ("admin".equals(role) ? "管理员" : "普通成员")
                            + "，QQ 只让群主写专属头衔。想显示" + label
                            + "，让群主用「设置专属头衔」给你写；写好后用 title_list 就能看到并戴上。";
            case "not_available" -> "本群身份目录里没有" + label
                    + "。普通成员只能戴已经获得的身份头衔（群等级、群主授予的专属头衔）；群主 / 管理员身份要真的拥有对应角色。";
            case "kernel_refused" -> "QQ 拒绝了" + label + " 的上报。普通成员戴不上群主 / 管理员身份，换一枚目录里已有的头衔试试。";
            case "special_failed" -> "写专属头衔失败了，QQ 没有接受" + label + "。";
            case "timeout" -> "QQ 内核没有及时回话，稍后再试。";
            default -> "这次没有戴上" + label + "。";
        };
    }

    /** 内核佩戴身份目录里已有的头衔：只发 groupId + titleId。 */
    private ExtraSvc.Result wearByKernel(long groupCode, int titleId) {
        Object req = neu(NS + "SetIdentityTitleInfoReq");
        put(req, "groupId", groupCode);
        put(req, "titleId", titleId);
        return call(svc("group"), OPERATE_CB, "setIdentityTitleInfo",
                (svc2, cb) -> ref.call(svc2, "setIdentityTitleInfo", req, cb), 8_000L);
    }

    /**
     * 写自己的专属头衔（0x8FC_2）。只有群主能做，写成功后身份目录里会多出一枚 302，
     * 名字就是这段文字；写成功后可以在 title_list 里看到并戴上。
     */
    private PacketSvc.Result setSpecialTitle(long groupCode, long targetUin, String title) throws Exception {
        String uid = uidFor(groupCode, targetUin);
        if (uid.isEmpty()) throw ApiError.failed("cannot resolve uid for " + targetUin);
        byte[] member = Pb.w().string(1, uid).string(5, title).varint(6, -1L).string(7, title).toByteArray();
        byte[] body = Pb.w().varint(1, groupCode).varint(2, 1).message(3, member).toByteArray();
        return qq.packets().sendOidb(0x8FC, 2, body, 8_000L);
    }

    private String uidFor(long groupCode, long uin) {
        try {
            String uid = qq.resolveUid(uin);
            if (uid != null && !uid.isEmpty()) return uid;
        } catch (Throwable ignore) {}
        try {
            Object member = qq.cachedGroupMember(groupCode, null, uin);
            if (member != null) {
                String uid = Ref.asStr(ref.getOrNull(member, "uid"));
                if (!uid.isEmpty()) return uid;
            }
            Map<String, Object> members = qq.getAllMembers(groupCode);
            if (members != null) {
                for (Object candidate : members.values()) {
                    if (candidate != null && Ref.asLong(ref.get(candidate, "uin")) == uin) {
                        return Ref.asStr(ref.get(candidate, "uid"));
                    }
                }
            }
        } catch (Throwable ignore) {}
        return "";
    }

    private Object titleList(JSONObject p) throws Exception {
        long g = groupOf(p);
        if (g == 0) throw ApiError.badRequest("missing guild_id");
        long u = parseUin(p.optString("user_id", ""));
        if (u == 0) u = parseUin(qq.selfUin());
        return titleListJson(g, u);
    }

    private Object wearTitle(JSONObject p) throws Exception {
        long g = groupOf(p);
        if (g == 0) throw ApiError.badRequest("missing guild_id");
        long self = parseUin(qq.selfUin());
        long target = parseUin(p.optString("user_id", ""));
        if (target == 0) target = self;
        if (target != self) {
            throw ApiError.badRequest("title_wear 只改本登录号自己的头衔；给别人写头衔用 group_title / special_title");
        }
        String role = p.optString("role", "");
        String wantedName = p.optString("name", "").trim();
        String customText = p.optString("title", "").trim();
        int explicit = p.has("title_id") ? p.optInt("title_id", -1) : -1;
        String strategy = p.optString("strategy", "auto").trim().toLowerCase(Locale.ROOT);
        boolean verify = p.optBoolean("verify", true);
        long settle = Math.max(0, Math.min(2000, p.optLong("settle_ms", 350)));
        if (explicit == 0 || explicit == 1) {
            throw ApiError.badRequest("title_id 0/1 是群头衔显示开关，不是可佩戴的头衔；要摘头衔请用 role=off");
        }
        if (customText.codePointCount(0, customText.length()) > 6) {
            customText = customText.substring(0, customText.offsetByCodePoints(0, 6));
        }

        JSONObject before = titleListJson(g, self);
        String selfRole = before.optString("role", "member");
        boolean owner = "owner".equals(selfRole);
        JSONArray titles = before.optJSONArray("titles");
        int titleId = resolveTitleId(titles, explicit, role, wantedName);
        boolean off = titleId == -2 || isOff(role) || isOff(wantedName) || "off".equals(strategy);

        // 想要「群主 / 管理员」但身份目录里没有时，改用群主专属头衔的那段文字。
        // 这条通道是群主专属，普通成员不会被服务器接受；会把原因说清楚。
        String specialText = customText;
        if (specialText.isEmpty() && !off) {
            if (isOwnerRole(role) || "群主".equals(wantedName)) specialText = "群主";
            else if (isAdminRole(role) || "管理员".equals(wantedName)) specialText = "管理员";
        }

        JSONArray attempts = new JSONArray();
        boolean accepted = false;
        String source = "";
        String reason = "";
        String display = !specialText.isEmpty() ? specialText : titleName(titles, titleId);
        boolean customRequest = !customText.isEmpty();
        boolean identityFirst = titleId > 0 && !customRequest && !"special".equals(strategy);

        if (off) {
            if (owner) {
                PacketSvc.Result r = setSpecialTitle(g, self, "");
                attempts.put(attempt("special_clear", r.ok(), r.describe()));
            }
            int def = defaultTitleId(titles, selfRole);
            int wornId = before.optInt("worn_title_id");
            if (def > 0 && def != wornId) {
                ExtraSvc.Result r = wearByKernel(g, def);
                attempts.put(attempt("identity", r.ok(), r.describe()));
                accepted = r.ok();
                source = accepted ? "identity" : "";
                display = titleName(titles, def);
                if (accepted) titleId = def;
                if (!accepted) reason = failureReason(r.describe());
            } else {
                accepted = true;
                source = "default";
                display = titleName(titles, wornId);
            }
        } else if (identityFirst) {
            ExtraSvc.Result r = wearByKernel(g, titleId);
            attempts.put(attempt("identity", r.ok(), r.describe()));
            accepted = r.ok();
            source = accepted ? "identity" : "";
            if (!accepted && owner && !specialText.isEmpty()) {
                PacketSvc.Result s = setSpecialTitle(g, self, specialText);
                attempts.put(attempt("special", s.ok(), s.describe()));
                accepted = s.ok();
                source = accepted ? "special" : "";
                if (!accepted) reason = failureReason(s.describe());
            } else if (!accepted) {
                reason = failureReason(r.describe());
            }
        } else if (!specialText.isEmpty()) {
            if (owner) {
                PacketSvc.Result r = setSpecialTitle(g, self, specialText);
                attempts.put(attempt("special", r.ok(), r.describe()));
                accepted = r.ok();
                source = accepted ? "special" : "";
                if (!accepted) reason = failureReason(r.describe());
            } else {
                attempts.put(attempt("special", false, "only the group owner can write a custom title"));
                reason = "owner_required";
            }
        } else {
            reason = "not_available";
        }

        JSONObject out = new JSONObject()
                .put("guild_id", String.valueOf(g))
                .put("title_id", titleId > 0 ? titleId : 0)
                .put("title", display == null ? "" : display)
                .put("source", source)
                .put("role", selfRole)
                .put("can_set_special", owner)
                .put("accepted", accepted)
                .put("attempts", attempts)
                .put("msg", attemptsText(attempts))
                // ok 只表示这次请求被处理完了；真正有没有戴上请看 accepted / worn。
                // 这样“普通成员戴不上群主”不会反复触发发件熔断，也不会被误报成模块没更新。
                .put("ok", true);

        boolean worn = accepted;
        int wornId = titleId > 0 ? titleId : 0;
        String wornName = display == null ? "" : display;
        if (verify && accepted) {
            if (settle > 0) Thread.sleep(settle);
            JSONObject after = titleListJson(g, self);
            JSONArray list = after.optJSONArray("titles");
            worn = false;
            for (int i = 0; i < list.length(); i++) {
                JSONObject t = list.optJSONObject(i);
                if (t == null || !t.optBoolean("worn")) continue;
                wornName = t.optString("name", "");
                wornId = t.optInt("title_id");
                worn = "special".equals(source)
                        ? wornName.equals(display)
                        : ("identity".equals(source) ? wornId == titleId : true);
                break;
            }
            out.put("titles", list)
                    .put("worn_title_id", wornId)
                    .put("worn_name", wornName)
                    .put("worn", worn);
            if (!worn && reason.isEmpty()) reason = "not_reflected";
        } else {
            out.put("worn_title_id", wornId).put("worn_name", wornName).put("worn", worn);
        }
        if (!accepted && reason.isEmpty()) reason = "kernel_refused";
        if (!reason.isEmpty()) {
            out.put("reason", reason).put("hint", hintFor(reason, selfRole, display));
        }
        return out;
    }

    private static String failureReason(String detail) {
        String text = detail == null ? "" : detail.toLowerCase(Locale.ROOT);
        if (text.contains("timeout")) return "timeout";
        if (text.contains("1013") || text.contains("20000") || text.contains("permission")
                || text.contains("denied") || text.contains("not available")) return "owner_required";
        return "kernel_refused";
    }

    // ========================================================== 扩展动作注册表
    //
    // 每个动作在这里登记一次：规范名、别名、是否写入、参数说明，以及一次调用。
    // 新增动作前先核三件事：
    //   1. 类名在 QQ 的 dex 类索引里；
    //   2. 请求结构体的字段名（对单个类反编译核对，字段改名是静默失败）；
    //   3. 入口会不会回调（现场探测，只信 observed）。
    // 结构体字段的取值都记在下方注释里，取自本机 QQ 9.3.65 的反编译结果。

    /** 返回 {@link Result}（等内核回调）或 {@link org.json.JSONObject}（同步读）。 */
    public interface Fn { Object run(ExtraSvc s, JSONObject p) throws Exception; }

    /** 一个内核扩展动作。 */
    public static final class Spec {
        public final String name;
        public final String[] alias;
        /** 会改 QQ 那边的状态（capabilities 里归入写动作，失败要抛给调用方）。 */
        public final boolean write;
        /** 出站动作要不要排进 OutboundGate（限频、串行、熔断）。 */
        public final boolean gated;
        public final String params;
        public final Fn fn;
        Spec(String name, String[] alias, boolean write, boolean gated, String params, Fn fn) {
            this.name = name; this.alias = alias; this.write = write; this.gated = gated;
            this.params = params; this.fn = fn;
        }
    }

    private static final List<Spec> ACTIONS = new ArrayList<>();

    private static void reg(String name, String[] alias, boolean write, String params, Fn fn) {
        reg(name, alias, write, write, params, fn);
    }

    /** 写入但不必排出站队列的少数动作（见 typing）：写语义照旧，只是不占发送名额。 */
    private static void reg(String name, String[] alias, boolean write, boolean gated, String params, Fn fn) {
        ACTIONS.add(new Spec(name, alias, write, gated, params, fn));
    }

    public static List<Spec> actions() {
        return Collections.unmodifiableList(ACTIONS);
    }

    private static volatile Map<String, Spec> actionIndex;

    public static Spec find(String name) {
        if (name == null || name.isEmpty()) return null;
        Map<String, Spec> index = actionIndex;
        if (index == null) {
            Map<String, Spec> built = new HashMap<>();
            for (Spec spec : ACTIONS) {
                built.put(spec.name, spec);
                for (String alias : spec.alias) built.put(alias, spec);
            }
            index = built;
            actionIndex = built;
        }
        return index.get(name);
    }

    // ------------------------------------------------------------------ 取参

    /** 从 channel_id / guild_id+user_id 里取群号。 */
    static long groupOf(JSONObject p) {
        long g = p.optLong("guild_id", p.optLong("group_id", 0));
        if (g != 0) return g;
        String ch = p.optString("channel_id", "");
        if (!ch.isEmpty() && !Codec.isPrivateChannel(ch))
            return Codec.channelPeer(ch);
        return 0;
    }

    /** 会话 Contact（QQ 的 kernelpublic Contact）：群聊用群号，私聊用 UID。 */
    Object contactOf(JSONObject p) throws Exception {
        long g = groupOf(p);
        if (g != 0) return ref.neu(QQClient.CONTACT, QQClient.CT_GROUP, String.valueOf(g), "");
        String ch = p.optString("channel_id", "");
        long uin = 0;
        if (!ch.isEmpty() && Codec.isPrivateChannel(ch))
            uin = Codec.channelPeer(ch);
        else uin = parseUin(p.optString("user_id", ""));
        if (uin == 0) throw new IllegalArgumentException("missing channel_id");
        String uid = qq.resolveUid(uin);
        if (uid == null || uid.isEmpty()) uid = String.valueOf(uin);
        return ref.neu(QQClient.CONTACT, QQClient.CT_C2C, uid, "");
    }

    private Object neu(String cls, Object... args) { return ref.neu(cls, args); }
    private void put(Object o, String f, Object v) { if (v != null) ref.put(o, f, v); }
    private Object enumOf(String cls, String name) {
        try { return ref.getStatic(cls, name); } catch (Throwable t) { return null; }
    }

    private static ArrayList<Long> longs(JSONArray a) {
        ArrayList<Long> out = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) out.add(a.optLong(i));
        return out;
    }
    private static ArrayList<String> strings(JSONArray a) {
        ArrayList<String> out = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) out.add(a.optString(i, ""));
        return out;
    }
    private static ArrayList<Integer> ints(JSONArray a) {
        ArrayList<Integer> out = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) out.add(a.optInt(i));
        return out;
    }

    /** 同步读到的东西直接包成 JSON；内核回调的读走 {@link Result}。 */
    private static JSONObject ok(JSONObject body) throws Exception {
        return body == null ? new JSONObject() : body;
    }

    private static final String[] NONE = new String[0];

    // ------------------------------------------------------ 新用到的回调接口

    private static final String INLINE_KEYBOARD_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IClickInlineKeyboardButtonCallback";
    private static final String ESSENCE_CACHED_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IQueryCachedEssenceCallback";
    private static final String JOIN_GROUP_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IJoinGroupCallback";
    private static final String JOIN_INFO_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IGroupInfoForJoinCallback";
    private static final String BULLETIN_PIC_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IUploadGroupBulletinPicCallback";
    private static final String GROUP_PROFILE_CARD_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IGetGroupProfileCardInfoCallback";
    private static final String GROUP_ITEM_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IGroupItemCallback";
    private static final String GROUP_FILE_RESULT_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IGroupFileCommonResultCallback";
    private static final String DELETE_GROUP_FILE_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IDeleteGroupFileCallback";
    private static final String RENAME_GROUP_FILE_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IRenameGroupFileCallback";
    private static final String MOVE_GROUP_FILE_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IMoveGroupFileCallback";
    private static final String TRANS_GROUP_FILE_CB =
            "com.tencent.qqnt.kernel.nativeinterface.ITransGroupFileCallback";
    private static final String OCR_SEARCH_CB =
            "com.tencent.qqnt.kernel.nativeinterface.ISearchOcrDataCallback";
    private static final String OCR_GET_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IGetOcrDataCallback";
    private static final String AT_ALL_TIMES_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IGetGroupRemainAtAllTimesOperateCallback";
    private static final String GROUP_FILE_INFO_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IGroupFileInfoCallback";
    private static final String SEARCH_GROUP_FILE_CB =
            "com.tencent.qqnt.kernel.nativeinterface.ISearchGroupFileCallback";

    private static final String TRANSFER_GROUP_CB =
            "com.tencent.qqnt.kernel.nativeinterface.ITransferGroupCallback";
    private static final String BATCH_DETAIL_REQ =
            "com.tencent.qqnt.kernel.nativeinterface.BatchQueryCachedGroupDetailInfoReq";
    private static final String BATCH_DETAIL_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IBatchQueryCachedGroupDetailInfoCallback";

    private static final AtomicInteger LIKE_SEQ = new AtomicInteger((int) (System.nanoTime() & 0xFFFF) + 1);
    /** ReqHead.vCookies：手机端点赞包里固定带的那段（oicq 抓包同值）。 */
    private static final byte[] LIKE_COOKIE = {0x0C, 0x18, 0x00, 0x01, 0x06, 0x01, 0x31, 0x16, 0x01, 0x31};

    static {
        final String NS = "com.tencent.qqnt.kernel.nativeinterface.";

        // ------------------------------------------------------------ 消息

        // sendShowInputStatusReq(int chatType, int eventType, String peerUid, cb)
        //
        // 输入状态不是消息：它没有内容、没有回执意义、重复发也不会多出一条，所以不过
        // OutboundGate。过闸反而有害——每次「正在输入」都占一个出站名额（默认每秒一个、
        // 每分钟二十个），真话就得排在它后面，一串多气泡回复会被自己的输入状态拖慢。
        reg("typing", new String[]{"input_status", "set_input_status"}, true, false,
                "channel_id|guild_id|user_id, event_type?",
                (s, p) -> {
                    long g = groupOf(p);
                    String peer;
                    int chatType;
                    if (g != 0) { chatType = QQClient.CT_GROUP; peer = String.valueOf(g); }
                    else {
                        chatType = QQClient.CT_C2C;
                        long uin = parseUin(p.optString("user_id", ""));
                        String ch = p.optString("channel_id", "");
                        if (uin == 0 && !ch.isEmpty())
                            uin = Codec.channelPeer(ch);
                        if (uin == 0) throw new IllegalArgumentException("missing channel_id");
                        String uid = s.qq.resolveUid(uin);
                        peer = uid == null || uid.isEmpty() ? String.valueOf(uin) : uid;
                    }
                    final int eventType = p.optInt("event_type", 1);
                    return s.call(s.svc("msg"), OPERATE_CB, "sendShowInputStatusReq",
                            (svc2, cb) -> s.ref.call(svc2, "sendShowInputStatusReq",
                                    chatType, eventType, peer, cb));
                });

        reg("mark_read", NONE, true, "channel_id",
                (s, p) -> s.call(s.svc("msg"), OPERATE_CB, "setMsgRead",
                        (svc2, cb) -> s.ref.call(svc2, "setMsgRead", s.contactOf(p), cb)));

        reg("mark_read_seq", new String[]{"mark_read_message"}, true, "channel_id, message_seq",
                (s, p) -> s.call(s.svc("msg"), OPERATE_CB, "setSpecificMsgReadAndReport",
                        (svc2, cb) -> s.ref.call(svc2, "setSpecificMsgReadAndReport",
                                s.contactOf(p), p.optLong("message_seq", 0), cb)));

        reg("mark_all_read", NONE, true, "",
                (s, p) -> s.call(s.svc("msg"), OPERATE_CB, "setAllC2CAndGroupMsgRead",
                        (svc2, cb) -> s.ref.call(svc2, "setAllC2CAndGroupMsgRead", cb)));

        // getMsgAbstract(Contact, long msgSeq, IGetMsgAbstractsCallback)
        reg("message_abstract", NONE, false, "channel_id, message_seq",
                (s, p) -> s.call(s.svc("msg"), MSG_ABSTRACT_CB, "getMsgAbstract",
                        (svc2, cb) -> s.ref.call(svc2, "getMsgAbstract",
                                s.contactOf(p), p.optLong("message_seq", 0), cb)));

        // clickInlineKeyboardButton(InlineKeyboardClickInfo, IClickInlineKeyboardButtonCallback)
        // InlineKeyboardClickInfo: botAppid(long) buttonId(String) callbackData(String)
        //   chatType(int) dmFlag(int) guildId(String) msgSeq(long) peerId(String)
        reg("click_inline_keyboard", NONE, true,
                "channel_id, button_id, callback_data?, bot_appid?, msg_seq?",
                (s, p) -> {
                    Object info = s.neu(NS + "InlineKeyboardClickInfo");
                    long g = groupOf(p);
                    s.put(info, "botAppid", p.optLong("bot_appid", 0));
                    s.put(info, "buttonId", p.optString("button_id", ""));
                    s.put(info, "callbackData", p.optString("callback_data", ""));
                    s.put(info, "chatType", g != 0 ? QQClient.CT_GROUP : QQClient.CT_C2C);
                    s.put(info, "guildId", g != 0 ? String.valueOf(g) : "");
                    s.put(info, "msgSeq", p.optLong("msg_seq", 0));
                    s.put(info, "peerId", g != 0 ? String.valueOf(g) : p.optString("user_id", ""));
                    return s.call(s.svc("msg"), INLINE_KEYBOARD_CB, "clickInlineKeyboardButton",
                            (svc2, cb) -> s.ref.call(svc2, "clickInlineKeyboardButton", info, cb));
                });

        // reeditRecallMsg(Contact, long msgSeq, IOperateCallback)
        reg("reedit_recall", NONE, true, "channel_id, message_seq",
                (s, p) -> s.call(s.svc("msg"), OPERATE_CB, "reeditRecallMsg",
                        (svc2, cb) -> s.ref.call(svc2, "reeditRecallMsg",
                                s.contactOf(p), p.optLong("message_seq", 0), cb)));

        // ---- 图片 OCR（IKernelSearchService）。三个入口的参数语义未从反编译确定，
        //      这里按原样透传，标为 read：它们只落本地 OCR 库，不产生出站动作。
        reg("image_ocr", NONE, false, "path, a?, b?（参数语义未核，原样透传）",
                (s, p) -> {
                    final int a = p.optInt("a", 0);
                    final int b = p.optInt("b", 0);
                    final String path = p.optString("path", p.optString("image", ""));
                    return s.call(s.svc("search"), OPERATE_CB, "doOcrOnPicMsg",
                            (svc2, cb) -> s.ref.call(svc2, "doOcrOnPicMsg", path, a, b, cb));
                });

        reg("ocr_data", NONE, false, "keyword, a?, b?（参数语义未核）",
                (s, p) -> {
                    final String kw = p.optString("keyword", "");
                    final String b = p.optString("b", "");
                    final int c = p.optInt("c", 0);
                    return s.call(s.svc("search"), OCR_SEARCH_CB, "searchOcrData",
                            (svc2, cb) -> s.ref.call(svc2, "searchOcrData", kw, b, c, cb));
                });

        reg("ocr_by_aio", NONE, false, "peer, a?（参数语义未核）",
                (s, p) -> {
                    final String peer = p.optString("peer", p.optString("channel_id", ""));
                    final int a = p.optInt("a", 0);
                    return s.call(s.svc("search"), OCR_GET_CB, "getOcrDataByAIO",
                            (svc2, cb) -> s.ref.call(svc2, "getOcrDataByAIO", peer, a, cb));
                });

        // -------------------------------------------------------------- 群

        // getGroupRemainAtTimes(groupCode, IGetGroupRemainAtAllTimesOperateCallback)
        //   -> GroupAtInfo: canAtAll RemainAtAllCountForUin RemainAtAllCountForGroup canNotAtAllMsg
        // QQ 自己在输入框里打出 @ 时问的就是这个（面板上「@全体成员 剩余 N 次」）。
        // 与 satori-wx 同名同形：{allowed, remaining, group_remaining, reason}，没有上限的写 null。
        reg("at_all_quota", NONE, false, "channel_id|guild_id",
                (s, p) -> {
                    long g = groupOf(p);
                    if (g == 0) throw new IllegalArgumentException("missing channel_id");
                    Result r = s.call(s.svc("group"), AT_ALL_TIMES_CB, "getGroupRemainAtTimes",
                            (svc2, cb) -> s.ref.call(svc2, "getGroupRemainAtTimes", g, cb));
                    if (!r.ok() || r.payload == null)
                        throw new IllegalStateException("at_all_quota: " + r.describe());
                    Object info = r.payload;
                    Object can = s.ref.get(info, "canAtAll");
                    boolean allowed = can instanceof Boolean b ? b : Ref.asInt(can) != 0;
                    String reason = allowed ? "" : Ref.asStr(s.ref.get(info, "canNotAtAllMsg"));
                    return new JSONObject()
                            .put("allowed", allowed)
                            .put("remaining", Ref.asInt(s.ref.get(info, "RemainAtAllCountForUin")))
                            .put("group_remaining", Ref.asInt(s.ref.get(info, "RemainAtAllCountForGroup")))
                            .put("reason", reason == null ? "" : reason);
                });

        // 结果不在 onResult 里，走 IKernelGroupListener.onShutUpMemberListChanged。
        reg("group_shut_up_list", new String[]{"group_mute_list"}, false, "guild_id",
                (s, p) -> s.readShutUpList(groupOf(p)));

        // getJoinGroupLink(GroupLinkReq, IGetJoinGroupLinkCallback)
        // GroupLinkReq: groupCode(long) srcId(int) needShortUrl(boolean) additionalParam(String)
        reg("group_join_link", new String[]{"group_share_link"}, false,
                "guild_id, src_id?, short_url?",
                (s, p) -> {
                    Object req = s.neu(NS + "GroupLinkReq");
                    s.put(req, "groupCode", groupOf(p));
                    s.put(req, "srcId", p.optInt("src_id", 73));
                    s.put(req, "needShortUrl", p.optBoolean("short_url", true));
                    s.put(req, "additionalParam", p.optString("additional_param", ""));
                    return s.call(s.svc("group"), JOIN_LINK_CB, "getJoinGroupLink",
                            (svc2, cb) -> s.ref.call(svc2, "getJoinGroupLink", req, cb));
                });

        // 群精华列表：内核 fetchGroupEssenceList 在本机 9.3.75/9.3.80 上调用即段错误，
        // 改走精华 H5 页自己的数据接口（QunWeb.essenceList），按页翻。
        reg("group_essence_list", NONE, false, "guild_id, page?（从 0 起）, page_limit?（≤50）, pskey?",
                (s, p) -> {
                    long g = groupOf(p);
                    if (g == 0) throw new IllegalArgumentException("missing guild_id");
                    return QunWeb.essenceList(s.webTicket(p), g, p.optInt("page", p.optInt("page_start", 0)),
                            p.optInt("page_limit", p.optInt("limit", 20)));
                });

        // 群荣誉榜（龙王、群聊之火、群聊炽焰、冒尖小春笋、快乐源泉…）：客户端「群荣誉」H5 页的
        // 数据接口 /cgi-bin/qunapp/honor_*。内核只有本号自己的荣誉（getGroupHonorList），没有榜单。
        reg("group_honor", new String[]{"group_honors"}, false,
                "guild_id, kind?（talkative 龙王 / performer 群聊之火 / legend 群聊炽焰 / newbie 冒尖小春笋 / "
                        + "emotion 快乐源泉 / all，默认 all）, limit?（每类 ≤50，默认 10）",
                (s, p) -> {
                    long g = groupOf(p);
                    if (g == 0) throw new IllegalArgumentException("missing guild_id");
                    return QunWeb.honors(s.webTicket(p), g, p.optString("kind", p.optString("type", "all")),
                            p.optInt("limit", 10));
                });

        // getGroupRecommendContactArkJson(long groupCode, cb) / getBuddyRecommendContactArkJson(
        // long uin, String phone, cb)：QQ「推荐给好友」那张名片卡。回的是 ark 载荷，原样放进
        // <satori-qq:json data="…"/> 就能发出去；发送时也可以直接写 <satori-qq:contact type id/>。
        reg("contact_card", new String[]{"share_contact"}, false,
                "type（group / user）, id（群号或 QQ 号）",
                (s, p) -> s.contactArk(p.optString("type", p.has("guild_id") ? "group" : "user"),
                        p.optString("id", p.optString("guild_id", p.optString("user_id", "")))));

        // fetchFavEmojiList(String resId, int count, boolean backward, boolean forceRefresh, cb)：
        // 本号收藏的表情。条目里的 url / 本地路径可直接放进 <img sub-type="1"/> 当表情发。
        reg("fav_emoji_list", new String[]{"custom_face_list"}, false,
                "count?（默认 48，≤200）, refresh?",
                (s, p) -> {
                    int count = Math.max(1, Math.min(p.optInt("count", 48), 200));
                    boolean refresh = p.optBoolean("refresh", false);
                    return s.call(s.svc("msg"), "com.tencent.qqnt.kernel.nativeinterface.IFetchFavEmojiListCallback", "fetchFavEmojiList",
                            (svc2, cb) -> s.ref.call(svc2, "fetchFavEmojiList", "", count, true, refresh, cb));
                });

        // getGroupLatestEssenceList(GetGroupLatestEssenceListReq, IGetGroupLatestEssenceListCallback)
        // GetGroupLatestEssenceListReq: groupCode(long) sign(String) pageCookie(String)
        //   msgType(int) excludeMsgType(int) signTs(long) source(int)
        // 内核 getGroupLatestEssenceList 在 9.3.95 回 code=2 "system error!"；精华页自己的
        // 数据接口一直可用，按第一页返回同样的固定字段（source 标明来路）。
        reg("group_essence_latest", NONE, false, "guild_id, count?",
                (s, p) -> {
                    long g = groupOf(p);
                    if (g == 0) throw new IllegalArgumentException("missing guild_id");
                    JSONObject out = QunWeb.essenceList(s.webTicket(p), g, 0, p.optInt("count", 20));
                    out.put("source", "qun.qq.com");
                    return out;
                });

        // queryCachedEssenceMsg(EssenceKey, IQueryCachedEssenceCallback)
        // EssenceKey: groupCode(long) msgRandom(int) msgSeq(int)
        reg("group_essence_cached", NONE, false, "guild_id, msg_seq, msg_random",
                (s, p) -> {
                    Object key = s.neu(NS + "EssenceKey");
                    s.put(key, "groupCode", groupOf(p));
                    s.put(key, "msgSeq", p.optInt("msg_seq", 0));
                    s.put(key, "msgRandom", p.optInt("msg_random", 0));
                    return s.call(s.svc("group"), ESSENCE_CACHED_CB, "queryCachedEssenceMsg",
                            (svc2, cb) -> s.ref.call(svc2, "queryCachedEssenceMsg", key, cb));
                });

        // modifyGroupRemark(long groupCode, String remark, IOperateCallback)
        reg("group_remark", new String[]{"set_group_remark"}, true, "guild_id, remark",
                (s, p) -> s.call(s.svc("group"), OPERATE_CB, "modifyGroupRemark",
                        (svc2, cb) -> s.ref.call(svc2, "modifyGroupRemark",
                                groupOf(p), p.optString("remark", ""), cb)));

        // quitGroupV2(QuitGroupReq, IOperateCallback)
        // QuitGroupReq: groupCode(long) needDeleteLocalMsg(boolean)
        reg("group_quit", new String[]{"quit_group"}, true, "guild_id, delete_local_msg?",
                (s, p) -> {
                    Object req = s.neu(NS + "QuitGroupReq");
                    s.put(req, "groupCode", groupOf(p));
                    s.put(req, "needDeleteLocalMsg", p.optBoolean("delete_local_msg", false));
                    return s.call(s.svc("group"), OPERATE_CB, "quitGroupV2",
                            (svc2, cb) -> s.ref.call(svc2, "quitGroupV2", req, cb));
                });

        // reqToJoinGroup(ReqToGroup, IOperateCallback)
        // ReqToGroup: groupCode(long) sourceId(int) sourceSubId(int) richMsg(byte[])
        //   applyMsg(String) token(String) auth(String) noVerifyAuth(String) transInfo(byte[])
        reg("group_join", new String[]{"req_to_join_group"}, true,
                "guild_id, apply_msg?, source_id?, token?, auth?",
                (s, p) -> {
                    Object req = s.neu(NS + "ReqToGroup");
                    s.put(req, "groupCode", groupOf(p));
                    s.put(req, "sourceId", p.optInt("source_id", 0));
                    s.put(req, "sourceSubId", p.optInt("source_sub_id", 0));
                    if (p.has("apply_msg")) s.put(req, "applyMsg", p.optString("apply_msg", ""));
                    if (p.has("token")) s.put(req, "token", p.optString("token", ""));
                    if (p.has("auth")) s.put(req, "auth", p.optString("auth", ""));
                    return s.call(s.svc("group"), JOIN_GROUP_CB, "reqToJoinGroup",
                            (svc2, cb) -> s.ref.call(svc2, "reqToJoinGroup", req, cb));
                });

        // getGroupInfoForJoinGroup(long groupCode, boolean, int src, IGroupInfoForJoinCallback)
        reg("group_join_info", NONE, false, "guild_id, src?",
                (s, p) -> {
                    final int src = p.optInt("src", 0);
                    return s.call(s.svc("group"), JOIN_INFO_CB, "getGroupInfoForJoinGroup",
                            (svc2, cb) -> s.ref.call(svc2, "getGroupInfoForJoinGroup",
                                    groupOf(p), p.optBoolean("need_auth", false), src, cb));
                });

        // getJoinGroupNoVerifyFlag(long groupCode, String uid, IOperateCallback)
        reg("group_join_noverify", NONE, false, "guild_id, user_id",
                (s, p) -> {
                    final String uid = String.valueOf(parseUin(p.optString("user_id", "")));
                    return s.call(s.svc("group"), OPERATE_CB, "getJoinGroupNoVerifyFlag",
                            (svc2, cb) -> s.ref.call(svc2, "getJoinGroupNoVerifyFlag", groupOf(p), uid, cb));
                });

        // publishGroupBulletin(long groupCode, String psKey, GroupBulletinPublishReq, IOperateCallback)
        // GroupBulletinPublishReq: text(String) pinned(int) oldFeedsId(String?) picInfo(GroupBulletinPicInfo?)
        // text 要先做 encodeURI（NapCat 同一条内核路径的注释：「text 是 content 内容 url 编码」），
        // 原文直接塞进去，群里看到的是被服务端解码坏的乱码。psKey 不给就向内核要一份 qun.qq.com 的。
        // 配图先 uploadGroupBulletinPic 换成 picInfo；image_path 由 Dispatcher 从 image 解析好。
        reg("group_bulletin_publish", new String[]{"publish_group_bulletin"}, true,
                "guild_id, text, pinned?, image?（本地路径、file:、data:、http(s) 或 internal:）",
                (s, p) -> {
                    final long group = groupOf(p);
                    final String text = p.optString("text", "").trim();
                    if (group == 0 || text.isEmpty()) {
                        throw new IllegalArgumentException("guild_id and text are required");
                    }
                    final String pskey = s.pskey(p, "qun.qq.com");
                    Object req = s.neu(NS + "GroupBulletinPublishReq");
                    s.put(req, "text", encodeUri(text));
                    s.put(req, "pinned", p.optBoolean("pinned", false) || p.optInt("pinned", 0) == 1 ? 1 : 0);
                    if (p.has("old_feeds_id")) s.put(req, "oldFeedsId", p.optString("old_feeds_id", ""));
                    final String image = p.optString("image_path", "");
                    if (!image.isEmpty()) {
                        Result pic = s.call(s.svc("group"), BULLETIN_PIC_CB, "uploadGroupBulletinPic",
                                (svc2, cb) -> s.ref.call(svc2, "uploadGroupBulletinPic", group, pskey, image, cb));
                        if (!pic.ok() || pic.payload == null) return pic;
                        s.put(req, "picInfo", pic.payload);
                    }
                    return s.call(s.svc("group"), OPERATE_CB, "publishGroupBulletin",
                            (svc2, cb) -> s.ref.call(svc2, "publishGroupBulletin", group, pskey, req, cb));
                });

        // deleteGroupBulletin(long groupCode, String psKey, String feedsId, IOperateCallback)
        reg("group_bulletin_delete", new String[]{"delete_group_bulletin"}, true,
                "guild_id, feeds_id",
                (s, p) -> {
                    final String pskey = s.pskey(p, "qun.qq.com");
                    return s.call(s.svc("group"), OPERATE_CB, "deleteGroupBulletin",
                            (svc2, cb) -> s.ref.call(svc2, "deleteGroupBulletin", groupOf(p),
                                    pskey, p.optString("feeds_id", ""), cb));
                });

        // getGroupBulletin(long, IOperateCallback) 的回调只有 (code, msg)，拿不到正文；
        // 真读走 getGroupBulletinList(groupCode, pskey, "", req, IOperateCallback)，
        // 列表内容从 IKernelGroupListener.onGetGroupBulletinListResult(groupCode, wording, result) 回来。
        reg("group_bulletin_get", new String[]{"get_group_bulletin"}, false,
                "guild_id, count?, pskey?",
                (s, p) -> s.readGroupBulletins(groupOf(p), p.optInt("count", 10)));

        // 同样只有 onResult ack，内容在 onGroupExtListUpdate。
        reg("group_ext_list", NONE, false, "force?",
                (s, p) -> s.readGroupExtList(p.optBoolean("force", true)));

        // 内容在 onGroupMemberLevelInfoChange(groupCode, GroupMemberLevelInfo)。
        reg("group_member_level", NONE, false, "guild_id",
                (s, p) -> s.readGroupMemberLevel(groupOf(p)));

        // getIdentityList(GetIdentityListReq, boolean, IGetIdentityListCallback)
        // GetIdentityListReq: groupCode(long) memberUin(long)
        reg("group_identity_list", NONE, false, "guild_id, user_id?",
                (s, p) -> {
                    Object req = s.neu(NS + "GetIdentityListReq");
                    s.put(req, "groupCode", groupOf(p));
                    s.put(req, "memberUin", parseUin(p.optString("user_id", "")));
                    return s.call(s.svc("group"), IDENTITY_LIST_CB, "getIdentityList",
                            (svc2, cb) -> s.ref.call(svc2, "getIdentityList", req, true, cb));
                });

        // getIdentityList 的整理版：群头衔（群主 300、管理员 301、专属头衔 302、群等级 315）、
        // 账号在本群的角色，以及当前戴着哪一枚。
        reg("title_list", new String[]{"group_titles", "identity_titles"}, false,
                "guild_id, user_id?（默认自己）",
                (s, p) -> s.titleList(p));

        // 戴/换/摘群头衔。三条路：
        //   1. 身份目录里已有的头衔（300/301/302/315/其他）→ setIdentityTitleInfo；
        //   2. 群主想要「群主/管理员」但目录里没有 → 0x8FC_2 写专属头衔（302）；
        //   3. role=off → 清专用头衔，回到本角色的默认身份头衔。
        // 300/301 只有真的群主/管理员才会出现在目录里；普通成员硬报会被服务器回
        // 20000 medal not available，所以先在本地判断，不把一次注定失败的写入算成故障。
        reg("title_wear", new String[]{"group_title_wear", "fake_title", "wear_title", "identity_title_wear", "群头衔"}, true,
                "guild_id, title_id?|role?（owner/admin/level/off）|name?, title?（≤6字，群主专属）, strategy?（auto|identity|special）, verify?, settle_ms?",
                (s, p) -> s.wearTitle(p));

        // getGroupMemberCardInfo(GroupMemberCardInfoReq, IGetGroupMemberCardInfoCallback)
        // GroupMemberCardInfoReq: groupCode(long) memberUin(long)
        reg("group_member_card", NONE, false, "guild_id, user_id",
                (s, p) -> {
                    Object req = s.neu(NS + "GroupMemberCardInfoReq");
                    s.put(req, "groupCode", groupOf(p));
                    s.put(req, "memberUin", parseUin(p.optString("user_id", "")));
                    return s.call(s.svc("group"), MEMBER_CARD_CB, "getGroupMemberCardInfo",
                            (svc2, cb) -> s.ref.call(svc2, "getGroupMemberCardInfo", req, cb));
                });

        // getGroupProfileCardInfo(GetGroupProfileCardInfoReq, IGetGroupProfileCardInfoCallback)
        // GetGroupProfileCardInfoReq: groupCode(long) fetchMode(enum GroupProfileCardFetchMode)
        //   needAuthSign(boolean) needFetchOld88d(boolean) src(int) subSrc(int) thirdFileFeatureFlag(int)
        reg("group_profile_card", NONE, false, "guild_id, src?, sub_src?",
                (s, p) -> {
                    Object req = s.neu(NS + "GetGroupProfileCardInfoReq");
                    s.put(req, "groupCode", groupOf(p));
                    s.put(req, "src", p.optInt("src", 0));
                    s.put(req, "subSrc", p.optInt("sub_src", 0));
                    Object mode = s.enumOf(NS + "GroupProfileCardFetchMode",
                            p.optString("fetch_mode", "KFROMCACHE"));
                    if (mode != null) s.put(req, "fetchMode", mode);
                    return s.call(s.svc("group"), GROUP_PROFILE_CARD_CB, "getGroupProfileCardInfo",
                            (svc2, cb) -> s.ref.call(svc2, "getGroupProfileCardInfo", req, cb));
                });

        // batchGetGroupFileCount(ArrayList<Long>, IBatchGroupFileCountCallback)
        reg("group_file_count", NONE, false, "guild_ids[]",
                (s, p) -> {
                    final ArrayList<Long> gids = p.has("guild_ids")
                            ? longs(p.optJSONArray("guild_ids"))
                            : new ArrayList<>(Collections.singletonList(groupOf(p)));
                    return s.call(s.svc("richmedia"), BATCH_FILE_COUNT_CB, "batchGetGroupFileCount",
                            (svc2, cb) -> s.ref.call(svc2, "batchGetGroupFileCount", gids, cb));
                });

        // createGroupFolder(long groupCode, String folderName, IGroupItemCallback)
        reg("group_file_folder_create", NONE, true, "guild_id, name",
                (s, p) -> s.call(s.svc("richmedia"), GROUP_ITEM_CB, "createGroupFolder",
                        (svc2, cb) -> s.ref.call(svc2, "createGroupFolder",
                                groupOf(p), p.optString("name", ""), cb)));

        // deleteGroupFolder(long groupCode, String folderId, IGroupFileCommonResultCallback)
        reg("group_file_folder_delete", NONE, true, "guild_id, folder_id",
                (s, p) -> s.call(s.svc("richmedia"), GROUP_FILE_RESULT_CB, "deleteGroupFolder",
                        (svc2, cb) -> s.ref.call(svc2, "deleteGroupFolder",
                                groupOf(p), p.optString("folder_id", ""), cb)));

        // renameGroupFolder(long groupCode, String folderId, String newName, IGroupItemCallback)
        reg("group_file_folder_rename", NONE, true, "guild_id, folder_id, name",
                (s, p) -> s.call(s.svc("richmedia"), GROUP_ITEM_CB, "renameGroupFolder",
                        (svc2, cb) -> s.ref.call(svc2, "renameGroupFolder", groupOf(p),
                                p.optString("folder_id", ""), p.optString("name", ""), cb)));

        // deleteGroupFile(long groupCode, ArrayList<Integer> busIds, ArrayList<String> files, cb)
        reg("group_file_delete", NONE, true, "guild_id, files[], bus_ids?",
                (s, p) -> {
                    final ArrayList<String> files = strings(p.optJSONArray("files"));
                    if (files.isEmpty() && p.has("file_id")) files.add(p.optString("file_id", ""));
                    if (files.isEmpty()) throw new IllegalArgumentException("missing files");
                    final ArrayList<Integer> bus;
                    if (p.has("bus_ids")) {
                        bus = ints(p.optJSONArray("bus_ids"));
                        if (bus.size() != files.size())
                            throw new IllegalArgumentException("bus_ids length must match files");
                    } else {
                        bus = new ArrayList<>(Collections.nCopies(files.size(),
                                Integer.valueOf(p.optInt("bus_id", 102))));
                    }
                    return s.call(s.svc("richmedia"), DELETE_GROUP_FILE_CB, "deleteGroupFile",
                            (svc2, cb) -> s.ref.call(svc2, "deleteGroupFile", groupOf(p), bus, files, cb));
                });

        // renameGroupFile(long groupCode, int busId, String fileId, String parentId, String newName, cb)
        reg("group_file_rename", NONE, true, "guild_id, file_id, name, parent_id?, bus_id?",
                (s, p) -> s.call(s.svc("richmedia"), RENAME_GROUP_FILE_CB, "renameGroupFile",
                        (svc2, cb) -> s.ref.call(svc2, "renameGroupFile", groupOf(p),
                                p.optInt("bus_id", 102), p.optString("file_id", ""),
                                p.optString("parent_id", ""), p.optString("name", ""), cb)));

        // moveGroupFile(long, ArrayList<Integer> busIds, ArrayList<String> files,
        //               String parentFolderId, String destFolderId, cb)
        reg("group_file_move", NONE, true, "guild_id, files[], dest_folder_id, parent_id?, bus_ids?",
                (s, p) -> {
                    final ArrayList<Integer> bus = p.has("bus_ids")
                            ? ints(p.optJSONArray("bus_ids"))
                            : new ArrayList<>(Collections.singletonList(p.optInt("bus_id", 102)));
                    final ArrayList<String> files = strings(p.optJSONArray("files"));
                    return s.call(s.svc("richmedia"), MOVE_GROUP_FILE_CB, "moveGroupFile",
                            (svc2, cb) -> s.ref.call(svc2, "moveGroupFile", groupOf(p), bus, files,
                                    p.optString("parent_id", ""), p.optString("dest_folder_id", ""), cb));
                });

        // transGroupFile(long groupCode, String fileId, ITransGroupFileCallback)
        reg("group_file_trans", NONE, true, "guild_id, file_id",
                (s, p) -> s.call(s.svc("richmedia"), TRANS_GROUP_FILE_CB, "transGroupFile",
                        (svc2, cb) -> s.ref.call(svc2, "transGroupFile",
                                groupOf(p), p.optString("file_id", ""), cb)));

        // 头衔/身份开关。内核写路径复用 QQClient 已核过的那两条。
        reg("identity_title_info", new String[]{"set_identity_title_info"}, true, "guild_id, show?",
                (s, p) -> s.opJson(s.qq.setIdentityTitleInfo(groupOf(p), p.optBoolean("show", true))));

        reg("identity_level_info", new String[]{"set_identity_level_info"}, true, "guild_id, show?",
                (s, p) -> s.opJson(s.qq.setGroupIdentityLevelInfo(groupOf(p), p.optBoolean("show", true))));

        // --- 群身份实验动作：普通成员能不能从别的入口把文字送到“头衔”位置 ---
        // 读群身份的完整管理设置（等级名、各展示开关）。
        reg("identity_manage", NONE, false, "guild_id",
                (s, p) -> {
                    Object req = s.neu(NS + "GIMGetManageSettingReq");
                    s.put(req, "groupCode", groupOf(p));
                    return s.call(s.svc("group"),
                            "com.tencent.qqnt.kernel.nativeinterface.IGetGroupIdentityManageSettingCallback",
                            "getGroupIdentityManageSetting",
                            (svc2, cb) -> s.ref.call(svc2, "getGroupIdentityManageSetting", req, cb));
                });

        // setGroupIdentityLevelInfo(GIMSetGroupLevelInfoReq, cb)
        // Req: {groupCode, levelFlag, levelNames: ArrayList<GIMLevelName>, levelNewFlag, useNewLevel}
        reg("identity_level_names", NONE, true, "guild_id, level_names[], level_flag?, level_new_flag?, use_new_level?",
                (s, p) -> {
                    Object req = s.neu(NS + "GIMSetGroupLevelInfoReq");
                    s.put(req, "groupCode", groupOf(p));
                    s.put(req, "levelFlag", p.optInt("level_flag", 1));
                    s.put(req, "levelNewFlag", p.optInt("level_new_flag", 1));
                    s.put(req, "useNewLevel", p.optInt("use_new_level", 0));
                    // levelNames 是 ArrayList<GIMLevelName>，不是字符串数组。之前直接塞
                    // ArrayList<String>，native 侧按对象字段取值时直接崩，所以“设等级名”
                    // 一直失败。这里按官方的 {level:int, name:string} 形状构造。
                    JSONArray names = p.optJSONArray("level_names");
                    ArrayList<Object> levelNames = new ArrayList<>();
                    if (names != null) {
                        for (int i = 0; i < names.length(); i++) {
                            Object item = names.opt(i);
                            Object ln = s.neu(NS + "GIMLevelName");
                            if (item instanceof JSONObject obj) {
                                s.put(ln, "level", obj.optInt("level", i + 1));
                                s.put(ln, "name", obj.optString("name", ""));
                            } else {
                                s.put(ln, "level", i + 1);
                                s.put(ln, "name", item == null ? "" : String.valueOf(item));
                            }
                            levelNames.add(ln);
                        }
                    }
                    s.put(req, "levelNames", levelNames);
                    return s.call(s.svc("group"),
                            "com.tencent.qqnt.kernel.nativeinterface.ISetGroupIdentityLevelInfoCallback",
                            "setGroupIdentityLevelInfo",
                            (svc2, cb) -> s.ref.call(svc2, "setGroupIdentityLevelInfo", req, cb));
                });


        // ------------------------------------------------------- 资料与好友

        // getUserDetailInfo(String uid, IOperateCallback) —— 回调只有 code/msg。
        reg("user_detail", NONE, false, "user_id",
                (s, p) -> {
                    final String uid = s.uidForUin(p.optString("user_id", ""));
                    return s.call(s.svc("profile"), OPERATE_CB, "getUserDetailInfo",
                            (svc2, cb) -> s.ref.call(svc2, "getUserDetailInfo", uid, cb));
                });

        // getUserDetailInfoByUin(long uin, IDetailInfoByUinCallback)
        reg("user_detail_by_uin", NONE, false, "user_id",
                (s, p) -> {
                    final long uin = parseUin(p.optString("user_id", ""));
                    return s.call(s.svc("profile"), DETAIL_BY_UIN_CB, "getUserDetailInfoByUin",
                            (svc2, cb) -> s.ref.call(svc2, "getUserDetailInfoByUin", uin, cb));
                });

        // getUserSimpleInfo(boolean, ArrayList<String> uids, IOperateCallback)
        reg("user_simple_info", NONE, false, "user_ids[]",
                (s, p) -> {
                    final ArrayList<String> uids = new ArrayList<>();
                    JSONArray a = p.optJSONArray("user_ids");
                    if (a == null && p.has("user_id")) a = new JSONArray().put(p.opt("user_id"));
                    for (int i = 0; a != null && i < a.length(); i++) uids.add(s.uidForUin(a.optString(i, "")));
                    return s.call(s.svc("profile"), OPERATE_CB, "getUserSimpleInfo",
                            (svc2, cb) -> s.ref.call(svc2, "getUserSimpleInfo", true, uids, cb));
                });

        // setLongNick(String, IOperateCallback)
        reg("long_nick", new String[]{"set_long_nick", "signature"}, true, "long_nick|text",
                (s, p) -> s.call(s.svc("profile"), OPERATE_CB, "setLongNick",
                        (svc2, cb) -> s.ref.call(svc2, "setLongNick",
                                p.optString("long_nick", p.optString("text", p.optString("signature", ""))), cb)));

        // setNickName(String, IOperateCallback) —— QQ 昵称（账号级，不是群名片）。
        reg("nick", new String[]{"set_nick", "nick_name"}, true, "nick",
                (s, p) -> s.call(s.svc("profile"), OPERATE_CB, "setNickName",
                        (svc2, cb) -> s.ref.call(svc2, "setNickName",
                                p.optString("nick", p.optString("nickname", "")), cb)));

        // setHeader(String path, IOperateCallback) —— QQ 头像，内核只收本地文件路径，
        // 链接与 data: 由 Media.resolve 先落盘。
        reg("avatar", new String[]{"set_avatar"}, true, "image（本地路径、http(s)、data:）",
                (s, p) -> {
                    File image = Media.resolve(p.optString("image", p.optString("url", "")), "");
                    if (image == null || !image.isFile())
                        throw new IllegalArgumentException("cannot resolve avatar image");
                    return s.call(s.svc("profile"), OPERATE_CB, "setHeader",
                            (svc2, cb) -> s.ref.call(svc2, "setHeader", image.getAbsolutePath(), cb));
                });

        // getPskey(ArrayList<String> domains, boolean force, IGetPskeyCallback)
        //   -> onFetchPskey(code, msg, HashMap<domain, pskey>)
        // QZone 等网页业务靠它拿空间域的 p_skey；空结果再强制刷一次。
        reg("pskey", NONE, false, "domains[]（默认 qzone.qq.com）",
                (s, p) -> {
                    ArrayList<String> domains = strings(p.optJSONArray("domains"));
                    if (domains.isEmpty()) domains.add("qzone.qq.com");
                    Map<?, ?> map = s.fetchPskeyMap(domains);
                    JSONObject out = new JSONObject();
                    for (Map.Entry<?, ?> e : map.entrySet())
                        out.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                    return out;
                });

        // QZone 动态（说说）：H5 CGI + 空间域 p_skey，见 Qzone。
        reg("feed_publish", new String[]{"publish_feed", "qzone_publish"}, true,
                "text, auto_sig?, to_sign?, qzonetoken?",
                (s, p) -> Qzone.publish(s.qq.selfUin(), s.pskey(p, "qzone.qq.com"), p));

        // 群文件按名搜索。真正的搜索接口是 searchGroupFile(keywords, SearchGroupFileParams,
        // IOperateCallback)：它返回一个 reqId，结果从 IKernelMsgListener.onSearchGroupFileInfoUpdate
        // 回来；onResult 只是 ack。过去用 searchGroupFileByWord 并等它自己的回调，空词时内核
        // 根本不回调，调用方只能等满 15 秒。
        reg("group_file_search", NONE, false, "guild_id, word, count?（≤100）",
                (s, p) -> s.searchGroupFiles(groupOf(p), p.optString("word", ""),
                        p.optInt("count", 20)));

        // getGroupFileInfo(groupCode, fileId, IGroupFileInfoCallback) —— 单个群文件的
        // 详情（含已下载的本地路径）。
        reg("group_file_get", NONE, false, "guild_id, file_id",
                (s, p) -> {
                    // The cached root listing answers almost instantly and carries the same
                    // GroupFileInfo fields on 9.5.0, where getGroupFileInfo can stay silent.
                    JSONObject item = s.findGroupFileInListing(groupOf(p), p.optString("file_id", ""));
                    if (item != null) return new JSONObject().put("ok", true).put("code", 0).put("msg", "")
                            .put("data", new JSONObject().put("fileInfo", item));
                    return s.call(s.svc("richmedia"), GROUP_FILE_INFO_CB, "getGroupFileInfo",
                            (svc2, cb) -> s.ref.call(svc2, "getGroupFileInfo", groupOf(p),
                                    p.optString("file_id", ""), cb));
                });

        // 群文件列表：内核 getGroupFileList，结果从 onGroupFileInfoUpdate 按请求号取回；
        // 翻页循环在 listGroupFiles 里。
        reg("group_file_list", new String[]{"group_files"}, false,
                "guild_id, folder_id?（根目录 /）, start_index?, limit?（≤200）",
                (s, p) -> s.listGroupFiles(groupOf(p), p.optString("folder_id", ""),
                        p.optInt("start_index", 0), p.optInt("limit", 50)));

        // 群文件下载：先走 onlyDownloadFile(Contact, fileId, ArrayList<DownloadGroupFileParams>)，
        // 完成通知按 fileId/文件名/路径尾段对回并给出真实落盘路径；等不到或路径无效时再退
        // transGroupFile 与群文件列表 localPath，最后按文件名在 QQfile_recv 里找最新文件。
        reg("group_file_download", NONE, true,
                "guild_id, file_id, file_name?, file_model_id?, file_size?",
                (s, p) -> {
                    long g = groupOf(p);
                    String fileId = p.optString("file_id", "");
                    if (g == 0 || fileId.isEmpty())
                        throw new IllegalArgumentException("missing guild_id/file_id");
                    final long[] meta = {p.optLong("file_model_id", 0), p.optLong("file_size", 0)};
                    final String[] name = {p.optString("file_name", "")};
                    if (meta[0] == 0 || meta[1] == 0 || name[0].isEmpty()) {
                        JSONObject item = s.findGroupFileInListing(g, fileId);
                        if (item != null) {
                            if (meta[0] == 0) meta[0] = item.optLong("fileModelId", 0);
                            if (meta[1] == 0) meta[1] = item.optLong("fileSize", 0);
                            if (name[0].isEmpty()) name[0] = item.optString("fileName", "");
                        }
                    }
                    long startedMs = System.currentTimeMillis();
                    int code = -1;
                    String message = "";
                    String path = "";
                    QQClient.TransWait wait = s.qq.newTransWait(fileId, name[0]);
                    try {
                        Object contact = s.contactOf(p);
                        Object params = s.ref.neu(NS + "DownloadGroupFileParams");
                        s.ref.put(params, "fileId", fileId);
                        s.ref.put(params, "fileModelId", meta[0]);
                        s.ref.put(params, "fileName", name[0]);
                        s.ref.put(params, "fileSize", meta[1]);
                        ArrayList<Object> one = new ArrayList<>();
                        one.add(params);
                        Object media = s.svc("richmedia");
                        s.onMain(() -> {
                            try {
                                s.ref.call(media, "onlyDownloadFile", contact, fileId, one);
                            } catch (Throwable t) {
                                L.e("ExtraSvc group_file_download", t);
                                wait.errorMessage = String.valueOf(t.getMessage() == null ? t : t.getMessage());
                                wait.errorCode = -1;
                                wait.latch.countDown();
                            }
                        });
                        boolean arrived = wait.latch.await(8, TimeUnit.SECONDS);
                        if (arrived) {
                            path = wait.path == null ? "" : wait.path;
                            if (wait.errorCode != 0) {
                                code = (int) wait.errorCode;
                                message = wait.errorMessage == null ? "" : wait.errorMessage;
                            } else {
                                code = 0;
                                message = "";
                            }
                        }
                        if (!path.isEmpty() && !(new File(path).isFile() && new File(path).length() > 0)) path = "";
                        if (path.isEmpty()) {
                            String resolved = s.resolveGroupFilePath(name[0], fileId, startedMs);
                            if (!resolved.isEmpty()) {
                                path = resolved;
                                code = 0;
                                message = "";
                            }
                        }
                        if (path.isEmpty()) {
                            Result trans = s.call(media, TRANS_GROUP_FILE_CB, "transGroupFile",
                                    (svc2, cb) -> s.ref.call(svc2, "transGroupFile", g, fileId, cb), 25_000L);
                            if (trans.ok() && trans.payload != null) {
                                Object result = s.ref.getOrNull(trans.payload, "result");
                                int ret = result == null ? 0 : Ref.asInt(s.ref.getOrNull(result, "retCode"));
                                String retMsg = result == null ? "" : Ref.asStr(s.ref.getOrNull(result, "retMsg"));
                                String saved = Ref.asStr(s.ref.getOrNull(trans.payload, "saveFilePath"));
                                if (ret == 0) {
                                    code = 0;
                                    message = "";
                                    File direct = saved.isEmpty() ? null : new File(saved);
                                    if (direct != null && direct.isFile() && direct.length() > 0) {
                                        path = direct.getAbsolutePath();
                                    } else {
                                        String resolved = s.resolveGroupFilePath(name[0], fileId, startedMs);
                                        if (!resolved.isEmpty()) path = resolved;
                                    }
                                } else {
                                    code = ret;
                                    message = retMsg.isEmpty() ? "transGroupFile retCode=" + ret : retMsg;
                                }
                            } else if (code == 0) {
                                code = trans.code;
                                message = trans.msg == null ? "" : trans.msg;
                            }
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        code = -1;
                        message = "interrupted";
                    } finally {
                        s.qq.forgetTransWait(fileId);
                    }
                    JSONObject out = new JSONObject();
                    boolean ok = code == 0 && !path.isEmpty();
                    if (!ok && (message == null || message.isEmpty())) {
                        message = code == 0 ? "download path not found" : "download failed (code=" + code + ")";
                    }
                    out.put("ok", ok)
                            .put("code", code)
                            .put("msg", message == null ? "" : message)
                            .put("file_id", fileId).put("file_name", name[0])
                            .put("file_size", meta[1]).put("path", path);
                    return out;
                });

        // 群文件上传：走 MsgService.sendMsg 携带 FileElement（fileBizId=102）。
        // onlyUploadFile 在 9.5+ 只触发上传通知但不会把文件提交进群目录；sendMsg 这条路会在
        // 上传完成后把条目写进群根目录，随后用群文件列表按名字确认。
        reg("group_file_upload", NONE, true, "guild_id, path（本地路径/http(s)/data:）, name?",
                (s, p) -> {
                    long g = groupOf(p);
                    if (g == 0) throw new IllegalArgumentException("missing guild_id");
                    File local = Media.resolve(p.optString("path", p.optString("file", "")), "");
                    if (local == null || !local.isFile())
                        throw new IllegalArgumentException("cannot resolve upload file");
                    String name = p.optString("name", local.getName());
                    File staged = Media.stageForUpload(local);
                    if (staged == null) throw new IllegalArgumentException("cannot read upload file: "
                            + local.getAbsolutePath() + " (QQ process has no storage access; upload via upload.create)");
                    local = staged;
                    Object elem = Media.buildGroupFileElement(s.ref, s.qq.getMsgService(), local, name);
                    if (elem == null) throw new IllegalStateException("cannot build group file element");
                    long startedSec = System.currentTimeMillis() / 1000L;
                    List<Object> one = new ArrayList<>();
                    one.add(elem);
                    QQClient.SendResult sent = s.qq.sendMsg(QQClient.CT_GROUP, String.valueOf(g), one,
                            s.qq::rememberEcho, 60_000L);
                    if (sent.code != 0) {
                        throw new IllegalStateException("group_file_upload sendMsg failed (code="
                                + sent.code + "): " + sent.msg);
                    }
                    JSONObject listed = null;
                    for (int attempt = 0; attempt < 3 && listed == null; attempt++) {
                        if (attempt > 0) {
                            try { Thread.sleep(400L * attempt); }
                            catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                        try { listed = s.findGroupFileByName(g, name, startedSec); }
                        catch (Throwable ignore) {}
                    }
                    JSONObject out = new JSONObject()
                            .put("ok", true).put("code", 0).put("msg", "")
                            .put("file_id", listed == null ? "" : listed.optString("fileId", ""))
                            .put("file_name", name)
                            .put("file_size", local.length())
                            .put("local_path", local.getAbsolutePath())
                            .put("message_id", String.valueOf(sent.msgId));
                    if (listed == null) out.put("assumed", true);
                    else if (!listed.optString("localPath", "").isEmpty())
                        out.put("path", listed.optString("localPath", ""));
                    return out;
                });

        // getBuddyRemark(ArrayList<String> uids) —— 同步读，回 HashMap<String,String>
        reg("friend_remark_get", NONE, false, "user_ids[]",
                (s, p) -> {
                    ArrayList<String> uids = new ArrayList<>();
                    JSONArray a = p.optJSONArray("user_ids");
                    if (a == null && p.has("user_id")) a = new JSONArray().put(p.opt("user_id"));
                    for (int i = 0; a != null && i < a.length(); i++) uids.add(s.uidForUin(a.optString(i, "")));
                    Object map = s.ref.call(s.svc("buddy"), "getBuddyRemark", uids);
                    return new JSONObject().put("ok", true)
                            .put("remark", s.mapJson(map));
                });

        // setBuddyRemark(RemarkParams, IOperateCallback)
        // RemarkParams: uid(String) remark(String) signInfo(RemarkSignExtInfo)
        reg("friend_remark_set", new String[]{"set_friend_remark"}, true, "user_id, remark",
                (s, p) -> {
                    Object req = s.neu(NS + "RemarkParams");
                    s.put(req, "uid", s.uidForUin(p.optString("user_id", "")));
                    s.put(req, "remark", p.optString("remark", ""));
                    return s.call(s.svc("buddy"), OPERATE_CB, "setBuddyRemark",
                            (svc2, cb) -> s.ref.call(svc2, "setBuddyRemark", req, cb));
                });

        reg("friend_category_add", NONE, true, "name",
                (s, p) -> s.call(s.svc("buddy"), OPERATE_CB, "addCategory",
                        (svc2, cb) -> s.ref.call(svc2, "addCategory", p.optString("name", ""), cb)));

        reg("friend_category_delete", NONE, true, "category_id",
                (s, p) -> s.call(s.svc("buddy"), OPERATE_CB, "delCategory",
                        (svc2, cb) -> s.ref.call(svc2, "delCategory", p.optInt("category_id", 0), cb)));

        reg("friend_category_rename", NONE, true, "category_id, name",
                (s, p) -> s.call(s.svc("buddy"), OPERATE_CB, "renameCategory",
                        (svc2, cb) -> s.ref.call(svc2, "renameCategory",
                                p.optInt("category_id", 0), p.optString("name", ""), cb)));

        reg("friend_category_set", NONE, true, "user_id, category_id",
                (s, p) -> {
                    final String uid = s.uidForUin(p.optString("user_id", ""));
                    final int id = p.optInt("category_id", 0);
                    return s.call(s.svc("buddy"), OPERATE_CB, "setBuddyCategory",
                            (svc2, cb) -> s.ref.call(svc2, "setBuddyCategory", uid, id, cb));
                });

        reg("friend_category_set_batch", NONE, true, "user_ids[], category_id",
                (s, p) -> {
                    final ArrayList<String> uids = new ArrayList<>();
                    JSONArray a = p.optJSONArray("user_ids");
                    for (int i = 0; a != null && i < a.length(); i++) uids.add(s.uidForUin(a.optString(i, "")));
                    final int id = p.optInt("category_id", 0);
                    return s.call(s.svc("buddy"), OPERATE_CB, "setBatchBuddyCategory",
                            (svc2, cb) -> s.ref.call(svc2, "setBatchBuddyCategory", uids, id, cb));
                });

        // reqToAddFriends(ReqToFriend, IOperateCallback)
        // ReqToFriend: buddyUin(long) buddyUid(String) phoneNumber(String) addFriendSetting(int)
        //   answer(String) remark(String) defaultCatgory(Integer) verifyInfo(String)
        //   securityVerify(Verify) sourceID(int) sourceSubID(int)
        reg("friend_add", new String[]{"add_friend"}, true,
                "user_id, remark?, verify_info?, answer?, source_id?",
                (s, p) -> {
                    Object req = s.neu(NS + "ReqToFriend");
                    final long uin = parseUin(p.optString("user_id", ""));
                    s.put(req, "buddyUin", uin);
                    s.put(req, "buddyUid", s.uidForUin(p.optString("user_id", "")));
                    s.put(req, "addFriendSetting", p.optInt("add_friend_setting", 0));
                    s.put(req, "remark", p.optString("remark", ""));
                    s.put(req, "verifyInfo", p.optString("verify_info", ""));
                    s.put(req, "answer", p.optString("answer", ""));
                    s.put(req, "sourceID", p.optInt("source_id", 3999));
                    s.put(req, "sourceSubID", p.optInt("source_sub_id", 0));
                    Result r = s.call(s.svc("buddy"), OPERATE_CB, "reqToAddFriends",
                            (svc2, cb) -> s.ref.call(svc2, "reqToAddFriends", req, cb));
                    s.qq.invalidateFriendCache();
                    return r;
                });

        // ------------------------------------------------- 在线文件与临时会话

        // getOnlineFileMsgs(Contact, IMsgOperateCallback) / getAllOnlineFileMsgs(IMsgOperateCallback)
        reg("online_file_list", NONE, false, "channel_id?",
                (s, p) -> {
                    if (!p.has("channel_id") && !p.has("guild_id") && !p.has("user_id")) {
                        return s.call(s.svc("msg"), MSG_OPERATE_CB, "getAllOnlineFileMsgs",
                                (svc2, cb) -> s.ref.call(svc2, "getAllOnlineFileMsgs", cb));
                    }
                    return s.call(s.svc("msg"), MSG_OPERATE_CB, "getOnlineFileMsgs",
                            (svc2, cb) -> s.ref.call(svc2, "getOnlineFileMsgs", s.contactOf(p), cb));
                });

        // refuseReceiveOnlineFileMsg(Contact, long msgSeq, IOperateCallback)
        reg("online_file_refuse", NONE, true, "channel_id, message_seq",
                (s, p) -> s.call(s.svc("msg"), OPERATE_CB, "refuseReceiveOnlineFileMsg",
                        (svc2, cb) -> s.ref.call(svc2, "refuseReceiveOnlineFileMsg",
                                s.contactOf(p), p.optLong("message_seq", 0), cb)));

        // getTempChatInfo(int chatType, String uid, IGetTempChatInfoCallback)
        reg("temp_chat_info", NONE, false, "guild_id?|user_id, chat_type?",
                (s, p) -> {
                    final long g = groupOf(p);
                    final int chatType = p.optInt("chat_type", g != 0 ? QQClient.CT_GROUP : QQClient.CT_C2C);
                    final String peer = g != 0
                            ? String.valueOf(g)
                            : s.uidForUin(p.optString("user_id", ""));
                    return s.call(s.svc("msg"), TEMP_CHAT_CB, "getTempChatInfo",
                            (svc2, cb) -> s.ref.call(svc2, "getTempChatInfo", chatType, peer, cb));
                });
        // ------------------------------------------------------- 账号资料（0.53.0）

        // 一次改几项账号资料：setNickName / setLongNick / setGander(int) / setBirthday(y, m, d)。
        // 每项各自一次内核调用，回执逐项列出；只带了的才改。性别 1 男、2 女（ProfileDetailInfo.sex 同口径）。
        reg("profile_set", new String[]{"set_qq_profile", "set_profile"}, true,
                "nick?, long_nick?, gender?（male/female 或 1/2）, birthday?（YYYY-MM-DD）",
                (s, p) -> {
                    JSONObject results = new JSONObject();
                    boolean all = true;
                    Object svc = s.svc("profile");
                    if (p.has("nick") || p.has("nickname")) {
                        String nick = p.optString("nick", p.optString("nickname", ""));
                        Result r = s.call(svc, OPERATE_CB, "setNickName",
                                (svc2, cb) -> s.ref.call(svc2, "setNickName", nick, cb));
                        results.put("nick", resultJson(r));
                        all &= r.ok();
                    }
                    if (p.has("long_nick") || p.has("signature")) {
                        String text = p.optString("long_nick", p.optString("signature", ""));
                        Result r = s.call(svc, OPERATE_CB, "setLongNick",
                                (svc2, cb) -> s.ref.call(svc2, "setLongNick", text, cb));
                        results.put("long_nick", resultJson(r));
                        all &= r.ok();
                    }
                    if (p.has("gender") || p.has("sex")) {
                        final int gender = genderCode(p.opt(p.has("gender") ? "gender" : "sex"));
                        Result r = s.call(svc, OPERATE_CB, "setGander",
                                (svc2, cb) -> s.ref.call(svc2, "setGander", gender, cb));
                        results.put("gender", resultJson(r));
                        all &= r.ok();
                    }
                    if (p.has("birthday")) {
                        final int[] ymd = birthday(p.optString("birthday", ""));
                        Result r = s.call(svc, OPERATE_CB, "setBirthday",
                                (svc2, cb) -> s.ref.call(svc2, "setBirthday", ymd[0], ymd[1], ymd[2], cb));
                        results.put("birthday", resultJson(r));
                        all &= r.ok();
                    }
                    if (results.length() == 0)
                        throw new IllegalArgumentException("nothing to set: nick / long_nick / gender / birthday");
                    return new JSONObject().put("ok", all).put("results", results);
                });

        // IKernelMsgService.setStatus(StatusReq{status, extStatus, batteryStatus, customStatus}, IOperateCallback)
        // 状态码同 NapCat set_online_status：10 在线、30 离开、40 隐身、50 忙碌、60 Q我吧、70 请勿打扰；
        // ext_status 是「听歌中」这类扩展状态，平常为 0。
        reg("online_status", new String[]{"set_online_status"}, true,
                "status（online/away/invisible/busy/qme/dnd 或数字）, ext_status?, battery?",
                (s, p) -> {
                    final int status = onlineStatus(p.opt("status"));
                    Object req = s.neu(NS + "StatusReq");
                    s.put(req, "status", status);
                    s.put(req, "extStatus", p.optInt("ext_status", 0));
                    s.put(req, "batteryStatus", p.optInt("battery", 0));
                    Object custom = s.neu(NS + "CustomStatus");
                    if (custom != null) {
                        s.put(custom, "faceId", 0L);
                        s.put(custom, "faceType", 0L);
                        s.put(custom, "wording", "");
                        s.put(req, "customStatus", custom);
                    }
                    return s.call(s.svc("msg"), OPERATE_CB, "setStatus",
                            (svc2, cb) -> s.ref.call(svc2, "setStatus", req, cb));
                });

        // 资料卡点赞：手机 QQ 走老式 WUP「VisitorSvc.ReqFavorite」（桌面端的 0x7E5_104 在手机 appid
        // 上一律回 oidb=319）。0.23 以前借 QQ 自己的 ToServiceMsg 发、靠 Java 钩子收回包；现在由
        // 本端拼 JCE，经 PacketSvc 的裸 SSO 通道发出、回包从同一条通道取回，不再需要钩子。
        // 字段见 reference/PACKETS.md：ReqFavorite{0 ReqHead, 1 目标, 2 cOpType, 3 来源 66=资料卡, 4 次数}。
        reg("like", new String[]{"send_like", "profile_like"}, true,
                "user_id, times?（1–20，每天上限由 QQ 决定）",
                (s, p) -> {
                    long target = parseUin(p.optString("user_id", ""));
                    if (target == 0) throw new IllegalArgumentException("missing user_id");
                    int times = Math.max(1, Math.min(20, p.optInt("times", p.optInt("count", 1))));
                    PacketSvc packets = s.qq.packets();
                    if (packets == null || !packets.isReady())
                        throw new IllegalStateException("like: raw SSO channel not ready");
                    int seq = LIKE_SEQ.incrementAndGet();
                    Jce.Writer head = Jce.w()
                            .num(0, parseUin(s.qq.selfUin()))
                            .num(1, 1)
                            .num(2, seq)
                            .num(3, 1)
                            .num(4, 0)
                            .bytes(5, LIKE_COOKIE);
                    Jce.Writer body = Jce.w()
                            .struct(0, head)
                            .num(1, target)
                            .num(2, 0)
                            .num(3, p.optInt("source", 66))
                            .num(4, times);
                    byte[] pkt = Jce.uniPacket(seq, "VisitorSvc", "ReqFavorite", "ReqFavorite", body);
                    PacketSvc.Result r = packets.sendSso("VisitorSvc.ReqFavorite", pkt);
                    if (r.timedOut || r.ssoRetCode != 0)
                        throw new IllegalStateException("like: " + r.describe());
                    Map<Integer, Object> resp;
                    try {
                        resp = Jce.uniResponse(r.body, "RespFavorite");
                    } catch (Throwable decodeFailure) {
                        throw new IllegalStateException("like: WUP decode failed (" + decodeFailure.getMessage()
                                + ") bodyLen=" + r.body.length + " hex=" + hexHead(r.body, 96)
                                + " packetLen=" + r.packet.length + " hex=" + hexHead(r.packet, 96));
                    }
                    Object rh = resp.get(0);
                    long code = -1;
                    String reason = "";
                    if (rh instanceof Map<?, ?> h) {
                        Object c = h.get(3);
                        code = c instanceof Long l ? l : -1;
                        Object m = h.get(4);
                        reason = m instanceof String str ? str : "";
                    }
                    JSONObject out = new JSONObject().put("ok", code == 0).put("code", code)
                            .put("user_id", String.valueOf(target)).put("times", times);
                    // 失败回 ok:false + msg，由 Dispatcher 统一转成错误体：10003 对方设置了不许赞、54 不能赞自己。
                    out.put("msg", reason.isEmpty() ? (code == 0 ? "ok" : "code " + code) : reason);
                    return out;
                });

        // 拉黑 / 解除拉黑：IKernelBuddyService.setBlock(String uid, boolean, IOperateCallback)
        reg("friend_block", new String[]{"block_user", "set_block"}, true, "user_id, block?（默认 true）",
                (s, p) -> {
                    final String uid = s.uidForUin(p.optString("user_id", ""));
                    final boolean block = p.optBoolean("block", true);
                    return s.call(s.svc("buddy"), OPERATE_CB, "setBlock",
                            (svc2, cb) -> s.ref.call(svc2, "setBlock", uid, block, cb));
                });

        // 会话置顶：群走 IKernelGroupService.setTop(long, boolean)，私聊走 IKernelBuddyService.setTop(uid, boolean)。
        reg("session_top", new String[]{"pin", "set_top"}, true, "channel_id|guild_id|user_id, top?（默认 true）",
                (s, p) -> {
                    final boolean top = p.optBoolean("top", p.optBoolean("pin", true));
                    final long g = groupOf(p);
                    if (g != 0) {
                        return s.call(s.svc("group"), OPERATE_CB, "setTop",
                                (svc2, cb) -> s.ref.call(svc2, "setTop", g, top, cb));
                    }
                    String ch = p.optString("channel_id", "");
                    String user = !ch.isEmpty() && Codec.isPrivateChannel(ch)
                            ? String.valueOf(Codec.channelPeer(ch)) : p.optString("user_id", "");
                    if (parseUin(user) == 0) throw new IllegalArgumentException("missing channel_id");
                    final String uid = s.uidForUin(user);
                    return s.call(s.svc("buddy"), OPERATE_CB, "setTop",
                            (svc2, cb) -> s.ref.call(svc2, "setTop", uid, top, cb));
                });

        // 资料详情，整理成固定字段：getUserDetailInfoByUin → ProfileDetailInfo。
        reg("user_info", new String[]{"user_profile", "get_stranger_info"}, false, "user_id",
                (s, p) -> {
                    final long uin = parseUin(p.optString("user_id", p.optString("uin", "")));
                    if (uin == 0) throw new IllegalArgumentException("missing user_id");
                    Result r = s.call(s.svc("profile"), DETAIL_BY_UIN_CB, "getUserDetailInfoByUin",
                            (svc2, cb) -> s.ref.call(svc2, "getUserDetailInfoByUin", uin, cb));
                    if (!r.ok() || r.payload == null)
                        throw new IllegalStateException("user_info: " + r.describe());
                    return s.profileJson(r.payload, uin);
                });

        // ------------------------------------------------------- 群管理（0.53.0）

        // 群详情，整理成固定字段。batchQueryCachedGroupDetailInfo 只读内核缓存、回调里直接是
        // ArrayList<GroupDetailInfo>；缓存里没有（或要新的）时先 getGroupDetailInfo 拉一次——它的
        // IOperateCallback 不带值，只负责把缓存喂上（0.23.3 真机核过的两步）。
        reg("group_detail", new String[]{"group_info_ex", "get_group_info_ex"}, false,
                "guild_id, refresh?, raw?",
                (s, p) -> {
                    long g = groupOf(p);
                    if (g == 0) throw new IllegalArgumentException("missing guild_id");
                    Object info = p.optBoolean("refresh", false) ? null : s.cachedGroupDetail(g);
                    if (info == null) {
                        s.call(s.svc("group"), OPERATE_CB, "getGroupDetailInfo",
                                (svc2, cb) -> s.ref.call(svc2, "getGroupDetailInfo", g,
                                        s.groupInfoSource("KDATACARD"), cb));
                        info = s.cachedGroupDetail(g);
                    }
                    if (info == null) throw new IllegalStateException("group_detail: no detail for " + g);
                    JSONObject out = s.groupDetailJson(info);
                    if (p.optBoolean("raw", false)) out.put("raw", Json.reflect(info));
                    return out;
                });

        // 群设置：modifyGroupDetailInfoV2(GroupModifyInfoReq, serviceType=0, IOperateCallback)，
        // 只把带了的那几项写进 filter（=1），其余不动——写法照 QQ 自己的 TroopOperationRepo：
        // 加群方式 addOption（为 1 时 QQ 顺手把 allowMemberInvite 也置 1）、问题与答案成对写、
        // 搜索两枚旗子成对写。什么都不带就读当前值（同 group_detail 的 settings 段）。
        reg("group_settings", new String[]{"group_setting", "set_group_option"}, true,
                "guild_id, join?（any/verify/deny/question_review/question_answer 或 1–5）, question?, answer?, "
                        + "allow_invite?, searchable?（或 search_by_name?/search_by_code?）, msg_limit?, intro?",
                (s, p) -> {
                    final long g = groupOf(p);
                    if (g == 0) throw new IllegalArgumentException("missing guild_id");
                    Object req = s.neu(NS + "GroupModifyInfoReq");
                    s.put(req, "groupCode", g);
                    Object filter = s.ref.get(req, "filter");
                    Object info = s.ref.get(req, "modifyInfo");
                    if (filter == null || info == null)
                        throw new IllegalStateException("GroupModifyInfoReq fields unavailable");
                    JSONArray changed = new JSONArray();
                    if (p.has("join") || p.has("add_option")) {
                        int opt = joinOption(p.opt(p.has("join") ? "join" : "add_option"));
                        s.put(filter, "addOption", 1);
                        s.put(info, "addOption", opt);
                        if (opt == 1) { s.put(filter, "allowMemberInvite", 1); s.put(info, "allowMemberInvite", 1); }
                        changed.put("join");
                    }
                    if (p.has("question") || p.has("answer")) {
                        s.put(filter, "groupQuestion", 1);
                        s.put(filter, "groupAnswer", 1);
                        s.put(info, "groupQuestion", p.optString("question", ""));
                        s.put(info, "groupAnswer", p.optString("answer", ""));
                        changed.put("question");
                    }
                    if (p.has("allow_invite")) {
                        s.put(filter, "allowMemberInvite", 1);
                        s.put(info, "allowMemberInvite", p.optBoolean("allow_invite") ? 1 : 0);
                        changed.put("allow_invite");
                    }
                    if (p.has("searchable") || p.has("search_by_name") || p.has("search_by_code")) {
                        boolean both = p.optBoolean("searchable", true);
                        boolean byName = p.optBoolean("search_by_name", both);
                        boolean byCode = p.optBoolean("search_by_code", both);
                        s.put(filter, "noFingerOpenFlag", 1);
                        s.put(filter, "noCodeFingerOpenFlag", 1);
                        s.put(info, "noFingerOpenFlag", byName ? 0 : 1);
                        s.put(info, "noCodeFingerOpenFlag", byCode ? 0 : 1);
                        changed.put("searchable");
                    }
                    if (p.has("msg_limit")) {
                        s.put(filter, "msgLimitFrequency", 1);
                        s.put(info, "msgLimitFrequency", Math.max(0, p.optInt("msg_limit", 0)));
                        changed.put("msg_limit");
                    }
                    if (p.has("intro")) {
                        s.put(filter, "fingerMemo", 1);
                        s.put(info, "fingerMemo", p.optString("intro", ""));
                        changed.put("intro");
                    }
                    if (changed.length() == 0) {
                        Object detail = s.cachedGroupDetail(g);
                        if (detail == null) {
                            s.call(s.svc("group"), OPERATE_CB, "getGroupDetailInfo",
                                    (svc2, cb) -> s.ref.call(svc2, "getGroupDetailInfo", g,
                                            s.groupInfoSource("KDATACARD"), cb));
                            detail = s.cachedGroupDetail(g);
                        }
                        if (detail == null) throw new IllegalStateException("group_settings: no detail for " + g);
                        return s.groupDetailJson(detail).optJSONObject("settings");
                    }
                    s.put(req, "operatorUin", parseUin(s.qq.selfUin()));
                    Result r = s.call(s.svc("group"), OPERATE_CB, "modifyGroupDetailInfoV2",
                            (svc2, cb) -> s.ref.call(svc2, "modifyGroupDetailInfoV2", req, 0, cb));
                    return resultJson(r).put("changed", changed);
                });

        // 批量踢人：kickMember(long, ArrayList<uid>, boolean 拒绝再加, String 理由, IKickMemberOperateCallback)
        reg("group_kick", new String[]{"group_kick_members", "kick_members"}, true,
                "guild_id, user_ids[]（或 user_id）, permanent?（拒绝再次申请）, reason?",
                (s, p) -> {
                    final long g = groupOf(p);
                    if (g == 0) throw new IllegalArgumentException("missing guild_id");
                    final ArrayList<String> uids = s.memberUids(p);
                    final boolean reject = p.optBoolean("permanent", p.optBoolean("reject", false));
                    final String reason = p.optString("reason", "");
                    return s.call(s.svc("group"), QQClient.KICK_CB, "kickMember",
                            (svc2, cb) -> s.ref.call(svc2, "kickMember", g, uids, reject, reason, cb));
                });

        // 批量禁言：setMemberShutUp(long, ArrayList<GroupMemberShutUpInfo{uid, timeStamp=秒}>, IOperateCallback)
        reg("group_mute", new String[]{"group_ban_members", "mute_members"}, true,
                "guild_id, user_ids[]（或 user_id）, duration（毫秒，0 解除）",
                (s, p) -> {
                    final long g = groupOf(p);
                    if (g == 0) throw new IllegalArgumentException("missing guild_id");
                    long ms = Math.max(0, p.optLong("duration", 0));
                    final int seconds = (int) Math.min(30L * 24 * 3600, (ms + 999) / 1000);
                    final ArrayList<Object> list = new ArrayList<>();
                    for (String uid : s.memberUids(p)) {
                        Object info = s.neu(NS + "GroupMemberShutUpInfo");
                        s.put(info, "uid", uid);
                        s.put(info, "timeStamp", seconds);
                        list.add(info);
                    }
                    return s.call(s.svc("group"), OPERATE_CB, "setMemberShutUp",
                            (svc2, cb) -> s.ref.call(svc2, "setMemberShutUp", g, list, cb));
                });

        // 转让群：transferGroupV2(long, oldOwnerUid, newOwnerUid, ITransferGroupCallback)。只有群主能做。
        reg("group_transfer", new String[]{"transfer_group"}, true, "guild_id, user_id（新群主）",
                (s, p) -> {
                    final long g = groupOf(p);
                    if (g == 0) throw new IllegalArgumentException("missing guild_id");
                    if (parseUin(p.optString("user_id", "")) == 0) throw new IllegalArgumentException("missing user_id");
                    final String self = s.selfUid();
                    final String target = s.uidForUin(p.optString("user_id", ""));
                    Result r = s.call(s.svc("group"), TRANSFER_GROUP_CB, "transferGroupV2",
                            (svc2, cb) -> s.ref.call(svc2, "transferGroupV2", g, self, target, cb));
                    JSONObject out = resultJson(r);
                    if (r.payload != null) {
                        int result = Ref.asInt(s.ref.get(r.payload, "result"));
                        String err = Ref.asStr(s.ref.get(r.payload, "strErrorInfo"));
                        String prompt = Ref.asStr(s.ref.get(r.payload, "strClientPrompt"));
                        out.put("result", result);
                        if (err != null && !err.isEmpty()) out.put("error", err);
                        if (prompt != null && !prompt.isEmpty()) out.put("prompt", prompt);
                        if (result != 0) out.put("ok", false);
                    }
                    if (!out.optBoolean("ok")) out.put("msg", out.optString("error", out.optString("prompt", r.describe())));
                    return out;
                });

        // 解散群：destroyGroupV2(DestroyGroupReq{groupCode, needDeleteLocalMsg}, IOperateCallback)。
        // 不可撤销，要求 confirm 等于群号，免得一句手滑就解散了。
        reg("group_destroy", new String[]{"dismiss_group", "destroy_group"}, true,
                "guild_id, confirm（再写一遍群号）, delete_local_msg?",
                (s, p) -> {
                    final long g = groupOf(p);
                    if (g == 0) throw new IllegalArgumentException("missing guild_id");
                    if (parseUin(p.optString("confirm", "")) != g)
                        throw new IllegalArgumentException("group_destroy needs confirm = guild_id");
                    Object req = s.neu(NS + "DestroyGroupReq");
                    s.put(req, "groupCode", g);
                    s.put(req, "needDeleteLocalMsg", p.optBoolean("delete_local_msg", false));
                    return s.call(s.svc("group"), OPERATE_CB, "destroyGroupV2",
                            (svc2, cb) -> s.ref.call(svc2, "destroyGroupV2", req, cb));
                });

        // 群消息接收方式：setGroupMsgMask(long, GroupMsgMask, IOperateCallback)。只影响本号自己。
        reg("group_msg_mask", new String[]{"set_group_msg_mask", "group_notify_mode"}, true,
                "guild_id, mode（notify 接收并提醒 / receive 接收不提醒 / assistant 收进群助手 / shield 屏蔽）",
                (s, p) -> {
                    final long g = groupOf(p);
                    if (g == 0) throw new IllegalArgumentException("missing guild_id");
                    final Object mask = s.enumOf(NS + "GroupMsgMask", msgMask(p.optString("mode", "")));
                    if (mask == null) throw new IllegalArgumentException("unknown mode");
                    return s.call(s.svc("group"), OPERATE_CB, "setGroupMsgMask",
                            (svc2, cb) -> s.ref.call(svc2, "setGroupMsgMask", g, mask, cb));
                });
    }

    // ------------------------------------------------------- 0.53.0 的小零件

    /** 内核回执 → {ok, code, msg}，写动作失败时 Dispatcher 据此回错误体。 */
    static JSONObject resultJson(Result r) throws Exception {
        return new JSONObject().put("ok", r != null && r.ok())
                .put("code", r == null ? -1 : r.code)
                .put("msg", r == null ? "no result" : r.describe());
    }

    static int genderCode(Object v) {
        String s = String.valueOf(v).trim().toLowerCase(Locale.ROOT);
        switch (s) {
            case "1": case "male": case "m": case "男": return 1;
            case "2": case "female": case "f": case "女": return 2;
            default: throw new IllegalArgumentException("gender: male / female");
        }
    }

    static int[] birthday(String s) {
        String[] parts = s == null ? new String[0] : s.trim().split("[-/.]");
        if (parts.length != 3) throw new IllegalArgumentException("birthday: YYYY-MM-DD");
        try {
            int y = Integer.parseInt(parts[0]), m = Integer.parseInt(parts[1]), d = Integer.parseInt(parts[2]);
            if (y < 1900 || m < 1 || m > 12 || d < 1 || d > 31) throw new NumberFormatException();
            return new int[]{y, m, d};
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("birthday: YYYY-MM-DD");
        }
    }

    static int onlineStatus(Object v) {
        String s = v == null ? "" : String.valueOf(v).trim().toLowerCase(Locale.ROOT);
        switch (s) {
            case "online": case "在线": return 10;
            case "away": case "离开": return 30;
            case "invisible": case "隐身": return 40;
            case "busy": case "忙碌": return 50;
            case "qme": case "q我吧": return 60;
            case "dnd": case "请勿打扰": return 70;
            default:
                try { return Integer.parseInt(s); } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("status: online / away / invisible / busy / qme / dnd");
                }
        }
    }

    /** 加群方式（GroupModifyInfo.addOption）。数字原样透传，名字按 QQ 设置页的五档。 */
    static int joinOption(Object v) {
        String s = String.valueOf(v).trim().toLowerCase(Locale.ROOT);
        switch (s) {
            case "any": case "允许任何人": return 1;
            case "verify": case "需要验证": return 2;
            case "deny": case "不允许": return 3;
            case "question_review": return 4;
            case "question_answer": return 5;
            default:
                try { return Integer.parseInt(s); } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("join: any / verify / deny / question_review / question_answer");
                }
        }
    }

    static String msgMask(String mode) {
        switch (mode == null ? "" : mode.trim().toLowerCase(Locale.ROOT)) {
            case "notify": case "接收并提醒": return "NOTIFY";
            case "receive": case "silent": case "接收不提醒": return "RECEIVE";
            case "assistant": case "收进群助手": return "ASSISTANT";
            case "shield": case "屏蔽": return "SHIELD";
            default: throw new IllegalArgumentException("mode: notify / receive / assistant / shield");
        }
    }

    /** user_ids[]（或单个 user_id）→ uid 列表，去重保序，最多 50 个。 */
    private ArrayList<String> memberUids(JSONObject p) {
        JSONArray a = p.optJSONArray("user_ids");
        if (a == null && p.has("user_id")) a = new JSONArray().put(p.opt("user_id"));
        ArrayList<String> out = new ArrayList<>();
        for (int i = 0; a != null && i < a.length() && out.size() < 50; i++) {
            if (parseUin(a.optString(i, "")) == 0) continue;
            String uid = uidForUin(a.optString(i, ""));
            if (!out.contains(uid)) out.add(uid);
        }
        if (out.isEmpty()) throw new IllegalArgumentException("missing user_ids");
        return out;
    }

    /** 内核缓存里的一份 GroupDetailInfo，没有就 null。 */
    private Object cachedGroupDetail(long groupCode) {
        try {
            Object req = neu(BATCH_DETAIL_REQ);
            put(req, "groupCodes", new ArrayList<>(Collections.singletonList(groupCode)));
            Result r = call(svc("group"), BATCH_DETAIL_CB, "batchQueryCachedGroupDetailInfo",
                    (svc2, cb) -> ref.call(svc2, "batchQueryCachedGroupDetailInfo", req, cb), 8_000L);
            if (!(r.payload instanceof Collection<?> items)) return null;
            for (Object item : items) {
                if (Ref.asLong(ref.get(item, "groupCode")) == groupCode) return item;
            }
        } catch (Throwable t) {
            L.e("cachedGroupDetail " + groupCode, t);
        }
        return null;
    }

    private Object field(Object o, String name) {
        try { return ref.get(o, name); } catch (Throwable t) { return null; }
    }
    private int intOf(Object o, String name) { return Ref.asInt(field(o, name)); }
    private long longOf(Object o, String name) { return Ref.asLong(field(o, name)); }
    private String strOf(Object o, String name) {
        String s = Ref.asStr(field(o, name));
        return s == null ? "" : s;
    }
    private static String enumName(Object v) {
        if (v == null) return "";
        String s = v instanceof Enum<?> e ? e.name() : String.valueOf(v);
        return s.toLowerCase(Locale.ROOT).replaceFirst("^k", "");
    }

    /** GroupDetailInfo → 固定字段。时间都换成毫秒；禁言截止 0 表示没有。 */
    private JSONObject groupDetailJson(Object d) throws Exception {
        long now = System.currentTimeMillis() / 1000;
        long allUntil = longOf(d, "shutUpAllTimestamp"), meUntil = longOf(d, "shutUpMeTimestamp");
        String role = enumName(field(d, "cmdUinPrivilege"));
        JSONObject settings = new JSONObject()
                .put("join", intOf(d, "groupOption"))
                .put("question", strOf(d, "groupQuestion"))
                .put("answer", strOf(d, "groupAnswer"))
                .put("searchable_by_name", intOf(d, "noFingerOpenFlag") == 0)
                .put("searchable_by_code", intOf(d, "noCodeFingerOpenFlag") == 0)
                .put("msg_limit", intOf(d, "msgLimitFrequency"))
                .put("allow_recall", intOf(d, "isAllowRecallMsg") != 0);
        return new JSONObject()
                .put("guild_id", String.valueOf(longOf(d, "groupCode")))
                .put("name", strOf(d, "groupName"))
                .put("remark", strOf(d, "remarkName"))
                .put("owner_id", String.valueOf(longOf(d, "ownerUin")))
                .put("created_at", longOf(d, "groupCreateTime") * 1000)
                .put("member_count", intOf(d, "memberNum"))
                .put("max_member_count", intOf(d, "maxMemberNum"))
                .put("admin_max", intOf(d, "groupAdminMaxNum"))
                .put("active_member_count", intOf(d, "activeMemberNum"))
                .put("intro", strOf(d, "fingerMemo"))
                .put("memo", strOf(d, "groupMemo"))
                .put("class", strOf(d, "groupClassText"))
                .put("grade", intOf(d, "groupGrade"))
                .put("frozen", intOf(d, "isGroupFreeze") != 0)
                .put("mute_all_until", allUntil > now ? allUntil * 1000 : 0)
                .put("self", new JSONObject()
                        .put("role", role)
                        .put("joined_at", longOf(d, "cmdUinJoinTime") * 1000)
                        .put("muted_until", meUntil > now ? meUntil * 1000 : 0)
                        .put("msg_mask", enumName(field(d, "cmdUinMsgMask")))
                        .put("pinned", Boolean.TRUE.equals(field(d, "isTop"))))
                .put("settings", settings);
    }

    /** ProfileDetailInfo → 固定字段。性别 male/female/unknown；年龄按生日算，没填是 0。 */
    private JSONObject profileJson(Object d, long uin) throws Exception {
        int sex = intOf(d, "sex");
        int y = intOf(d, "birthdayYear"), m = intOf(d, "birthdayMonth"), day = intOf(d, "birthdayDay");
        int age = 0;
        if (y > 1900) {
            Calendar c = Calendar.getInstance();
            age = c.get(Calendar.YEAR) - y;
            int nowMd = (c.get(Calendar.MONTH) + 1) * 100 + c.get(Calendar.DAY_OF_MONTH);
            if (nowMd < m * 100 + day) age--;
        }
        Object level = field(d, "qqLevel");
        JSONObject out = new JSONObject()
                .put("user_id", String.valueOf(uin))
                .put("uid", strOf(d, "uid"))
                .put("nick", strOf(d, "nick"))
                .put("remark", strOf(d, "remark"))
                .put("long_nick", strOf(d, "longNick"))
                .put("gender", sex == 1 ? "male" : sex == 2 ? "female" : "unknown")
                .put("age", Math.max(0, age))
                .put("birthday", y > 0 ? String.format(Locale.ROOT, "%04d-%02d-%02d", y, m, day) : "")
                .put("qid", strOf(d, "qid"))
                .put("country", strOf(d, "country"))
                .put("province", strOf(d, "province"))
                .put("city", strOf(d, "city"))
                .put("hometown", strOf(d, "homeTown"))
                .put("college", strOf(d, "college"))
                .put("registered_at", longOf(d, "regTime") * 1000)
                .put("vip", Boolean.TRUE.equals(field(d, "vipFlag")))
                .put("svip", Boolean.TRUE.equals(field(d, "svipFlag")))
                .put("vip_level", intOf(d, "vipLevel"))
                .put("status", intOf(d, "status"))
                .put("ext_status", intOf(d, "extStatus"))
                .put("blocked", Boolean.TRUE.equals(field(d, "isBlock")))
                .put("avatar", "https://q.qlogo.cn/headimg_dl?dst_uin=" + uin + "&spec=640");
        if (level != null) out.put("level", Json.reflect(level));
        return out;
    }

    /** uin → uid；取不到就回原值（有些入口收的就是 uin 字符串）。 */
    private String uidForUin(String raw) {
        long uin = parseUin(raw);
        if (uin == 0) return raw == null ? "" : raw;
        try {
            String uid = qq.resolveUid(uin);
            if (uid != null && !uid.isEmpty()) return uid;
        } catch (Throwable ignore) {}
        return String.valueOf(uin);
    }


    /**
     * 网页入口要的 p_skey。调用方给了就用它的；没给就按 {@link #fetchPskeyMap} 的顺序向 QQ 要。
     */
    private String pskey(JSONObject p, String domain) throws Exception {
        String given = p.optString("pskey", "");
        if (!given.isEmpty()) return given;
        ArrayList<String> domains = new ArrayList<>(Collections.singletonList(domain));
        Map<?, ?> map = fetchPskeyMap(domains);
        Object value = map.get(domain);
        if (value != null && !String.valueOf(value).isEmpty()) return String.valueOf(value);
        throw new IllegalStateException("pskey for " + domain + " unavailable");
    }

    private static final String GROUP_ARK_CB = "com.tencent.qqnt.kernel.nativeinterface.IGetGroupRecommendContactArkJsonCallback";
    private static final String BUDDY_ARK_CB = "com.tencent.qqnt.kernel.nativeinterface.IGetBuddyRecommendContactArkJsonCallback";

    /** 名片卡的 ark 载荷：{type, id, ark}，{@code ark} 是 JSON 字符串。 */
    public JSONObject contactArk(String type, String id) throws Exception {
        long target = parseUin(id);
        if (target == 0) throw new IllegalArgumentException("missing id");
        boolean group = "group".equals(type) || "guild".equals(type);
        Result r = group
                ? call(svc("group"), GROUP_ARK_CB, "getGroupRecommendContactArkJson",
                        (svc2, cb) -> ref.call(svc2, "getGroupRecommendContactArkJson", target, cb))
                : call(svc("buddy"), BUDDY_ARK_CB, "getBuddyRecommendContactArkJson",
                        (svc2, cb) -> ref.call(svc2, "getBuddyRecommendContactArkJson", target, "", cb));
        String ark = r.payload == null ? "" : String.valueOf(r.payload);
        if (!r.ok() || ark.isEmpty()) throw ApiError.failed("contact card: " + r.describe());
        return new JSONObject().put("type", group ? "group" : "user").put("id", String.valueOf(target)).put("ark", ark);
    }

    /** qun.qq.com 网页 CGI 的整套凭据：p_skey 必须有，skey 能拿到就带上（bkn 优先按它算）。 */
    QunWeb.Ticket webTicket(JSONObject p) throws Exception {
        String uin = qq.selfUin();
        String skey = "";
        try {
            Object tickets = ticketManager();
            if (tickets != null) {
                skey = Ref.asStr(ref.call(tickets, "getSkey", uin));
                if (skey.isEmpty()) skey = Ref.asStr(ref.call(tickets, "getRealSkey", uin));
            }
        } catch (Throwable t) {
            L.w("skey unavailable: " + t);
        }
        return new QunWeb.Ticket(uin, pskey(p, "qun.qq.com"), skey);
    }

    /** {@code AppRuntime.getManager(TICKET_MANAGER)}：mqq 的票据管理器（接口 mqq.manager.TicketManager）。 */
    private Object ticketManager() {
        Object runtime = qq.appRuntime();
        if (runtime == null) return null;
        int id = 2;
        try {
            id = Ref.asInt(ref.getStatic("mqq.app.AppRuntime", "TICKET_MANAGER"));
        } catch (Throwable ignore) {
            // 常量没了就按历来的值 2
        }
        return ref.call(runtime, "getManager", id);
    }

    /**
     * 拉指定域的 p_skey 表，两条路依次试：
     *
     * <ol>
     *   <li>票据管理器的缓存 {@code TicketManager.getPskey(uin, domain)}：同步、不出网，
     *       客户端自己开过对应网页就有；</li>
     *   <li>{@code IPskeyManager.getPskey(String[], cb)}：QQ 自己的网页业务（公告页、精华页、
     *       小程序）取票走的就是它，缓存没有时向服务器换。</li>
     * </ol>
     *
     * <p>9.3.85 删掉了 {@code IKernelLoginService.getLoginService} 静态入口，访客票
     * {@code guestA2ToPskey} 那条退路随之失效；它本来也只给访客模式发票，正常登录的账号
     * 拿不到，故移除。不走会话的 {@code IKernelTipOffService.getPskey}：9.3.75 上该服务为 null，
     * 9.3.80 上能取到对象但调用即段错误（libkernel.so+0x192f918）。
     */
    private Map<?, ?> fetchPskeyMap(ArrayList<String> domains) throws Exception {
        StringBuilder why = new StringBuilder();
        Map<String, String> map = new HashMap<>();
        try {
            Object tickets = ticketManager();
            if (tickets != null) {
                for (String domain : domains) {
                    String key = Ref.asStr(ref.call(tickets, "getPskey", qq.selfUin(), domain));
                    if (!key.isEmpty() && !"null".equals(key)) map.put(domain, key);
                }
            }
            if (map.keySet().containsAll(domains)) return map;
            why.append("cache=miss; ");
        } catch (Throwable t) {
            why.append("cache=").append(t).append("; ");
        }
        try {
            map.putAll(runtimePskey(domains));
            if (map.keySet().containsAll(domains)) return map;
            why.append("runtime=partial; ");
        } catch (Throwable t) {
            why.append("runtime=").append(t.getMessage() == null ? t.toString() : t.getMessage()).append("; ");
        }
        if (!map.isEmpty()) return map;
        throw new IllegalStateException("pskey unavailable: " + why);
    }

    /**
     * {@code IPskeyManager}（运行时服务）的异步取票。回调接口是混淆名，每版重排（9.3.80 是
     * {@code oe2.a}，9.3.85 是 {@code rh2.a}，9.3.90 是 {@code ei2.a}），所以不写死类名：从
     * {@code getPskey(String[], X)} 的第二个参数类型取，按参数形状认
     * 成功（一张 Map）与失败（一句 String）。
     */
    private Map<String, String> runtimePskey(ArrayList<String> domains) throws Exception {
        Object runtime = qq.appRuntime();
        if (runtime == null) throw new IllegalStateException("AppRuntime not ready");
        Class<?> api = ref.cls(PSKEY_MANAGER);
        Object manager = null;
        for (String process : new String[]{"all", ""}) {
            try {
                manager = ref.call(runtime, "getRuntimeService", api, process);
            } catch (Throwable ignore) {
                // 换一个进程名再试
            }
            if (manager != null) break;
        }
        if (manager == null) throw new IllegalStateException("IPskeyManager unavailable");
        Method get = null;
        for (Method m : api.getMethods()) {
            if ("getPskey".equals(m.getName()) && m.getParameterCount() == 2
                    && m.getParameterTypes()[0] == String[].class) {
                get = m;
            }
        }
        if (get == null) throw new IllegalStateException("IPskeyManager.getPskey(String[], cb) missing");
        Map<String, String> out = new ConcurrentHashMap<>();
        String[] failure = {""};
        CountDownLatch done = new CountDownLatch(1);
        Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{get.getParameterTypes()[1]},
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        return switch (method.getName()) {
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "equals" -> args != null && args.length == 1 && proxy == args[0];
                            default -> "PskeyCallback";
                        };
                    }
                    if (args != null && args.length == 1 && args[0] instanceof Map<?, ?> keys) {
                        for (Map.Entry<?, ?> e : keys.entrySet()) {
                            if (e.getKey() != null && e.getValue() != null) {
                                out.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                            }
                        }
                        done.countDown();
                    } else if (args != null && args.length == 1
                            && (args[0] == null || args[0] instanceof String)) {
                        failure[0] = String.valueOf(args[0]);
                        done.countDown();
                    }
                    return null;
                });
        get.invoke(manager, domains.toArray(new String[0]), cb);
        if (!done.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) throw new IllegalStateException("getPskey timeout");
        out.values().removeIf(String::isEmpty);
        if (out.isEmpty()) throw new IllegalStateException("getPskey failed: " + failure[0]);
        return out;
    }

    private static String hexHead(byte[] bytes, int max) {
        if (bytes == null) return "";
        StringBuilder sb = new StringBuilder();
        int n = Math.min(bytes.length, max);
        for (int i = 0; i < n; i++) sb.append(String.format("%02x", bytes[i] & 0xff));
        return sb.toString();
    }

    /** 与 JavaScript 的 {@code encodeURI} 相同：保留 URI 结构字符，其余按 UTF-8 百分号编码。 */
    static String encodeUri(String text) {
        final String keep = ";,/?:@&=+$-_.!~*'()#";
        StringBuilder out = new StringBuilder(text.length() * 2);
        for (byte b : text.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || (c < 0x80 && keep.indexOf(c) >= 0)) {
                out.append((char) c);
            } else {
                out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                        .append(Character.toUpperCase(Character.forDigit(c & 15, 16)));
            }
        }
        return out.toString();
    }

    // ------------------------------------------------------------ 只有监听器结果的群读

    /**
     * 发一个只有 ack 回调、结果走 IKernelGroupListener 的群动作。不等待 onResult：
     * 这些入口的 onResult 在内核里并不保证触发，等它只会白白占住 HTTP 线程。
     */
    private void fire(Object svc, String cbClass, String label, Call call) {
        if (svc == null) throw new IllegalStateException(label + ": service not ready");
        try {
            Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(cbClass)},
                    (proxy, method, args) -> defOf(method.getReturnType()));
            Runnable task = () -> {
                try {
                    call.run(svc, cb);
                    if (L.verbose()) L.i("ExtraSvc dispatched " + label);
                } catch (Throwable t) {
                    L.e("ExtraSvc " + label + " dispatch", t);
                }
            };
            Looper main = Looper.getMainLooper();
            if (main != null && Looper.myLooper() != main) new Handler(main).post(task);
            else task.run();
        } catch (Throwable t) {
            L.e("ExtraSvc " + label + " fire", t);
        }
    }

    private void fireVoid(Object svc, String label, Runnable call) {
        if (svc == null) throw new IllegalStateException(label + ": service not ready");
        Runnable task = () -> {
            try {
                call.run();
                if (L.verbose()) L.i("ExtraSvc dispatched " + label);
            } catch (Throwable t) {
                L.e("ExtraSvc " + label + " dispatch", t);
            }
        };
        Looper main = Looper.getMainLooper();
        if (main != null && Looper.myLooper() != main) new Handler(main).post(task);
        else task.run();
    }

    private static JSONObject eventTimeout(String label) throws Exception {
        return new JSONObject().put("ok", false).put("code", -1)
                .put("msg", label + " timeout").put("timeout", true);
    }

    private Object readShutUpList(long group) throws Exception {
        if (group == 0) throw new IllegalArgumentException("missing guild_id");
        qq.clearGroupEvents("shutup", group);
        // 名单为空时内核可能只回 ack、不推 onShutUpMemberListChanged；先等 ack，再给监听器
        // 一小段时间。两者都没有才报超时，不再固定干等 15 秒（更不是 6 秒）。
        Result ack = call(svc("group"), OPERATE_CB, "getGroupShutUpMemberList",
                (svc2, cb) -> ref.call(svc2, "getGroupShutUpMemberList", group, cb), 800L);
        Object payload = qq.takeGroupEvent("shutup", group, 1_000);
        if (payload == null) {
            // 没有禁言成员时 9.3.95 既不回 ack、也不推空列表。返回空并标 assumed，
            // 比固定等 15 秒（或 6 秒）超时更接近事实；真的有人被禁言时事件会到。
            if (ack.ok() || ack.timedOut) {
                return new JSONObject().put("ok", true).put("code", 0).put("msg", "")
                        .put("data", new JSONArray()).put("empty", true).put("assumed", true);
            }
            return new JSONObject().put("ok", false).put("code", ack.code).put("msg", ack.msg);
        }
        return new JSONObject().put("ok", true).put("code", 0).put("msg", "")
                .put("data", Json.reflect(payload));
    }

    private Object readGroupMemberLevel(long group) throws Exception {
        if (group == 0) throw new IllegalArgumentException("missing guild_id");
        qq.clearGroupEvents("level", group);
        fire(svc("group"), OPERATE_CB, "getGroupMemberLevelInfo",
                (svc2, cb) -> ref.call(svc2, "getGroupMemberLevelInfo", group, cb));
        Object payload = qq.takeGroupEvent("level", group, 6_000);
        if (payload == null) return eventTimeout("getGroupMemberLevelInfo");
        return new JSONObject().put("ok", true).put("code", 0).put("msg", "")
                .put("data", Json.reflect(payload));
    }

    private Object readGroupExtList(boolean force) throws Exception {
        qq.clearGroupEvents("ext", 0);
        fire(svc("group"), OPERATE_CB, "getGroupExtList",
                (svc2, cb) -> ref.call(svc2, "getGroupExtList", force, cb));
        Object payload = qq.takeGroupEvent("ext", 0, force ? 1_500 : 1_000);
        boolean stale = false;
        if (payload == null && force) {
            qq.clearGroupEvents("ext", 0);
            fire(svc("group"), OPERATE_CB, "getGroupExtList",
                    (svc2, cb) -> ref.call(svc2, "getGroupExtList", false, cb));
            payload = qq.takeGroupEvent("ext", 0, 3_000);
            stale = payload != null;
        }
        if (payload == null) return eventTimeout("getGroupExtList");
        JSONObject out = new JSONObject().put("ok", true).put("code", 0).put("msg", "")
                .put("data", Json.reflect(payload));
        if (stale) out.put("stale", true);
        return out;
    }

    // ------------------------------------------------------------ 群文件搜索

    private static final String SEARCH_GROUP_FILE_PARAMS =
            "com.tencent.qqnt.kernel.nativeinterface.SearchGroupFileParams";
    private static final String SEARCH_GROUP_FILE_SORT =
            "com.tencent.qqnt.kernel.nativeinterface.SearchGroupFileSortType";

    private Object searchGroupFiles(long group, String word, int count) throws Exception {
        if (group == 0) throw new IllegalArgumentException("missing guild_id");
        word = word == null ? "" : word.trim();
        if (word.isEmpty()) throw new IllegalArgumentException("word is required");
        int want = Math.max(1, Math.min(count <= 0 ? 20 : count, 100));
        Object mgr = svc("richmedia");
        if (mgr == null) throw new IllegalStateException("richmedia service not ready");
        Object sort = null;
        try { sort = ref.getStatic(SEARCH_GROUP_FILE_SORT, "KCOMPREHENSIVE"); } catch (Throwable ignore) {}
        Object params = ref.neu(SEARCH_GROUP_FILE_PARAMS);
        ArrayList<Long> groups = new ArrayList<>();
        groups.add(group);
        ref.put(params, "groupIds", groups);
        // 内核会核对 groupIds 与 groupNames 是否一一对应（9.3.95 原生日志：
        // "searchGroupFile failed, group id does not match group name"）。只给 id 不给名字
        // 会直接返回 0，调用方永远等不到结果。
        ArrayList<String> names = new ArrayList<>();
        String name = qq.groupName(group);
        names.add(name == null || name.isEmpty() ? String.valueOf(group) : name);
        ref.put(params, "groupNames", names);
        ref.put(params, "count", want);
        ref.put(params, "context", "");
        if (sort != null) ref.put(params, "sortType", sort);
        ArrayList<String> keywords = new ArrayList<>();
        keywords.add(word);
        Object cb = Proxy.newProxyInstance(ref.cl, new Class[]{ref.cls(OPERATE_CB)},
                (proxy, method, args) -> defOf(method.getReturnType()));
        qq.clearSearchHits();
        int req = syncInt(mgr, "searchGroupFile", keywords, params, cb);
        // 有的版本 return 0（reqId 只放在监听器回包里），所以 req<=0 不等于失败：先等信箱，
        // 等不到再退到 searchGroupFileByWord。
        Object first = req > 0 ? qq.takeSearchHit(req, 3_000) : null;
        if (first == null) first = qq.takeSearchHit(0, req > 0 ? 1_000 : 1_500);
        if (first == null) return searchGroupFilesByWord(group, word, want, mgr);

        JSONArray matched = new JSONArray();
        Set<String> seen = new HashSet<>();
        int scanned = 0;
        int total = 0;
        int owner = 0;
        boolean end = false;
        String cookie = "";
        Object current = first;
        int pages = 0;
        while (current != null && pages++ < 5) {
            scanned += collectSearchMatches(current, word, matched, seen);
            total = Math.max(total, Ref.asInt(ref.get(current, "totalMatchCount")));
            owner = Math.max(owner, Ref.asInt(ref.get(current, "ownerMatchCount")));
            end = Ref.asBool(ref.get(current, "isEnd"));
            cookie = Ref.asStr(ref.get(current, "syncCookie"));
            Object common = ref.get(current, "result");
            int ret = common == null ? 0 : Ref.asInt(ref.get(common, "retCode"));
            if (ret != 0) {
                String msg = Ref.asStr(ref.get(common, "retMsg"));
                return new JSONObject().put("ok", false).put("code", ret).put("msg", msg)
                        .put("data", new JSONObject().put("item", matched).put("scanned", scanned));
            }
            if (end || matched.length() >= want || pages >= 5) break;
            final int pageReq = Ref.asInt(ref.get(current, "reqId")) > 0
                    ? Ref.asInt(ref.get(current, "reqId")) : req;
            int scannedBefore = scanned;
            // 内核会把上一页再推一遍；先清信箱，避免把重复页当成下一页。
            qq.clearSearchHits();
            fireVoid(mgr, "searchMoreGroupFile", () -> {
                try { ref.call(mgr, "searchMoreGroupFile", pageReq); } catch (Throwable t) { L.e("searchMoreGroupFile", t); }
            });
            current = qq.takeSearchHit(pageReq, 3_000);
            if (current == null && pageReq != 0) current = qq.takeSearchHit(0, 800);
            if (current == null) break;
            if (scanned == scannedBefore) {
                // 没有新条目（重复页 / 服务器没更多）；别再把同样的页翻五次。
                Object more = ref.get(current, "item");
                int n = more instanceof Collection<?> c ? c.size() : 0;
                if (n == 0) break;
            }
        }
        // 内核本地搜索的 totalMatchCount 常是 0，而 item 里已经有命中项。客户端若先看
        // total 再决定要不要读 item，会误判成「没有」；至少让它不小于实际返回的条数。
        JSONObject data = new JSONObject().put("item", matched)
                .put("isEnd", end).put("totalMatchCount", Math.max(total, matched.length()))
                .put("ownerMatchCount", owner).put("syncCookie", cookie)
                .put("scanned", scanned).put("word", word);
        return new JSONObject().put("ok", true).put("code", 0).put("msg", "").put("data", data);
    }

    /** 把一页 SearchGroupFileResult 里真正命中关键词的条目并进 {@code out}，返回扫过的条数。 */
    private int collectSearchMatches(Object result, String word, JSONArray out, Set<String> seen)
            throws Exception {
        Object list = ref.get(result, "item");
        if (!(list instanceof Collection<?> items)) return 0;
        String needle = word.toLowerCase(Locale.ROOT);
        int scanned = 0;
        for (Object item : items) {
            if (item == null) continue;
            scanned++;
            String name = Ref.asStr(ref.get(item, "fileName"));
            Object words = ref.get(item, "matchWords");
            Object hits = ref.get(item, "fileNameHits");
            boolean match = name.toLowerCase(Locale.ROOT).contains(needle)
                    || (words instanceof Collection<?> w && !w.isEmpty())
                    || (hits instanceof Collection<?> h && !h.isEmpty());
            if (!match) continue;
            String id = Ref.asStr(ref.get(item, "fileId"));
            String key = id.isEmpty() ? name + "@" + Ref.asLong(ref.get(item, "fileModelId")) : id;
            if (!seen.add(key)) continue;
            out.put(Json.reflect(item));
        }
        return scanned;
    }

    /**
     * 退路：searchGroupFileByWord 是本地/服务端的按词查询，结果同样从
     * IKernelMsgListener.onSearchGroupFileInfoUpdate 回来。它的 ISearchGroupFileCallback 只回
     * ack；空词时连 ack 都不回，所以上面已经先拒绝了空词。
     */
    private Object searchGroupFilesByWord(long group, String word, int want, Object mgr) throws Exception {
        ArrayList<Long> groups = new ArrayList<>();
        groups.add(group);
        ArrayList<String> keywords = new ArrayList<>();
        keywords.add(word);
        // ISearchGroupFileCallback 的第三个参数就是 SearchGroupFileResult；这条入口的回调
        // 会真的回结果（空词除外，上面已经拒绝）。过去用 IOperateCallback 接，签名对不上。
        Result r = call(mgr, SEARCH_GROUP_FILE_CB, "searchGroupFileByWord",
                (svc2, cb) -> ref.callTyped(svc2, "searchGroupFileByWord",
                        new Class<?>[]{ArrayList.class, ArrayList.class, String.class, String.class,
                                int.class, ref.cls(SEARCH_GROUP_FILE_CB)},
                        groups, new ArrayList<Long>(), word, "", want, cb), 5_000L);
        Object result = r.payload;
        if (result == null) result = qq.takeSearchHit(0, 1_000);
        if (result == null) {
            if (r.timedOut) return eventTimeout("searchGroupFileByWord");
            return new JSONObject().put("ok", false).put("code", r.code).put("msg", r.msg);
        }
        JSONArray matched = new JSONArray();
        Set<String> seen = new HashSet<>();
        int scanned = collectSearchMatches(result, word, matched, seen);
        return new JSONObject().put("ok", true).put("code", 0).put("msg", "")
                .put("data", new JSONObject().put("item", matched)
                        .put("isEnd", Ref.asBool(ref.get(result, "isEnd")))
                        .put("totalMatchCount", Math.max(Ref.asInt(ref.get(result, "totalMatchCount")),
                                matched.length()))
                        .put("ownerMatchCount", Ref.asInt(ref.get(result, "ownerMatchCount")))
                        .put("syncCookie", Ref.asStr(ref.get(result, "syncCookie")))
                        .put("scanned", scanned).put("word", word).put("source", "by_word"));
    }

    /** Locate the file QQ saved for a group download (QQfile_recv, with " (n)" de-duplication). */
    private String resolveGroupFilePath(String name, String fileId, long startedMs) {
        ArrayList<File> dirs = new ArrayList<>();
        try {
            Context ctx = qq.appContext();
            if (ctx != null) {
                File dataDir = ctx.getFilesDir() == null ? null : ctx.getFilesDir().getParentFile();
                if (dataDir != null) dirs.add(new File(dataDir, "QQfile_recv"));
                File ext = ctx.getExternalFilesDir(null);
                if (ext != null) {
                    dirs.add(new File(ext.getParentFile(), "Tencent/QQfile_recv"));
                    dirs.add(new File(ext, "Tencent/QQfile_recv"));
                }
            }
        } catch (Throwable ignore) {}
        dirs.add(new File("/data/user/0/com.tencent.mobileqq/QQfile_recv"));
        dirs.add(new File("/storage/emulated/0/Android/data/com.tencent.mobileqq/Tencent/QQfile_recv"));
        File best = null;
        String base = name == null ? "" : name;
        for (File dir : dirs) {
            if (dir == null || !dir.isDirectory()) continue;
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (f == null || !f.isFile() || f.length() <= 0) continue;
                String fn = f.getName();
                boolean match = !base.isEmpty()
                        && (fn.equals(base) || fn.startsWith(base + " (") || fn.startsWith(base + "("));
                if (!match && !fileId.isEmpty()) match = fn.contains(fileId.replace("/", ""));
                if (!match) continue;
                // Prefer a file written by this download; if all are older still take the newest.
                if (best == null || f.lastModified() > best.lastModified()) best = f;
            }
        }
        if (best != null) return best.getAbsolutePath();
        return "";
    }

    /** Look up one group file in the cached root listing by fileId. */
    private JSONObject findGroupFileInListing(long group, String fileId) throws Exception {
        if (group == 0 || fileId == null || fileId.isEmpty()) return null;
        Object listed = listGroupFiles(group, "/", 0, 200);
        if (!(listed instanceof JSONObject out)) return null;
        JSONArray items = out.optJSONArray("items");
        if (items == null) return null;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null && fileId.equals(item.optString("fileId", ""))) return item;
        }
        return null;
    }

    /** Check whether an upload actually landed by listing the group root (used when no notify arrives). */
    private JSONObject findGroupFileByName(long group, String name, long startedSec) throws Exception {
        Object listed = listGroupFiles(group, "/", 0, 100);
        if (!(listed instanceof JSONObject out)) return null;
        JSONArray items = out.optJSONArray("items");
        if (items == null) return null;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null || !name.equals(item.optString("fileName", ""))) continue;
            long uploadTime = item.optLong("uploadTime", 0);
            if (uploadTime == 0 || uploadTime >= startedSec - 2) return item;
        }
        return null;
    }

    // ------------------------------------------------------------ 群文件列表

    private static final String FILE_SORT_TYPE = "com.tencent.qqnt.kernel.nativeinterface.GroupFileSortType";

    /**
     * 群文件列表：一个文件夹里的文件与子文件夹，按上传时间从新到旧。
     *
     * <p>只走内核 {@code getGroupFileList}（结果从 {@code onGroupFileInfoUpdate} 按请求号
     * 取回）。0.51–0.56 先发 raw OIDB {@code OidbSvcTrpcTcp.0x6D8_1}，但 QQ 用的是旧式
     * {@code OidbSvc.0x6d8_1} + {@code oidb_0x6d8.ReqBody}；发出去的请求一直只回一个空 body，
     * 每条列表都白等一次，还在会话里多留一条 raw SSO。这条死路已经删掉。
     */
    private Object listGroupFiles(long group, String folderId, int startIndex, int limit)
            throws Exception {
        if (group == 0) throw new IllegalArgumentException("missing guild_id");
        String folder = folderId == null || folderId.isEmpty() ? "/" : folderId;
        int want = Math.max(1, Math.min(limit <= 0 ? 50 : limit, 200));
        int start = Math.max(0, startIndex);
        return listGroupFilesKernel(group, folder, start, want);
    }

    /**
     * 内核 {@code GroupFileInfo} 的两处毛病：md5 / sha 是按 UTF-8 硬解的二进制串（不可逆，
     * 只能丢掉），上传时间落在 {@code uploadedSize} 里、{@code uploadTime} 恒为 0（9.3.80 实测）。
     */
    static JSONObject tidyKernelFile(JSONObject f) throws Exception {
        for (String key : new String[]{"md5", "sha", "sha3"}) {
            String v = f.optString(key, "");
            if (!v.isEmpty() && !v.matches("[0-9A-Fa-f]+")) f.remove(key);
        }
        long uploaded = f.optLong("uploadedSize", 0);
        if (f.optLong("uploadTime", 0) == 0 && uploaded > 1_000_000_000L && uploaded < 4_000_000_000L
                && uploaded != f.optLong("fileSize", -1)) {
            f.put("uploadTime", uploaded);
            f.remove("uploadedSize");
        }
        return f;
    }

    /**
     * 内核 {@code getGroupFileList} 只回一个请求号，条目从
     * {@code IKernelMsgListener.onGroupFileInfoUpdate} 回来（{@link QQClient#takeGroupFileList}
     * 按请求号取）。翻页用回包的 {@code nextIndex}，直到 {@code isEnd} 或攒够。
     *
     * <p>{@code sortType} 是枚举字段，0.50 以前没填（null 交给 native），内核一直没回包。
     */
    private JSONObject listGroupFilesKernel(long group, String folder, int start, int want) throws Exception {
        Object svc = svc("richmedia");
        if (svc == null) throw new IllegalStateException("richmedia service not ready");
        Object sortType = null;
        try {
            sortType = ref.callS(FILE_SORT_TYPE, "valueOf", "KSORTBYTIMESTAMP");
        } catch (Throwable ignore) {
            // 枚举改名了就不填，交给内核默认
        }
        JSONArray rows = new JSONArray();
        int index = start;
        int allCount = -1;
        boolean end = false;
        int pages = 0;
        while (!end && rows.length() < want && pages++ < 20) {
            Object form = ref.neu("com.tencent.qqnt.kernel.nativeinterface.GroupFileListForm");
            ref.put(form, "folderId", folder);
            ref.put(form, "fileCount", Math.min(50, Math.max(10, want - rows.length())));
            ref.put(form, "startIndex", index);
            ref.put(form, "sortOrder", 2);
            ref.put(form, "showOnlinedocFolder", 0);
            if (sortType != null) ref.put(form, "sortType", sortType);
            int req = syncInt(svc, "getGroupFileList", group, form);
            if (req < 0) throw new IllegalStateException("getGroupFileList rejected (" + req + ")");
            Object result = qq.takeGroupFileList(req, group, TIMEOUT_MS);
            if (result == null) {
                if (rows.length() > 0) break; // 已拿到的先交出去
                throw new IllegalStateException("getGroupFileList: no reply in " + TIMEOUT_MS / 1000 + "s");
            }
            int ret = Ref.asInt(ref.get(result, "retCode"));
            if (ret != 0) {
                throw new IllegalStateException("getGroupFileList retCode=" + ret + " "
                        + Ref.asStr(ref.get(result, "retMsg")));
            }
            Object list = ref.get(result, "item");
            if (list instanceof Collection<?> items) {
                for (Object item : items) {
                    Object info = ref.get(item, "fileInfo");
                    Object dir = ref.get(item, "folderInfo");
                    if (rows.length() >= want) break;
                    if (info != null) rows.put(tidyKernelFile(reflectItem(info)).put("type", "file"));
                    else if (dir != null) rows.put(reflectItem(dir).put("type", "folder"));
                    index++;
                }
            }
            allCount = Ref.asInt(ref.get(result, "allFileCount"));
            end = Ref.asBool(ref.get(result, "isEnd"));
            int next = Ref.asInt(ref.get(result, "nextIndex"));
            if (rows.length() >= want && index < next) {
                end = false; // 这一页没交完，下次从交到的那条接着翻
                break;
            }
            if (next <= index && !end) end = true;
            index = Math.max(index, next);
        }
        return new JSONObject().put("group", group).put("folder_id", folder)
                .put("all_file_count", allCount).put("is_end", end).put("next_index", index)
                .put("items", rows).put("source", "kernel");
    }

    /** 单个内核对象的字段导出；嵌套一层为止。 */
    private JSONObject reflectItem(Object o) throws Exception {
        JSONObject out = new JSONObject();
        for (Class<?> c = o.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(o);
                    if (v == null || v instanceof String || v instanceof Number || v instanceof Boolean) {
                        out.put(f.getName(), v == null ? null : v);
                    } else if (v instanceof Collection<?> col) {
                        out.put(f.getName(), new JSONArray(col.stream()
                                .map(x -> x == null ? null : String.valueOf(x)).toArray()));
                    } else if (v instanceof Map<?, ?> map) {
                        JSONObject m = new JSONObject();
                        for (Map.Entry<?, ?> e : map.entrySet()) {
                            m.put(String.valueOf(e.getKey()),
                                    e.getValue() == null ? null : String.valueOf(e.getValue()));
                        }
                        out.put(f.getName(), m);
                    } else {
                        out.put(f.getName(), String.valueOf(v));
                    }
                } catch (Throwable ignore) {
                    // 读不出的字段不导出
                }
            }
        }
        return out;
    }

    // -------------------------------------------------------- 群公告 / 群精华的读

    /**
     * 群公告列表：内核 {@code getGroupBulletinList} 在本机 9.3.75/9.3.80 上调用即段错误，改走
     * 客户端公告页自己的网页 CGI（web.qun.qq.com/announce/get_t_list），凭据本端自取。
     */
    private Object readGroupBulletins(long group, int count) throws Exception {
        if (group == 0) throw new IllegalArgumentException("missing guild_id");
        return QunWeb.bulletinList(webTicket(new JSONObject()), group, count);
    }

    /** 内核调用一律投到主 Looper 发起（服务是主线程亲和的），本线程继续等。 */
    private void onMain(Runnable task) {
        Looper main = Looper.getMainLooper();
        if (main != null && Looper.myLooper() != main) {
            new Handler(main).post(task);
        } else {
            task.run();
        }
    }

    /** 同步返回的内核方法（回调在别处的那些）：投到主线程调，等返回值。 */
    /**
     * 无返回值的内核方法：投到主线程发起后立即返回。用于 searchGroupFileByWord 这种
     * 结果从监听器回来的入口；参数类型由调用方显式给出，避免 int 被装箱成 Integer。
     */
    private void syncVoid(Object svc, String method, Class<?>[] types, Object... args) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        onMain(() -> {
            try {
                ref.callTyped(svc, method, types, args);
            } catch (Throwable t) {
                L.e("ExtraSvc " + method, t);
            } finally {
                done.countDown();
            }
        });
        done.await(TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    private int syncInt(Object svc, String method, Object... args) throws Exception {
        AtomicInteger out = new AtomicInteger(-1);
        CountDownLatch done = new CountDownLatch(1);
        onMain(() -> {
            try {
                out.set(Ref.asInt(ref.call(svc, method, args)));
            } catch (Throwable t) {
                L.e("ExtraSvc " + method, t);
            } finally {
                done.countDown();
            }
        });
        done.await(TIMEOUT_MS, TimeUnit.MILLISECONDS);
        return out.get();
    }

    private Object svc(String key) {
        switch (key) {
            case "msg": return qq.getMsgService();
            case "group": return qq.getGroupService();
            case "profile": return qq.getProfileService();
            case "buddy": return qq.getBuddyService();
            case "richmedia": return qq.getRichMediaService();
            case "search": return qq.getSearchService();
            case "collection": return qq.getCollectionService();
            default: return null;
        }
    }

    private static JSONObject opJson(QQClient.OpResult r) throws Exception {
        return new JSONObject().put("ok", r != null && r.ok())
                .put("code", r == null ? -1 : r.code)
                .put("msg", r == null ? "no result" : r.msg);
    }

    /** 同步返回的 Map 直接转 JSON（字段名是 uin/uid 这类普通串，不需要深度反射）。 */
    @SuppressWarnings("unchecked")
    private static JSONObject mapJson(Object map) throws Exception {
        JSONObject out = new JSONObject();
        if (map instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) map).entrySet())
                out.put(String.valueOf(e.getKey()), e.getValue() == null ? "" : String.valueOf(e.getValue()));
        }
        return out;
    }

}

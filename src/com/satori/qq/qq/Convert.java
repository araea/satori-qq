package com.satori.qq.qq;

import com.satori.qq.L;
import com.satori.qq.core.ApiError;
import com.satori.qq.core.MsgStore;
import com.satori.qq.core.Notices;
import java.io.File;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/** Converts between internal message segments and QQ NT MsgElement objects,
 *  and turns a received MsgRecord into an event object for the Satori hub. */
public final class Convert {
    private final Ref ref;
    private final QQClient qq;
    private final MsgStore store;

    public Convert(QQClient qq, MsgStore store) { this.qq = qq; this.ref = qq.ref; this.store = store; }

    // ---------------- internal segments -> QQ elements (for sending) ----------------

    /** message may be a JSONArray of segments or a plain String. */
    public List<Object> toElements(Object message, int chatType, long groupId) {
        ArrayList<Object> out = new ArrayList<>();
        JSONArray arr = normalize(message);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject seg = arr.optJSONObject(i);
            if (seg == null) continue;
            String type = seg.optString("type", "text");
            JSONObject d = seg.optJSONObject("data");
            if (d == null) d = new JSONObject();
            try {
                switch (type) {
                    case "text": addText(out, d.optString("text", "")); break;
                    case "at":   addAt(out, d, groupId); break;
                    case "face": addFace(out, d); break;
                    case "reply":addReply(out, d.optString("id", "")); break;
                    case "image": addImage(out, d); break;
                    case "json":  addArk(out, d.optString("data", d.optString("content", ""))); break;
                    case "lightapp": addArk(out, d.optString("content", d.optString("data", ""))); break;
                    case "mface": addMface(out, d); break;
                    case "poke":  addPoke(out, d); break;
                    case "contact": addArk(out, qq.extra().contactArk(d.optString("type"), d.optString("id")).getString("ark")); break;
            case "record":addRecord(out, d); break;
                    case "file":  addFile(out, d); break;
                    case "video": addVideo(out, d); break;
                    default:
                        String t = d.optString("text", "");
                        if (!t.isEmpty()) addText(out, t);
                        break;
                }
            } catch (Throwable e) {
                L.e("toElements seg " + type, e);
                if (e instanceof IllegalArgumentException iae) throw iae;
                if ("record".equals(type) || "video".equals(type) || "file".equals(type)
                        || "image".equals(type) || "mface".equals(type) || "face".equals(type)) {
                    throw (e instanceof RuntimeException failure) ? failure
                            : new IllegalStateException(type + " send failed", e);
                }
            }
        }
        if (out.isEmpty()) {
            boolean media = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject seg = arr.optJSONObject(i);
                if (seg == null) continue;
                String type = seg.optString("type", "");
                if ("image".equals(type) || "record".equals(type) || "video".equals(type)
                        || "file".equals(type)) media = true;
            }
            if (media) throw new IllegalStateException("media send produced no elements");
            if (arr.length() > 0) throw ApiError.badRequest("message elements produced nothing sendable");
            addText(out, "");
        }
        return out;
    }

    private JSONArray normalize(Object message) {
        if (message instanceof JSONArray array) return array;
        JSONArray a = new JSONArray();
        JSONObject seg = new JSONObject();
        try { seg.put("type", "text"); seg.put("data", new JSONObject().put("text", String.valueOf(message))); } catch (Exception ignore) {}
        a.put(seg);
        return a;
    }

    private Object newElement(int type) {
        Object e = ref.neu(QQClient.MSG_ELEMENT);
        ref.set(e, "elementType", type);
        return e;
    }

    private void addText(ArrayList<Object> out, String text) {
        Object e = newElement(1);
        Object t = ref.neu(QQClient.TEXT_ELEMENT);
        ref.set(t, "content", text == null ? "" : text);
        ref.set(e, "textElement", t);
        out.add(e);
    }

    /**
     * @ 某人：QQ 认的是 uid（{@code atNtUid}），只写号码的话服务端会把它降成一段普通文字，
     * 客户端里既点不开、也不会给对方提醒。新入群的人还没发过言，消息缓存里没有他的 uid，
     * 所以按 成员表缓存 → 资料服务 的顺序补齐——这两步都是本地调用，不会拖慢发送。
     */
    private void addAt(ArrayList<Object> out, JSONObject d, long groupId) {
        Object e = newElement(1);
        Object t = ref.neu(QQClient.TEXT_ELEMENT);
        String target = d.optString("qq", "");
        if ("all".equalsIgnoreCase(target)) {
            ref.set(t, "content", "@全体成员");
            ref.set(t, "atType", 1);
        } else {
            long uin = parseLong(target);
            String uid = uidForAt(groupId, uin);
            String name = atName(d, groupId, uin);
            ref.set(t, "content", "@" + (name.isEmpty() ? target : name));
            ref.set(t, "atType", 2);
            ref.set(t, "atUid", uin);
            if (!uid.isEmpty()) {
                ref.set(t, "atNtUid", uid);
            } else {
                L.w("at " + uin + " 没解析出 uid，QQ 只会画出普通文字");
            }
        }
        ref.set(e, "textElement", t);
        out.add(e);
    }

    /** 号码找 uid：消息缓存 → 群成员表（只读内存）→ 资料服务。 */
    private String uidForAt(long groupId, long uin) {
        if (uin == 0) return "";
        String uid = store.uidOf(uin);
        if (uid != null && !uid.isEmpty()) return uid;
        if (groupId != 0) {
            uid = qq.cachedGroupMemberUid(groupId, uin);
            if (!uid.isEmpty()) {
                store.learnUid(uin, uid);
                return uid;
            }
        }
        uid = qq.resolveUid(uin);
        if (uid != null && !uid.isEmpty()) store.learnUid(uin, uid);
        return uid == null ? "" : uid;
    }

    /** @ 后面跟的名字：调用方给了就用，否则从成员表、资料服务里拿；都没有就留空（退回号码）。 */
    private String atName(JSONObject d, long groupId, long uin) {
        String given = d.optString("name", "").trim();
        if (!given.isEmpty()) return given;
        if (groupId != 0) {
            Object member = qq.cachedGroupMember(groupId, null, uin);
            String card = member == null ? "" : Ref.asStr(ref.getOrNull(member, "cardName"));
            if (!card.isEmpty()) return card;
            String nick = member == null ? "" : Ref.asStr(ref.getOrNull(member, "nick"));
            if (!nick.isEmpty()) return nick;
        }
        Object core = qq.getCoreInfo(uin);
        String nick = core == null ? "" : Ref.asStr(ref.getOrNull(core, "nick"));
        return nick == null ? "" : nick;
    }

    /**
     * 表情 -> KELEMTYPEFACE(6)。
     *
     * <p>`faceType` 决定 QQ 怎么画（取值见 NapCat 的 `FaceType`）：1 老表情、2 常规表情、
     * **3 动画贴纸（骰子/猜拳这种整条放大的超级表情）**、4 Lottie、5 可变 poke。
     * 默认值按 NapCat 的选法：id &lt; 222 走老表情（1），222 及以上走常规表情（2）——以前一律
     * 发 1，id 大于 222 的那些表情在 QQ 里是画不出来的。
     *
     * <p>组超级表情光有 `faceType=3` 不够：还要带贴纸身份（`packId` / `stickerId` /
     * `stickerType` / `sourceType` / `faceText`），内核才会按大表情发出去。字段名与取值照抄
     * NapCat 的 `packages/napcat-onebot/api/msg.ts` 里 dice / rps 两个段。
     */
    private void addFace(ArrayList<Object> out, JSONObject d) {
        Object e = newElement(6);
        Object f = ref.neu("com.tencent.qqnt.kernel.nativeinterface.FaceElement");
        int fid = (int) parseLong(d.optString("id", "0"));
        int type = d.optInt("face_type", fid >= 222 ? 2 : 1);
        ref.set(f, "faceIndex", fid);
        ref.set(f, "faceType", type <= 0 ? 1 : type);
        if (d.has("face_text")) ref.set(f, "faceText", d.optString("face_text", ""));
        if (d.has("pack_id")) ref.set(f, "packId", d.optString("pack_id", ""));
        if (d.has("sticker_id")) ref.set(f, "stickerId", d.optString("sticker_id", ""));
        if (d.has("sticker_type")) ref.set(f, "stickerType", Integer.valueOf(d.optInt("sticker_type", 0)));
        if (d.has("source_type")) ref.set(f, "sourceType", Integer.valueOf(d.optInt("source_type", 0)));
        ref.set(e, "faceElement", f);
        out.add(e);
    }

    private static final String ARK_ELEMENT = "com.tencent.qqnt.kernel.nativeinterface.ArkElement";
    private static final String LINK_INFO = "com.tencent.qqnt.kernel.nativeinterface.LinkInfo";
    private static final String MARKET_FACE_ELEMENT = "com.tencent.qqnt.kernel.nativeinterface.MarketFaceElement";
    private static final String FACE_ELEMENT = "com.tencent.qqnt.kernel.nativeinterface.FaceElement";
    private static final String MULTI_FORWARD_ELEMENT =
            "com.tencent.qqnt.kernel.nativeinterface.MultiForwardMsgElement";

    /**
     * Merge-forward card -> KELEMTYPEMULTIFORWARD(16). Android QQNT opens via getMultiMsg using
     * resId + fileName; xmlContent on this version is the multimsg JSON (not the old serviceID=35 XML).
     */
    public List<Object> toMultiForward(String xmlContent, String resId, String fileName) {
        ArrayList<Object> out = new ArrayList<>();
        addMultiForward(out, xmlContent, resId, fileName);
        return out;
    }

    public List<Object> toStructLongMsg(String xmlContent, String resId) {
        ArrayList<Object> out = new ArrayList<>();
        addStructLongMsg(out, xmlContent, resId);
        return out;
    }

    private void addMultiForward(ArrayList<Object> out, String xmlContent, String resId, String fileName) {
        String xml = xmlContent == null ? "" : xmlContent;
        String id = resId == null ? "" : resId;
        String name = fileName == null ? "" : fileName;
        try {
            Object e = newElement(16);
            Object mf = ref.neu(MULTI_FORWARD_ELEMENT, xml, id, name);
            ref.set(e, "multiForwardMsgElement", mf);
            out.add(e);
            return;
        } catch (Throwable t) {
            L.e("addMultiForward", t);
        }
        try {
            Object e = newElement(16);
            Object mf = ref.neu(MULTI_FORWARD_ELEMENT);
            ref.set(mf, "xmlContent", xml);
            ref.set(mf, "resId", id);
            ref.set(mf, "fileName", name);
            ref.set(e, "multiForwardMsgElement", mf);
            out.add(e);
        } catch (Throwable t2) {
            L.e("addMultiForward fallback", t2);
        }
    }

    private static final String STRUCT_LONG_ELEMENT =
            "com.tencent.qqnt.kernel.nativeinterface.StructLongMsgElement";

    private void addStructLongMsg(ArrayList<Object> out, String xmlContent, String resId) {
        String xml = xmlContent == null ? "" : xmlContent;
        String id = resId == null ? "" : resId;
        try {
            Object e = newElement(13);
            Object sl = ref.neu(STRUCT_LONG_ELEMENT, xml, id);
            ref.set(e, "structLongMsgElement", sl);
            out.add(e);
        } catch (Throwable t) {
            L.e("addStructLongMsg", t);
            try {
                Object e = newElement(13);
                Object sl = ref.neu(STRUCT_LONG_ELEMENT);
                ref.set(sl, "xmlContent", xml);
                ref.set(sl, "resId", id);
                ref.set(e, "structLongMsgElement", sl);
                out.add(e);
            } catch (Throwable t2) {
                L.e("addStructLongMsg fallback", t2);
            }
        }
    }

    /** JSON / lightapp ark card -> KELEMTYPEARKSTRUCT(10). */
    private void addArk(ArrayList<Object> out, String json) {
        if (json == null || json.isEmpty()) return;
        try {
            Object e = newElement(10);
            Object ark = ref.neuTyped(ARK_ELEMENT,
                    new Class[]{String.class, ref.cls(LINK_INFO), Integer.class},
                    new Object[]{json, null, 0});
            ref.set(e, "arkElement", ark);
            out.add(e);
        } catch (Throwable t) {
            L.e("addArk", t);
            // fallback: default ctor + set field
            try {
                Object e = newElement(10);
                Object ark = ref.neu(ARK_ELEMENT);
                ref.set(ark, "bytesData", json);
                ref.set(e, "arkElement", ark);
                out.add(e);
            } catch (Throwable t2) { L.e("addArk fallback", t2); }
        }
    }

    /** Market face (商城表情) -> KELEMTYPEMARKETFACE(11). */
    private void addMface(ArrayList<Object> out, JSONObject d) {
        String emojiId = optAny(d, "emoji_id", "emojiId", "id");
        if (emojiId.isEmpty()) throw ApiError.badRequest("mface requires non-empty emoji_id");
        long pkgId = parseLong(optAny(d, "emoji_package_id", "emojiPackageId", "package_id"));
        String key = optAny(d, "key");
        String summary = optAny(d, "summary", "face_name", "faceName");
        if (summary.isEmpty()) summary = "[表情]";
        try {
            Object e = newElement(11);
            Object mf = ref.neu(MARKET_FACE_ELEMENT);
            ref.set(mf, "emojiId", emojiId);
            ref.set(mf, "emojiPackageId", (int) pkgId);
            ref.set(mf, "key", key);
            ref.set(mf, "faceName", summary);
            ref.set(e, "marketFaceElement", mf);
            out.add(e);
        } catch (Throwable t) {
            L.e("addMface", t);
            throw (t instanceof RuntimeException failure) ? failure
                    : new IllegalStateException("mface element build failed", t);
        }
    }

    private static String optAny(JSONObject d, String... keys) {
        for (String k : keys) {
            Object v = d.opt(k);
            if (v == null || v == JSONObject.NULL) continue;
            String s = String.valueOf(v).trim();
            if (!s.isEmpty() && !"null".equals(s)) return s;
        }
        return "";
    }

    /** Poke (戳一戳) as a FaceElement -> KELEMTYPEFACE(6). */
    private void addPoke(ArrayList<Object> out, JSONObject d) {
        try {
            Object e = newElement(6);
            Object f = ref.neu(FACE_ELEMENT);
            int type = (int) parseLong(d.optString("type", d.optString("id", "1")));
            ref.set(f, "faceType", 5);
            ref.set(f, "faceIndex", 0);
            ref.set(f, "pokeType", Integer.valueOf(type));
            ref.set(f, "pokeStrength", Integer.valueOf(0));
            ref.set(e, "faceElement", f);
            out.add(e);
        } catch (Throwable t) { L.e("addPoke", t); }
    }

    private void addImage(ArrayList<Object> out, JSONObject d) {
        String file = d.optString("file", "");
        String url = d.optString("url", "");
        File f = Media.resolve(file, url);
        if (f == null) throw new IllegalStateException("image send failed: unresolved " + clipSpec(file, url));
        Object msgService = qq.getMsgService();
        if (msgService == null) throw new IllegalStateException("image send failed: no msgService");
        Object elem = Media.buildPicElement(ref, msgService, f,
                d.optInt("sub_type", 0), d.optString("summary", ""));
        if (elem != null) out.add(elem);
        else throw new IllegalStateException("image send failed: buildPicElement " + f.getName());
    }

    private static String clipSpec(String file, String url) {
        String s = (file != null && !file.isEmpty()) ? file : (url == null ? "" : url);
        if (s.length() > 96) s = s.substring(0, 96) + "...";
        return s.replace('\n', ' ');
    }

    private void addRecord(ArrayList<Object> out, JSONObject d) {
        File f = Media.prepareVoice(ref, Media.resolve(d.optString("file", ""), d.optString("url", "")));
        Object msgService = qq.getMsgService();
        Object elem = (f != null && msgService != null) ? Media.buildPttElement(ref, msgService, f) : null;
        if (elem != null) out.add(elem);
        else throw new IllegalStateException("record transcode/send failed");
    }

    private void addFile(ArrayList<Object> out, JSONObject d) {
        File f = Media.resolve(d.optString("file", ""), d.optString("url", ""));
        Object msgService = qq.getMsgService();
        Object elem = (f != null && msgService != null)
                ? Media.buildFileElement(ref, msgService, f, d.optString("name", "")) : null;
        if (elem != null) out.add(elem);
        else throw new IllegalStateException("file send failed");
    }

    private void addVideo(ArrayList<Object> out, JSONObject d) {
        File f = Media.resolve(d.optString("file", ""), d.optString("url", ""));
        Object msgService = qq.getMsgService();
        Object elem = (f != null && msgService != null) ? Media.buildVideoElement(ref, msgService, f) : null;
        if (elem != null) out.add(elem);
        else throw new IllegalStateException("video send failed");
    }

    private void addReply(ArrayList<Object> out, String id) {
        MsgStore.Rec r = store.resolve(id);
        if (r == null) return;
        Object e = newElement(7);
        Object rp = ref.neu("com.tencent.qqnt.kernel.nativeinterface.ReplyElement");
        ref.set(rp, "replayMsgSeq", r.msgSeq);
        ref.set(rp, "replayMsgId", r.msgId);
        if (r.senderUid != null && !r.senderUid.isEmpty()) ref.set(rp, "senderUidStr", r.senderUid);
        ref.set(e, "replyElement", rp);
        out.add(e);
    }

    // ---------------- QQ MsgRecord -> Satori/internal event ----------------

    /** queryMsgs returns QueriedMsgInfo { msgRecord, msgAbstract }; unwrap before field reads. */
    public static Object unwrapRecord(Object rec) {
        if (rec == null) return null;
        String name = rec.getClass().getSimpleName();
        if (name == null || (!name.contains("Queried") && !name.contains("Query"))) return rec;
        try {
            Field f = rec.getClass().getDeclaredField("msgRecord");
            f.setAccessible(true);
            Object inner = f.get(rec);
            if (inner != null) return inner;
        } catch (Throwable ignore) {}
        return rec;
    }

    /** Returns a message event JSONObject, or null if it should be skipped. */
    public JSONObject recordToEvent(Object rec, long selfUin) {
        rec = unwrapRecord(rec);
        if (rec == null) return null;
        int chatType = Ref.asInt(ref.get(rec, "chatType"));
        if (chatType != QQClient.CT_C2C && chatType != QQClient.CT_GROUP) return null;

        long msgId = ref.getLong(rec, "msgId");
        long msgSeq = ref.getLong(rec, "msgSeq");
        long peerUin = ref.getLong(rec, "peerUin");
        long senderUin = ref.getLong(rec, "senderUin");
        String senderUid = Ref.asStr(ref.get(rec, "senderUid"));
        String peerUid = Ref.asStr(ref.get(rec, "peerUid"));
        String nick = Ref.asStr(ref.get(rec, "sendNickName"));
        String card = Ref.asStr(ref.get(rec, "sendMemberName"));
        long msgTime = ref.getLong(rec, "msgTime");
        if (msgTime > 10_000_000_000L) msgTime /= 1000L;

        store.learnUid(senderUin, senderUid);

        boolean grayOnly = grayTipOnly(rec);
        JSONObject notice = noticeFromRecord(rec, selfUin, chatType, peerUin, peerUid,
                senderUin, senderUid, msgId, msgSeq, msgTime);
        if (notice != null) {
            String kind = notice.optString("notice_type", "");
            boolean recall = "group_recall".equals(kind) || "friend_recall".equals(kind);
            // 撤回通知里的 qq_msg_id 属于被撤原消息，不能被灰条记录自己的
            // msgId 覆盖；否则防撤回拿着一个永远不存在的 id 找原文。
            if (msgId != 0 && !recall && !notice.has("qq_msg_id")) {
                try { notice.put("qq_msg_id", msgId); } catch (Exception ignore) {}
            }
            return notice;
        }
        // Unparsed gray tip / empty system record must not become message-created.
        if (grayOnly) return null;

        // Include messages typed in this QQ client. Bot-originated echoes are
        // 手打自消息会进 Koishi；message.create 回声由 SatoriHub.outboundMsgIds 拦截。

        Object elements = ref.get(rec, "elements");
        JSONArray segs = new JSONArray();
        StringBuilder raw = new StringBuilder();
        String resourcePeer = chatType == QQClient.CT_GROUP ? String.valueOf(peerUin) : peerUid;
        parseElements(elements, segs, raw, chatType, resourcePeer, msgId);
        boolean officialElement = hasOfficialElements(elements);
        // 诊断串过去无条件拼、还反复扫元素表；它没有读取方，删掉后每条消息少一次
        // 完整的 peekPlainText 与几次字符串拼接。
        String peek = "";
        if (segs.length() == 0 || raw.length() == 0) peek = peekPlainText(elements);
        if (segs.length() == 0 && !peek.isEmpty()) {
            seg(segs, "text", "text", peek);
            raw.append(peek);
        }
        if (raw.length() == 0 && !peek.isEmpty()) raw.append(peek);
        if (segs.length() == 0 && senderUin == 0) return null;

        MsgStore.Rec sr = new MsgStore.Rec();
        sr.chatType = chatType; sr.peerUin = peerUin; sr.peerUid = peerUid;
        sr.msgId = msgId; sr.msgSeq = msgSeq; sr.msgTime = msgTime;
        sr.senderUin = senderUin; sr.senderUid = senderUid;
        sr.msgRecord = rec;
        if (raw.length() > 0) {
            sr.content = raw.toString();
            sr.contentIsElements = false;
        }
        int obId = store.put(sr);

        try {
            JSONObject ev = new JSONObject();
            long when = msgTime > 0 ? msgTime : System.currentTimeMillis() / 1000;
            ev.put("time", when);
            ev.put("msg_time", String.valueOf(when));
            ev.put("self_id", selfUin);
            ev.put("post_type", "message");
            ev.put("message_id", msgId != 0 ? String.valueOf(msgId) : String.valueOf(obId));
            ev.put("store_id", obId);
            if (msgId != 0) ev.put("qq_msg_id", msgId);
            ev.put("user_id", senderUin);
            // 标准事件显式标记腾讯官方机器人。识别依据同时覆盖：
            // 1) openim/2854/3889 等已知账号段（部分 QQ 版本只提供 senderUid 或数字 UIN）；
            // 2) 消息体本身就是官方机器人专属元素（markdown 卡片元素 14 / 内联键盘 17），
            //    这样新分配的机器人号段（例如 40xx 段）也不会漏标，宿主与插件无需猜测平台字段。
            String officialUid = senderUid == null ? "" : senderUid.toLowerCase(Locale.ROOT);
            boolean officialBot = officialUid.startsWith("openim")
                    || officialUid.startsWith("2854")
                    || officialUid.startsWith("3889")
                    || String.valueOf(senderUin).startsWith("2854")
                    || String.valueOf(senderUin).startsWith("3889")
                    || officialElement;
            if (officialBot) ev.put("user_official", true);
            ev.put("message", segs);
            ev.put("raw_message", raw.toString());
            ev.put("font", 0);
            ev.put("message_seq", msgSeq);
            JSONObject sender = new JSONObject();
            sender.put("user_id", senderUin);
            sender.put("nickname", nick == null ? "" : nick);
            if (chatType == QQClient.CT_GROUP) {
                ev.put("message_type", "group");
                ev.put("sub_type", "normal");
                ev.put("group_id", peerUin);
                sender.put("card", card == null ? "" : card);
                sender.put("role", senderRole(rec, peerUin, senderUin));
            } else {
                ev.put("message_type", "private");
                ev.put("sub_type", "friend");
                // For a locally sent C2C message senderUin is self, while peerUin is
                // the conversation target. Keep the channel address independent of author.
                ev.put("peer_id", peerUin);
            }
            ev.put("sender", sender);
            return ev;
        } catch (Throwable e) {
            L.e("recordToEvent", e);
            return null;
        }
    }

    private boolean grayTipOnly(Object rec) {
        Object elements = ref.get(rec, "elements");
        if (!(elements instanceof List<?> items)) return false;
        boolean gray = false;
        for (Object e : items) {
            if (e == null) continue;
            int et = Ref.asInt(ref.get(e, "elementType"));
            if (et == 8) gray = true;
            else return false;
        }
        return gray;
    }

    private String senderRole(Object rec, long groupId, long senderUin) {
        // 账号自己：群资料里的身份由内核推送维护，最准。
        if (senderUin != 0 && String.valueOf(senderUin).equals(qq.selfUin())) {
            String own = qq.ownRole(groupId);
            if (!own.isEmpty()) return own;
        }
        String cached = store.roleOf(groupId, senderUin);
        if (!cached.isEmpty()) return cached;
        // roleType/roleId in 9.3.60 describe guild/channel roles, not the sender's
        // group membership. Using them here turns every group sender into MEMBER.
        for (String field : new String[]{"senderRoleType", "senderRole"}) {
            Object v = ref.getOrNull(rec, field);
            if (v == null) continue;
            String mapped = mapRole(v);
            if (!mapped.isEmpty()) {
                store.learnRole(groupId, senderUin, mapped);
                return mapped;
            }
        }
        String senderUid = Ref.asStr(ref.getOrNull(rec, "senderUid"));
        String mapped = qq.cachedGroupMemberRole(groupId, senderUid, senderUin);
        if (!mapped.isEmpty()) {
            store.learnRole(groupId, senderUin, mapped);
            return mapped;
        }
        qq.warmGroupMembersAsync(groupId);
        // 成员表还没拉下来：说不准，不冒充「普通成员」（Codec 不带 roles，由接收方自己查）。
        return "";
    }

    public static String mapRole(Object v) {
        if (v == null) return "";
        if (v instanceof Number) {
            // Some older senderRole fields expose MemberRole by ordinal.
            int role = ((Number) v).intValue();
            if (role == 4) return "owner";
            if (role == 3) return "admin";
            if (role == 2) return "member";
            return "";
        }
        String name = "";
        try {
            if (v.getClass().isEnum()) name = ((Enum<?>) v).name();
        } catch (Throwable ignore) {}
        if (name.isEmpty()) name = String.valueOf(v);
        String n = name.toUpperCase(Locale.ROOT);
        if (n.contains("OWNER")) return "owner";
        if (n.contains("ADMIN")) return "admin";
        if (n.contains("MEMBER")) return "member";
        return "";
    }

    /** 官方机器人专属消息元素：markdown 卡片(14) 与只读内联键盘(17)。 */
    private boolean hasOfficialElements(Object elements) {
        if (!(elements instanceof List<?> items)) return false;
        for (Object e : items) {
            if (e == null) continue;
            try {
                int et = Ref.asInt(ref.get(e, "elementType"));
                if (et == 14 || et == 17) return true;
                if (ref.getOrNull(e, "markdownElement") != null
                        || ref.getOrNull(e, "inlineKeyboardElement") != null) return true;
            } catch (Throwable ignore) {}
        }
        return false;
    }

    /** Same field reads as QQClient.sampleRecord; used when parseElements yields nothing. */
    private String peekPlainText(Object elements) {
        if (!(elements instanceof List<?> items)) return "";
        StringBuilder sb = new StringBuilder();
        for (Object e : items) {
            if (e == null) continue;
            try {
                if (Ref.asInt(ref.get(e, "elementType")) != 1) continue;
                Object t = ref.get(e, "textElement");
                String c = t == null ? "" : Ref.asStr(ref.get(t, "content"));
                if (c != null && !c.isEmpty()) sb.append(c);
            } catch (Throwable ignore) {}
        }
        return sb.toString();
    }

    private void parseElements(Object elements, JSONArray segs, StringBuilder raw,
                               int chatType, String peerUid, long msgId) {
        if (!(elements instanceof List<?> elementsList)) return;
        List<?> list = elementsList;
        for (Object e : list) {
            if (e == null) continue;
            try {
                int et = Ref.asInt(ref.get(e, "elementType"));
                switch (et) {
                    case 1: { // text / at
                        Object t = null;
                        try { t = ref.get(e, "textElement"); } catch (Throwable ignore) {}
                        String content = "";
                        int atType = 0;
                        long atUin = 0;
                        if (t != null) {
                            try { content = Ref.asStr(ref.get(t, "content")); } catch (Throwable ignore) {}
                            try { atType = Ref.asInt(ref.get(t, "atType")); } catch (Throwable ignore) {}
                            try { atUin = Ref.asLong(ref.get(t, "atUid")); } catch (Throwable ignore) {}
                        }
                        if (atType != 0) {
                            if (atType == 1 || atUin == 0) {
                                seg(segs, "at", "qq", "all");
                                raw.append("[CQ:at,qq=all]");
                            } else {
                                seg(segs, "at", "qq", String.valueOf(atUin));
                                raw.append("[CQ:at,qq=").append(atUin).append("]");
                            }
                        }
                        if (content != null && !content.isEmpty()) {
                            seg(segs, "text", "text", content);
                            raw.append(content);
                        }
                        break;
                    }
                    case 6: { // face
                        Object f = ref.get(e, "faceElement");
                        int fid = Ref.asInt(ref.get(f, "faceIndex"));
                        seg(segs, "face", "id", String.valueOf(fid));
                        raw.append("[CQ:face,id=").append(fid).append("]");
                        break;
                    }
                    case 2: { // pic
                        Object p = ref.get(e, "picElement");
                        String md5 = Ref.asStr(ref.get(p, "md5HexStr"));
                        String url = normalizeUrl(safeStr(p, "originImageUrl"));
                        String path = safeStr(p, "sourcePath");
                        String file = md5.isEmpty() ? safeStr(p, "fileName") : (md5 + ".image");
                        String name = safeStr(p, "fileName");
                        long size = Ref.asLong(ref.get(p, "fileSize"));
                        // picSubType 1 is a saved/custom sticker (「动画表情」); without it a
                        // sticker and a screenshot arrive as the same bare <img>.
                        int picSubType = Ref.asInt(ref.get(p, "picSubType"));
                        String summary = safeStr(p, "summary");
                        file = store.putResource("image", file, path, url, name, size);
                        attachResource(file, e, p, chatType, peerUid, msgId);
                        JSONObject d = new JSONObject();
                        try {
                            d.put("file", file);
                            if (!url.isEmpty()) d.put("url", url);
                            if (!path.isEmpty()) d.put("path", path);
                            if (size > 0) d.put("file_size", size);
                            if (picSubType != 0) d.put("sub_type", picSubType);
                            if (!summary.isEmpty()) d.put("summary", summary);
                        } catch (Exception ignore) {}
                        segObj(segs, "image", d);
                        raw.append("[CQ:image,file=").append(file).append("]");
                        break;
                    }
                    case 7: { // reply
                        Object rp = ref.get(e, "replyElement");
                        long seq = Ref.asLong(ref.get(rp, "replayMsgSeq"));
                        // A quoted message must be addressed by its QQ NT msgId: msgSeq is only a
                        // history cursor, and message.get / message.delete resolve by msgId. Fall
                        // back to the in-process record for the seq, then to the seq itself.
                        long quoted = ref.getLong(rp, "replayMsgId");
                        if (quoted == 0) {
                            MsgStore.Rec parent = store.findByPeerSeq(chatType, 0, peerUid, seq);
                            if (parent != null) quoted = parent.msgId;
                        }
                        String rid = String.valueOf(quoted != 0 ? quoted : seq);
                        seg(segs, "reply", "id", rid);
                        raw.append("[CQ:reply,id=").append(rid).append("]");
                        break;
                    }
                    case 3: { // file
                        Object f = ref.get(e, "fileElement");
                        String name = safeStr(f, "fileName");
                        String path = safeStr(f, "filePath");
                        String url = firstNonEmpty(safeStr(f, "fileUrl"), safeStr(f, "url"));
                        long size = Ref.asLong(ref.get(f, "fileSize"));
                        String file = firstNonEmpty(safeStr(f, "fileUuid"), safeStr(f, "fileSubId"));
                        file = store.putResource("file", file, path, url, name, size);
                        attachResource(file, e, f, chatType, peerUid, msgId);
                        JSONObject d = new JSONObject();
                        d.put("file", file);
                        d.put("file_id", file);
                        d.put("name", name);
                        if (!path.isEmpty()) d.put("path", path);
                        if (!url.isEmpty()) d.put("url", url);
                        d.put("size", size);
                        if (size > 0) d.put("file_size", size);
                        segObj(segs, "file", d);
                        raw.append("[CQ:file,file=").append(d.optString("file")).append("]");
                        break;
                    }
                    case 4: { // record / ptt
                        Object ptt = ref.get(e, "pttElement");
                        JSONObject d = new JSONObject();
                        String file = safeStr(ptt, "fileUuid");
                        if (file.isEmpty()) file = safeStr(ptt, "fileName");
                        String path = safeStr(ptt, "filePath");
                        String url = firstNonEmpty(safeStr(ptt, "originPttUrl"), safeStr(ptt, "fileUrl"));
                        long size = Ref.asLong(ref.get(ptt, "fileSize"));
                        file = store.putResource("record", file, path, url, safeStr(ptt, "fileName"), size);
                        attachResource(file, e, ptt, chatType, peerUid, msgId);
                        d.put("file", file);
                        if (!path.isEmpty()) d.put("path", path);
                        if (!url.isEmpty()) d.put("url", url);
                        d.put("duration", Ref.asInt(ref.get(ptt, "duration")));
                        segObj(segs, "record", d);
                        raw.append("[CQ:record,file=").append(file).append("]");
                        break;
                    }
                    case 5: { // video
                        Object v = ref.get(e, "videoElement");
                        JSONObject d = new JSONObject();
                        String file = firstNonEmpty(safeStr(v, "fileUuid"),
                                firstNonEmpty(safeStr(v, "videoMd5"), safeStr(v, "fileName")));
                        String path = safeStr(v, "filePath");
                        String url = firstNonEmpty(safeStr(v, "fileUrl"), safeStr(v, "videoUrl"));
                        long size = Ref.asLong(ref.get(v, "fileSize"));
                        String name = safeStr(v, "fileName");
                        file = store.putResource("video", file, path, url, name, size);
                        attachResource(file, e, v, chatType, peerUid, msgId);
                        d.put("file", file);
                        d.put("file_id", file);
                        if (!path.isEmpty()) d.put("path", path);
                        if (!url.isEmpty()) d.put("url", url);
                        if (size > 0) d.put("file_size", size);
                        segObj(segs, "video", d);
                        raw.append("[CQ:video,file=").append(file).append("]");
                        break;
                    }
                    case 10: { // ark/json card; multimsg ark is still a merge-forward
                        Object ark = ref.get(e, "arkElement");
                        String data = safeStr(ark, "bytesData");
                        String resid = multimsgResId(data);
                        if (resid != null || multimsgRoot(data) != null) {
                            JSONObject d = new JSONObject();
                            // Native multiForwardMsg cards can omit resid after the kernel rewrites
                            // element 16 to ark element 10. getMultiMsg still resolves them by msgId.
                            d.put("id", resid != null ? resid : nativeForwardId(msgId));
                            d.put("content", data);
                            d.put("element_type", 10);
                            String fn = multimsgFileName(data);
                            if (fn != null) d.put("filename", fn);
                            segObj(segs, "forward", d);
                            raw.append("[转发消息]");
                        } else {
                            seg(segs, "json", "data", data);
                            raw.append("[CQ:json,data=").append(data).append("]");
                        }
                        break;
                    }
                    case 13: { // struct long msg
                        Object sl = ref.get(e, "structLongMsgElement");
                        String id = safeStr(sl, "resId");
                        JSONObject d = new JSONObject();
                        d.put("id", id);
                        String xml = safeStr(sl, "xmlContent");
                        if (!xml.isEmpty()) d.put("content", xml);
                        d.put("element_type", 13);
                        segObj(segs, "forward", d);
                        raw.append("[转发消息]");
                        break;
                    }
                    case 16: { // native merge-forward
                        Object mf = ref.get(e, "multiForwardMsgElement");
                        String id = safeStr(mf, "resId");
                        JSONObject d = new JSONObject();
                        String xml = safeStr(mf, "xmlContent");
                        if (id.isEmpty()) {
                            String fromJson = multimsgResId(xml);
                            if (fromJson != null) id = fromJson;
                        }
                        if (id.isEmpty()) id = nativeForwardId(msgId);
                        d.put("id", id);
                        if (!xml.isEmpty()) d.put("content", xml);
                        String fileName = safeStr(mf, "fileName");
                        if (fileName.isEmpty()) fileName = multimsgFileName(xml);
                        if (fileName != null && !fileName.isEmpty()) d.put("filename", fileName);
                        d.put("element_type", 16);
                        segObj(segs, "forward", d);
                        raw.append("[转发消息]");
                        break;
                    }
                    case 12: { // QQ wallet (红包/转账); display only, never expose payment credentials
                        Object wallet = ref.get(e, "walletElement");
                        if (wallet == null) break;
                        Object sender = ref.get(wallet, "sender");
                        Object receiver = ref.get(wallet, "receiver");
                        String label = walletLabel(safeStr(wallet, "name"),
                                safeStr(sender, "title"), safeStr(receiver, "title"));
                        seg(segs, "text", "text", label);
                        raw.append(label);
                        break;
                    }
                    case 11: { // market face
                        Object mf = ref.get(e, "marketFaceElement");
                        JSONObject d = new JSONObject();
                        d.put("emoji_id", safeStr(mf, "emojiId"));
                        d.put("emoji_package_id", Ref.asInt(ref.get(mf, "emojiPackageId")));
                        d.put("key", safeStr(mf, "key"));
                        d.put("summary", safeStr(mf, "faceName"));
                        segObj(segs, "mface", d);
                        raw.append("[商城表情]");
                        break;
                    }
                    case 14: { // QQ official bot markdown card
                        String content = RichText.markdown(ref, e);
                        if (!content.isEmpty()) {
                            seg(segs, "text", "text", content);
                            raw.append(content);
                        }
                        break;
                    }
                    case 17: { // read-only inline keyboard labels
                        String labels = RichText.keyboard(ref, e);
                        if (!labels.isEmpty()) {
                            if (raw.length() > 0 && raw.charAt(raw.length() - 1) != '\n') {
                                seg(segs, "text", "text", "\n");
                                raw.append('\n');
                            }
                            String text = "按钮: " + labels;
                            seg(segs, "text", "text", text);
                            raw.append(text);
                        }
                        break;
                    }
                    default:
                        L.w("unparsed elementType=" + et);
                        break;
                }
            } catch (Throwable ex) {
                L.e("parseElements", ex);
            }
        }
    }

    /**
     * Gray-tip MsgRecord → notice, or null if this is a normal chat message.
     * elementType 8 = grayTip; sub 1 revoke / 4 group / 17 json (poke 1061, member join 1022).
     */
    public JSONObject noticeFromRecord(Object rec, long selfUin, int chatType, long peerUin,
                                       String peerUid, long senderUin, String senderUid,
                                       long msgId, long msgSeq, long msgTime) {
        Object elements = ref.get(rec, "elements");
        if (!(elements instanceof List<?> items)) return null;
        for (Object e : items) {
            if (e == null) continue;
            if (Ref.asInt(ref.get(e, "elementType")) != 8) continue;
            Object gray = ref.get(e, "grayTipElement");
            if (gray == null) continue;
            try {
                JSONObject n = grayToNotice(gray, selfUin, chatType, peerUin, senderUin,
                        senderUid, msgId, msgSeq, msgTime);
                if (n != null) return n;
            } catch (Throwable t) {
                L.e("grayTip notice", t);
            }
        }
        return null;
    }

    private JSONObject grayToNotice(Object gray, long selfUin, int chatType, long peerUin,
                                    long senderUin, String senderUid, long msgId, long msgSeq,
                                    long msgTime) throws Exception {
        int sub = Ref.asInt(ref.get(gray, "subElementType"));
        long time = msgTime > 0 ? msgTime : System.currentTimeMillis() / 1000;
        boolean group = chatType == QQClient.CT_GROUP;
        String jsonStr = "";
        String busi = "";
        String xml = "";

        if (sub == 1 || ref.get(gray, "revokeElement") != null) {
            Object rev = ref.get(gray, "revokeElement");
            if (rev == null && sub != 1) return null;
            String opUid = rev == null ? "" : Ref.asStr(ref.get(rev, "operatorUid"));
            long operator = resolvePerson(opUid);
            if (operator == 0) operator = senderUin;
            if (opUid != null && !opUid.isEmpty() && operator != 0) store.learnUid(operator, opUid);
            if (rev != null) {
                String origSender = firstNonEmpty(
                        Ref.asStr(ref.getOrNull(rev, "origMsgSenderUid")),
                        Ref.asStr(ref.getOrNull(rev, "senderUid")));
                long su = resolvePerson(origSender);
                if (su != 0) senderUin = su;
            }
            long recalled = 0;
            long revSeq = msgSeq;
            if (rev != null) {
                for (String f : new String[]{"msgId", "origMsgId", "recallMsgId", "recalledMsgId",
                        "referencedMsgId"}) {
                    recalled = Ref.asLong(ref.getOrNull(rev, f));
                    if (recalled != 0) break;
                }
                long s = Ref.asLong(ref.getOrNull(rev, "msgSeq"));
                if (s != 0) revSeq = s;
            }
            // 读不到原 msgId 时保持未知，由 Inbound 按 revSeq 短退避恢复。
            // 灰条自己的 msgId 是另一条记录，绝不能拿来冒充被撤消息。
            long pubId = recalled;
            MsgStore.Rec known = pubId != 0 ? store.getByMsgId(pubId) : null;
            if (known == null && revSeq != 0)
                known = store.findByPeerSeq(chatType, peerUin, null, revSeq);
            if (known != null) {
                if (known.msgId != 0) pubId = known.msgId;
                if (known.senderUin != 0) senderUin = known.senderUin;
            }
            int obId = pubId != 0 ? store.idOfMsgId(pubId) : 0;
            if (obId == 0 && pubId != 0) {
                MsgStore.Rec sr = new MsgStore.Rec();
                sr.chatType = chatType;
                sr.peerUin = peerUin;
                sr.msgId = pubId;
                sr.msgSeq = revSeq;
                sr.senderUin = senderUin;
                sr.senderUid = senderUid;
                obId = store.put(sr);
            }
            JSONObject notice = Notices.recall(selfUin, time, group, peerUin, senderUin, operator, obId, pubId);
            notice.put("message_seq", revSeq);
            notice.put("peer_id", peerUin);
            return notice;
        }

        Object js = ref.get(gray, "jsonGrayTipElement");
        if (js != null) {
            busi = Ref.asStr(ref.get(js, "busiId"));
            if (busi.isEmpty()) busi = String.valueOf(Ref.asLong(ref.get(js, "busiId")));
            jsonStr = Ref.asStr(ref.get(js, "jsonStr"));
            if (group) {
                JSONObject joined = Notices.memberIncreaseFromJson(busi, jsonStr, selfUin, time, peerUin);
                if (joined != null) {
                    String uid = joined.optString("member_uid");
                    long known = joined.optLong("user_id");
                    if (known != 0) {
                        // 灰条自己带着号码：不再问资料服务，记下 uid 就发。
                        if (!uid.isEmpty()) store.learnUid(known, uid);
                        joined.remove("member_uid");
                        return joined;
                    }
                    applyMemberPeople(joined, selfUin);
                    // uid 暂时换不成号码：带着 uid 交给 Events 挂起，号码一查到（或这个人先开口）
                    // 就补发；不发 id=0 的假事件，也不再干等慢吞吞的成员列表回调。
                    if (joined.optLong("user_id") == 0) joined.put("member_uid", uid);
                    return joined;
                }
            }
            JSONObject poke = Notices.pokeFromJson(jsonStr, selfUin, time, group, peerUin);
            if (poke != null) {
                fillPokePeople(poke, group);
                return poke;
            }
        }

        Object xmlEl = ref.get(gray, "xmlElement");
        if (xmlEl != null) {
            xml = Ref.asStr(ref.get(xmlEl, "content"));
            JSONObject pokeXml = Notices.pokeFromXml(xml, selfUin, time, group, peerUin);
            if (pokeXml != null) {
                fillPokePeople(pokeXml, group);
                return pokeXml;
            }
            if (group) {
                JSONObject banXml = Notices.banFromXml(xml, selfUin, time, peerUin);
                if (banXml != null) {
                    // 谁是成员、谁是管理员，Notices.banPeople 已按行文分好；这里只把 uid 换成号码。
                    long member = resolvePerson(banXml.optString("member_uid"));
                    long admin = resolvePerson(banXml.optString("admin_uid"));
                    if (member != 0) banXml.put("user_id", member);
                    if (admin != 0) banXml.put("operator_id", admin);
                    banXml.remove("member_uid");
                    banXml.remove("admin_uid");
                    return banXml;
                }
                JSONObject change = Notices.memberChangeFromXml(xml, selfUin, time, peerUin);
                if (change != null) {
                    applyMemberPeople(change, selfUin);
                    return change;
                }
            }
        }

        Object ge = ref.get(gray, "groupElement");
        if (ge != null) {
            int type = Ref.asInt(ref.get(ge, "type"));
            String memberUid = Ref.asStr(ref.get(ge, "memberUid"));
            String adminUid = Ref.asStr(ref.get(ge, "adminUid"));
            Object shut = ref.get(ge, "shutUp");
            if ((type == 8 || shut != null) && group) {
                if (shut != null) {
                    Object mem = ref.get(shut, "member");
                    Object adm = ref.get(shut, "admin");
                    if (memberUid.isEmpty() && mem != null) memberUid = Ref.asStr(ref.get(mem, "uid"));
                    if (adminUid.isEmpty() && adm != null) adminUid = Ref.asStr(ref.get(adm, "uid"));
                }
                long member = store.uinOf(memberUid);
                long admin = store.uinOf(adminUid);
                if (member != 0) {
                    long duration = 0;
                    if (shut != null) {
                        duration = parseLongQuiet(Ref.asStr(ref.get(shut, "duration")));
                        if (duration == 0) duration = Ref.asLong(ref.get(shut, "duration"));
                    }
                    return Notices.groupBan(selfUin, time, peerUin, member, admin, duration);
                }
            }
            long member = store.uinOf(memberUid);
            long admin = store.uinOf(adminUid);
            if (!memberUid.isEmpty()) {
                if (member == 0) member = qq.resolveUin(memberUid);
                // 灰条里带着当事人的 uid：记下来，紧接着的入群欢迎就能发出真 @。
                if (member != 0) store.learnUid(member, memberUid);
                if (admin == 0 && !adminUid.isEmpty()) admin = qq.resolveUin(adminUid);
                if (member == 0) member = senderUin;
                if (type == 1) return Notices.groupIncrease(selfUin, time, peerUin, member, admin);
                if (type == 3) {
                    return Notices.groupDecrease(selfUin, time, peerUin, member, admin,
                            admin != 0 && admin != member);
                }
            }
        }
        String redacted = xml == null ? "" : xml.replaceAll("uin=\"[^\"]*\"", "uin=\"*\"")
                .replaceAll("nm=\"[^\"]*\"", "nm=\"*\"");
        L.e("unparsed grayTip sub=" + sub + " busi=" + busi
                + " xml=" + clip(redacted, 160) + " json_len=" + (jsonStr == null ? 0 : jsonStr.length()), null);
        return null;
    }

    private void fillPokePeople(JSONObject poke, boolean group) throws Exception {
        long sender = resolvePerson(poke.optString("sender_uid"));
        long target = resolvePerson(poke.optString("target_uid"));
        if (sender == 0) sender = poke.optLong("user_id", 0);
        if (target == 0) target = poke.optLong("target_id", 0);
        if (sender != 0) poke.put("user_id", sender);
        if (target != 0) poke.put("target_id", target);
        if (!group && sender != 0) poke.put("sender_id", sender);
        poke.remove("sender_uid");
        poke.remove("target_uid");
    }

    private long resolvePerson(String raw) {
        if (raw == null || raw.isEmpty()) return 0;
        String s = raw.trim();
        long n = parseLongQuiet(s);
        if (n != 0) return n;
        long cached = store.uinOf(s);
        if (cached != 0) return cached;
        try { return qq.resolveUin(s); } catch (Throwable t) { return 0; }
    }

    private void applyMemberPeople(JSONObject n, long selfUin) throws Exception {
        String memberUid = n.optString("member_uid");
        String adminUid = n.optString("admin_uid");
        long member = resolvePerson(memberUid);
        long admin = resolvePerson(adminUid);
        if (member != 0 && memberUid != null && !memberUid.isEmpty()) store.learnUid(member, memberUid);
        if (member == selfUin && admin != 0 && admin != selfUin) {
            long tmp = member;
            member = admin;
            admin = tmp;
        }
        if (member != 0) n.put("user_id", member);
        if (admin != 0) n.put("operator_id", admin);
        else if ("kick".equals(n.optString("sub_type")) && n.optLong("operator_id") == 0)
            n.put("operator_id", selfUin);
        n.remove("member_uid");
        n.remove("admin_uid");
    }

    private static String clip(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n);
    }

    private static long parseLongQuiet(String s) {
        try { return s == null || s.isEmpty() ? 0 : Long.parseLong(s.trim()); }
        catch (Exception e) { return 0; }
    }

    private String safeStr(Object o, String f) { try { return Ref.asStr(ref.get(o, f)); } catch (Throwable t) { return ""; } }

    private long safeLong(Object o, String f) {
        try { return Ref.asLong(ref.get(o, f)); } catch (Throwable t) { return 0; }
    }

    private void attachResource(String id, Object element, Object media, int chatType,
                                String peerUid, long msgId) {
        long elementId = safeLong(element, "elementId");
        long fileModelId = safeLong(media, "fileModelId");
        if (fileModelId == 0) fileModelId = safeLong(element, "fileModelId");
        store.attachResourceContext(id, chatType, peerUid, msgId, elementId, fileModelId);
    }

    private String firstNonEmpty(String a, String b) {
        return a != null && !a.isEmpty() ? a : (b == null ? "" : b);
    }

    private String normalizeUrl(String url) {
        if (url == null || url.isEmpty()) return "";
        if (url.startsWith("http://") || url.startsWith("https://")) return url;
        return url.startsWith("/") ? "https://gchat.qpic.cn" + url : url;
    }

    /** Only a passive marker: wallet messages also include transfers and credentials/URLs.
     * Never forward billNo, authkey, jumpUrl or the raw wallet object to Satori clients. */
    static String walletLabel(String name, String senderTitle, String receiverTitle) {
        return ((name != null && name.contains("红包"))
                || (senderTitle != null && senderTitle.contains("红包"))
                || (receiverTitle != null && receiverTitle.contains("红包")))
                ? "[红包]" : "[QQ钱包消息]";
    }

    /** resid inside a com.tencent.multimsg ark JSON, or null if this is some other card. */
    private static String multimsgResId(String data) {
        JSONObject detail = multimsgDetail(data);
        if (detail == null) return null;
        String id = detail.optString("resid", "");
        return id.isEmpty() ? null : id;
    }

    private static String multimsgFileName(String data) {
        JSONObject j = multimsgRoot(data);
        if (j == null) return null;
        JSONObject extraObj = j.optJSONObject("extra");
        if (extraObj != null) {
            String fn = extraObj.optString("filename", "");
            if (!fn.isEmpty()) return fn;
        } else {
            String extra = j.optString("extra", "");
            if (!extra.isEmpty()) {
                try {
                    String fn = new JSONObject(extra).optString("filename", "");
                    if (!fn.isEmpty()) return fn;
                } catch (Exception ignore) {}
            }
        }
        JSONObject detail = multimsgDetail(data);
        if (detail == null) return null;
        String fn = detail.optString("uniseq", "");
        return fn.isEmpty() ? null : fn;
    }

    private static JSONObject multimsgDetail(String data) {
        JSONObject j = multimsgRoot(data);
        if (j == null) return null;
        JSONObject meta = j.optJSONObject("meta");
        return meta == null ? null : meta.optJSONObject("detail");
    }

    private static JSONObject multimsgRoot(String data) {
        if (data == null || !data.contains("com.tencent.multimsg")) return null;
        try {
            JSONObject j = new JSONObject(data);
            if (!"com.tencent.multimsg".equals(j.optString("app"))) return null;
            return j;
        } catch (Exception ignore) {
            return null;
        }
    }

    private static String nativeForwardId(long msgId) {
        return "native:" + msgId;
    }

    private void seg(JSONArray arr, String type, String k, String v) {
        try {
            JSONObject d = new JSONObject().put(k, v);
            segObj(arr, type, d);
        } catch (Exception ignore) {}
    }
    private void segObj(JSONArray arr, String type, JSONObject data) {
        try { arr.put(new JSONObject().put("type", type).put("data", data)); } catch (Exception ignore) {}
    }

    private static long parseLong(String s) { try { return Long.parseLong(s.trim()); } catch (Throwable t) { return 0; } }
}

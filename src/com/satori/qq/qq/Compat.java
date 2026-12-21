package com.satori.qq.qq;

import com.satori.qq.xp.Reflect;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * QQ 升级后的接口面自检。
 *
 * <p>升级 QQ 时模块最先坏的地方是内核接口：类改了名、方法换了签名、结构体删了字段。这些都不
 * 会报错，只会让某个动作静默超时或回空。逐个动作打一遍要几十分钟，所以这里把模块依赖的
 * 内核类型、服务入口、结构体字段与回调形状写成表，用反射一次性核对，几毫秒出结果。
 *
 * <p>`TYPES` 由源码里的类名字面量生成，不是手抄的；`CALLBACKS`、`STRUCT_FIELDS` 与 `QQ_SIDE`
 * 手写，但只许列源码真在用的类型。`QQ_SIDE` 补的是按字面量反射的 QQ 侧与静态入口，内核包那几张表
 * 盖不到。`scripts/compat-table.py --write` 重新生成 `TYPES`，`--check` 由 `test.sh` 跑，
 * 表与源码对不上就失败。
 *
 * <p>表里没有的运行时事实（方法参数个数、回调是否真的会回调）靠
 * {@link #observed()} 记录：`ExtraSvc.call` 每次调用都会记一行结果，跑一遍巡检脚本就能看到
 * 哪些入口开始不回调了。
 */
public final class Compat {
    private Compat() {}

    private static final String NS = "com.tencent.qqnt.kernel.nativeinterface.";

    /** 模块引用到的内核类型（接口、结构体、枚举）。 */
    private static final String[] TYPES = {
            "com.tencent.qqnt.kernel.nativeinterface.ApprovalBuddyRequest", "com.tencent.qqnt.kernel.nativeinterface.ArkElement",
            "com.tencent.qqnt.kernel.nativeinterface.BatchQueryCachedGroupDetailInfoReq", "com.tencent.qqnt.kernel.nativeinterface.BuddyListReqType",
            "com.tencent.qqnt.kernel.nativeinterface.ChatInfo", "com.tencent.qqnt.kernel.nativeinterface.DelBuddyInfo",
            "com.tencent.qqnt.kernel.nativeinterface.DigestReq", "com.tencent.qqnt.kernel.nativeinterface.FaceElement",
            "com.tencent.qqnt.kernel.nativeinterface.FileElement", "com.tencent.qqnt.kernel.nativeinterface.GIMSetGroupLevelInfoReq",
            "com.tencent.qqnt.kernel.nativeinterface.GroupFileListForm", "com.tencent.qqnt.kernel.nativeinterface.GroupFileSortType",
            "com.tencent.qqnt.kernel.nativeinterface.GroupInfoSource", "com.tencent.qqnt.kernel.nativeinterface.GroupMemberExtReq",
            "com.tencent.qqnt.kernel.nativeinterface.GroupMemberShutUpInfo", "com.tencent.qqnt.kernel.nativeinterface.GroupModifyInfo",
            "com.tencent.qqnt.kernel.nativeinterface.GroupNotifyOperateMsg", "com.tencent.qqnt.kernel.nativeinterface.GroupNotifyOperateType",
            "com.tencent.qqnt.kernel.nativeinterface.GroupNotifyTargetMsg", "com.tencent.qqnt.kernel.nativeinterface.IBatchGroupFileCountCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IBatchQueryCachedGroupDetailInfoCallback", "com.tencent.qqnt.kernel.nativeinterface.IClickInlineKeyboardButtonCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IDeleteGroupFileCallback", "com.tencent.qqnt.kernel.nativeinterface.IDetailInfoByUinCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IDigestCallback", "com.tencent.qqnt.kernel.nativeinterface.IFetchFavEmojiListCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IFetchGroupEssenceListCallback", "com.tencent.qqnt.kernel.nativeinterface.IForwardOperateCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IGetAioFirstViewLatestMsgCallback", "com.tencent.qqnt.kernel.nativeinterface.IGetBuddyRecommendContactArkJsonCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IGetDraftOperateCallback", "com.tencent.qqnt.kernel.nativeinterface.IGetGroupIdentityManageSettingCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IGetGroupMemberCardInfoCallback", "com.tencent.qqnt.kernel.nativeinterface.IGetGroupProfileCardInfoCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IGetGroupRecommendContactArkJsonCallback", "com.tencent.qqnt.kernel.nativeinterface.IGetGroupRemainAtAllTimesOperateCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IGetIdentityListCallback", "com.tencent.qqnt.kernel.nativeinterface.IGetJoinGroupLinkCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IGetMsgAbstractsCallback", "com.tencent.qqnt.kernel.nativeinterface.IGetMsgEmojiLikesListCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IGetMultiMsgCallback", "com.tencent.qqnt.kernel.nativeinterface.IGetOcrDataCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IGetTempChatInfoCallback", "com.tencent.qqnt.kernel.nativeinterface.IGroupFileCommonResultCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IGroupFileInfoCallback", "com.tencent.qqnt.kernel.nativeinterface.IGroupInfoForJoinCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IGroupItemCallback", "com.tencent.qqnt.kernel.nativeinterface.IGroupMemberExtCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IGroupMemberListCallback", "com.tencent.qqnt.kernel.nativeinterface.IJoinGroupCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IKernelBuddyListener", "com.tencent.qqnt.kernel.nativeinterface.IKernelGroupListener",
            "com.tencent.qqnt.kernel.nativeinterface.IKernelMsgListener", "com.tencent.qqnt.kernel.nativeinterface.IKernelSearchListener",
            "com.tencent.qqnt.kernel.nativeinterface.IKickMemberOperateCallback", "com.tencent.qqnt.kernel.nativeinterface.IMoveGroupFileCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IMsgOperateCallback", "com.tencent.qqnt.kernel.nativeinterface.IOperateCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IQQNTWrapperSession", "com.tencent.qqnt.kernel.nativeinterface.IQueryCachedEssenceCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IRenameGroupFileCallback", "com.tencent.qqnt.kernel.nativeinterface.ISearchGroupFileCallback",
            "com.tencent.qqnt.kernel.nativeinterface.ISearchOcrDataCallback", "com.tencent.qqnt.kernel.nativeinterface.ISetGroupIdentityLevelInfoCallback",
            "com.tencent.qqnt.kernel.nativeinterface.ISetMsgEmojiLikesCallback", "com.tencent.qqnt.kernel.nativeinterface.ITransGroupFileCallback",
            "com.tencent.qqnt.kernel.nativeinterface.ITransferGroupCallback", "com.tencent.qqnt.kernel.nativeinterface.IUploadGroupBulletinPicCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IVideoPlayUrlCallback", "com.tencent.qqnt.kernel.nativeinterface.LinkInfo",
            "com.tencent.qqnt.kernel.nativeinterface.MarketFaceElement", "com.tencent.qqnt.kernel.nativeinterface.MemberExtInfoFilter",
            "com.tencent.qqnt.kernel.nativeinterface.MemberExtSourceType", "com.tencent.qqnt.kernel.nativeinterface.MsgAttributeInfo",
            "com.tencent.qqnt.kernel.nativeinterface.MsgElement", "com.tencent.qqnt.kernel.nativeinterface.MultiForwardMsgElement",
            "com.tencent.qqnt.kernel.nativeinterface.MultiMsgInfo", "com.tencent.qqnt.kernel.nativeinterface.PicElement",
            "com.tencent.qqnt.kernel.nativeinterface.PttElement", "com.tencent.qqnt.kernel.nativeinterface.QQNTWrapperUtil",
            "com.tencent.qqnt.kernel.nativeinterface.QueryMsgsParams", "com.tencent.qqnt.kernel.nativeinterface.RMReqExParams",
            "com.tencent.qqnt.kernel.nativeinterface.ReplyElement", "com.tencent.qqnt.kernel.nativeinterface.RichMediaElementGetReq",
            "com.tencent.qqnt.kernel.nativeinterface.RichMediaFilePathInfo", "com.tencent.qqnt.kernel.nativeinterface.SearchGroupFileParams",
            "com.tencent.qqnt.kernel.nativeinterface.SearchGroupFileSortType", "com.tencent.qqnt.kernel.nativeinterface.SearchMsgWithKeywordsParams",
            "com.tencent.qqnt.kernel.nativeinterface.SendRequestParam", "com.tencent.qqnt.kernel.nativeinterface.SetIdentityTitleInfoReq",
            "com.tencent.qqnt.kernel.nativeinterface.StructLongMsgElement", "com.tencent.qqnt.kernel.nativeinterface.TextElement",
            "com.tencent.qqnt.kernel.nativeinterface.VASMsgBubble", "com.tencent.qqnt.kernel.nativeinterface.VASMsgElement",
            "com.tencent.qqnt.kernel.nativeinterface.VASMsgFont", "com.tencent.qqnt.kernel.nativeinterface.VideoCodecFormatType",
            "com.tencent.qqnt.kernel.nativeinterface.VideoElement", "com.tencent.qqnt.kernelpublic.nativeinterface.Contact",
            "com.tencent.qqnt.kernelpublic.nativeinterface.MemberRole",
    };

    /** 会话上的服务入口 → 该服务必须实现的接口。 */
    private static final String[][] SERVICES = {
            {"getMsgService", "IKernelMsgService"},
            {"getGroupService", "IKernelGroupService"},
            {"getProfileService", "IKernelProfileService"},
            {"getBuddyService", "IKernelBuddyService"},
            {"getRichMediaService", "IKernelRichMediaService"},
            {"getRecentContactService", "IKernelRecentContactService"},
            {"getRobotService", "IKernelRobotService"},
    };

    /**
     * 模块会写入的字段名。结构体的字段改名是静默失败：`Ref.put` 找不到字段就没法写入，
     * 服务端只回参数错误。
     */
    private static final String[][] STRUCT_FIELDS = {
            {"ArkElement", "bytesData"},
            {"DigestReq", "groupCode", "msgRandom", "msgSeq"},
            {"FaceElement", "faceIndex", "faceText", "faceType", "packId", "pokeStrength", "pokeType",
                    "sourceType", "stickerId", "stickerType"},
            {"FileElement", "fileMd5", "fileName", "filePath", "fileSize", "fileSubId", "fileUuid"},
            {"GIMSetGroupLevelInfoReq", "groupCode", "levelFlag", "levelNewFlag", "useNewLevel"},
            {"GroupMemberExtReq", "beginUin", "dataTime", "groupCode", "memberExtFilter", "sourceType",
                    "uinList"},
            {"GroupMemberShutUpInfo", "timeStamp", "uid"},
            {"GroupModifyInfo", "addOption", "allowMemberInvite", "fingerMemo", "groupAnswer",
                    "groupFlagExt3", "groupFlagExt3Mask", "groupQuestion", "msgLimitFrequency",
                    "noCodeFingerOpenFlag", "noFingerOpenFlag"},
            {"GroupNotifyOperateMsg", "operateType", "targetMsg"},
            {"GroupNotifyTargetMsg", "groupCode", "postscript", "seq", "type"},
            {"MarketFaceElement", "emojiId", "emojiPackageId", "faceName", "key"},
            {"MemberExtInfoFilter", "dataTime", "levelName", "levelNameNew", "specialTitle", "sysShowFlag",
                    "userShowFlag", "userShowFlagNew"},
            {"MsgAttributeInfo", "attrId", "attrType", "vasMsgInfo"},
            {"MsgElement", "elementType", "fileElement", "picElement", "pttElement", "videoElement"},
            {"MultiForwardMsgElement", "fileName", "resId", "xmlContent"},
            {"PicElement", "fileName", "fileSize", "fileSubId", "fileUuid", "isFlashPic",
                    "isInApplicationDataPath", "md5HexStr", "original", "picHeight", "picSubType",
                    "picType", "picWidth", "sourcePath", "summary", "thumbFileSize", "thumbPath"},
            {"PttElement", "canConvert2Text", "duration", "fileId", "fileName", "filePath", "fileSize",
                    "fileSubId", "fileUuid", "formatType", "md5HexStr", "playState", "text",
                    "voiceChangeType", "voiceType", "waveAmplitudes"},
            {"QueryMsgsParams", "chatInfo", "filterMsgFromTime", "filterMsgToTime", "filterMsgType",
                    "filterSendersUid", "isIncludeCurrent", "isReverseOrder", "pageLimit"},
            {"ReplyElement", "replayMsgId", "replayMsgSeq", "senderUidStr"},
            {"SendRequestParam", "account", "accountType", "reqTargetAccountType", "resendNum",
                    "sendOptions", "sendTimeout", "sendTimeoutOnSlowNet"},
            {"SetIdentityTitleInfoReq", "groupId", "titleId"},
            {"StructLongMsgElement", "resId", "xmlContent"},
            {"TextElement", "atNtUid", "atType", "atUid", "content"},
            {"VASMsgBubble", "bubbleDiyTextId", "bubbleId", "canConvertToText", "subBubbleId"},
            {"VASMsgElement", "bubbleInfo", "vasFont"},
            {"VASMsgFont", "fontId", "magicFontType", "subFontId"},
            {"VideoElement", "fileFormat", "fileName", "filePath", "fileSize", "fileTime", "fileUuid",
                    "thumbHeight", "thumbMd5", "thumbPath", "thumbSize", "thumbWidth", "videoMd5"},
    };

    /** 回调接口 → 回调方法的参数个数（`2+` 是 `(code, msg, …)` 形状，`1` 是纯载荷）。 */
    private static final String[][] CALLBACKS = {
            {"IOperateCallback", "2"},
            {"IBatchGroupFileCountCallback", "2+"},
            {"IClickInlineKeyboardButtonCallback", "2+"},
            {"IDeleteGroupFileCallback", "2+"},
            {"IGroupFileInfoCallback", "3"},
            {"IDetailInfoByUinCallback", "2+"},
            {"IDigestCallback", "2+"},
            {"IFetchGroupEssenceListCallback", "2+"},
            {"IGetAioFirstViewLatestMsgCallback", "2+"},
            {"IGetDraftOperateCallback", "2+"},
            {"IGetGroupRemainAtAllTimesOperateCallback", "2+"},
            {"IGetGroupMemberCardInfoCallback", "2+"},
            {"IGetGroupIdentityManageSettingCallback", "2+"},
            {"IGetGroupProfileCardInfoCallback", "2+"},
            {"IGetIdentityListCallback", "2+"},
            {"IGetJoinGroupLinkCallback", "2+"},
            {"IGetMsgAbstractsCallback", "2+"},
            {"IGetMsgEmojiLikesListCallback", "2+"},
            {"IGetMultiMsgCallback", "2+"},
            {"IGetOcrDataCallback", "2+"},
            {"IGetTempChatInfoCallback", "2+"},
            {"IGroupFileCommonResultCallback", "2+"},
            {"IGroupInfoForJoinCallback", "2+"},
            {"IGroupItemCallback", "2+"},
            {"IGroupMemberExtCallback", "2+"},
            {"IGroupMemberListCallback", "2+"},
            {"IJoinGroupCallback", "2+"},
            {"IKickMemberOperateCallback", "2+"},
            {"IMoveGroupFileCallback", "2+"},
            {"IMsgOperateCallback", "2+"},
            {"IQueryCachedEssenceCallback", "1"},
            {"IRenameGroupFileCallback", "2+"},
            {"ISearchGroupFileCallback", "3"},
            {"ISearchOcrDataCallback", "2+"},
            {"ISetGroupIdentityLevelInfoCallback", "2+"},
            {"ISetMsgEmojiLikesCallback", "2+"},
            {"ITransGroupFileCallback", "2+"},
            {"IUploadGroupBulletinPicCallback", "2+"},
            {"IVideoPlayUrlCallback", "2+"},
            {"IForwardOperateCallback", "2+"},
            {"IGetGroupRecommendContactArkJsonCallback", "2+"},
            {"IGetBuddyRecommendContactArkJsonCallback", "2+"},
            {"IFetchFavEmojiListCallback", "2+"},
            {"IBatchQueryCachedGroupDetailInfoCallback", "1"},
            {"ITransferGroupCallback", "2+"},
    };

    /**
     * 按字面量反射的 QQ 侧与静态入口。内核 nativeinterface 那几张表盖不到它们：9.3.85 删了
     * {@code IKernelLoginService.getLoginService}，自检当时仍报全过，缺口就在这里。9.3.90 又把
     * {@code SilkCodecWrapper} 里没被模块调用的 {@code f()} 改了名，语音转码实际用的
     * {@code b/encode/d} 一并列进来。每项按名字 + 参数个数核对，不比具体类型。
     */
    private static final String[][] QQ_SIDE = {
            {"com.tencent.mobileqq.qroute.QRoute", "api", "1"},
            {"mqq.app.AppRuntime", "getRuntimeService", "2"},
            {"mqq.app.AppRuntime", "getManager", "1"},
            {"com.tencent.mobileqq.utils.SilkCodecWrapper", "init|b", "3"},
            {"com.tencent.mobileqq.utils.SilkCodecWrapper", "encode", "4"},
            {"com.tencent.mobileqq.utils.SilkCodecWrapper", "deleteCodec|d", "0"},
            {"com.tencent.qqnt.kernel.nativeinterface.QQNTWrapperUtil$CppProxy", "genFileMd5Hex", "1"},
            {"com.tencent.qqnt.kernel.nativeinterface.QQNTWrapperUtil$CppProxy", "fileIsExist", "1"},
            {"com.tencent.qqnt.kernel.nativeinterface.QQNTWrapperUtil$CppProxy", "getFileSize", "1"},
            {"com.tencent.qqnt.kernel.nativeinterface.QQNTWrapperUtil$CppProxy", "copyFile", "2"},
    };


    /**
     * 关键内核服务方法：按「接口名 + 方法名 + 参数个数」核对。类本身在、方法被改名或参数变了
     * 是最容易静默坏掉的一层；例如 9.5.0 的 onlyDownloadFile 是 3 参，调用方少传一个只会
     * 在动作真正执行时抛 NoSuchMethodError。这里一次性静态核对，升级后第一眼就能看到。
     */
    private static final String[][] METHODS = {
            // IKernelMsgService
            {"IKernelMsgService", "addKernelMsgListener", "1"},
            {"IKernelMsgService", "sendMsg", "5"},
            {"IKernelMsgService", "generateMsgUniqueId", "2"},
            {"IKernelMsgService", "getMsgs", "5"},
            {"IKernelMsgService", "getMsgsBySeqAndCount", "6"},
            {"IKernelMsgService", "getMsgsByMsgId", "3"},
            {"IKernelMsgService", "getMsgsIncludeSelf", "5"},
            {"IKernelMsgService", "getLatestDbMsgs", "3"},
            {"IKernelMsgService", "getAioFirstViewLatestMsgs", "3"},
            {"IKernelMsgService", "getLastMessageList", "2"},
            {"IKernelMsgService", "queryMsgsWithFilterEx", "5"},
            {"IKernelMsgService", "recallMsg", "3"},
            {"IKernelMsgService", "forwardMsg", "5"},
            {"IKernelMsgService", "multiForwardMsg", "4"},
            {"IKernelMsgService", "getMultiMsg", "4"},
            {"IKernelMsgService", "fetchLongMsg", "2"},
            {"IKernelMsgService", "downloadRichMedia", "1"},
            {"IKernelMsgService", "translatePtt2Text", "4"},
            {"IKernelMsgService", "setMsgRead", "2"},
            {"IKernelMsgService", "setMsgEmojiLikes", "6"},
            {"IKernelMsgService", "getMsgEmojiLikesList", "8"},
            {"IKernelMsgService", "sendShowInputStatusReq", "4"},
            {"IKernelMsgService", "setStatus", "2"},
            {"IKernelMsgService", "getMsgAbstract", "3"},
            {"IKernelMsgService", "reeditRecallMsg", "3"},
            {"IKernelMsgService", "clickInlineKeyboardButton", "2"},
            // IKernelSearchService
            {"IKernelSearchService", "searchMsgWithKeywords", "3"},
            {"IKernelSearchService", "searchChatsWithKeywords", "4"},
            {"IKernelSearchService", "searchMoreMsgWithKeywords", "1"},
            {"IKernelSearchService", "searchMoreChatsWithKeywords", "1"},
            {"IKernelSearchService", "cancelSearchMsgWithKeywords", "3"},
            // IKernelRichMediaService
            {"IKernelRichMediaService", "onlyDownloadFile", "3"},
            {"IKernelRichMediaService", "onlyUploadFile", "2"},
            {"IKernelRichMediaService", "getGroupFileList", "2"},
            {"IKernelRichMediaService", "getGroupFileInfo", "3"},
            {"IKernelRichMediaService", "searchGroupFile", "3"},
            {"IKernelRichMediaService", "searchMoreGroupFile", "1"},
            {"IKernelRichMediaService", "searchGroupFileByWord", "6"},
            {"IKernelRichMediaService", "batchGetGroupFileCount", "2"},
            {"IKernelRichMediaService", "createGroupFolder", "3"},
            {"IKernelRichMediaService", "deleteGroupFolder", "3"},
            {"IKernelRichMediaService", "deleteGroupFile", "4"},
            {"IKernelRichMediaService", "renameGroupFile", "6"},
            {"IKernelRichMediaService", "moveGroupFile", "6"},
            {"IKernelRichMediaService", "transGroupFile", "3"},
            {"IKernelRichMediaService", "getVideoPlayUrlV2", "6"},
            // IKernelGroupService
            {"IKernelGroupService", "addKernelGroupListener", "1"},
            {"IKernelGroupService", "getAllMemberList", "3"},
            {"IKernelGroupService", "getGroupList", "2"},
            {"IKernelGroupService", "kickMember", "5"},
            {"IKernelGroupService", "setMemberShutUp", "3"},
            {"IKernelGroupService", "modifyMemberCardName", "4"},
            {"IKernelGroupService", "modifyMemberRole", "4"},
            {"IKernelGroupService", "modifyGroupName", "4"},
            {"IKernelGroupService", "modifyGroupDetailInfoV2", "3"},
            {"IKernelGroupService", "getGroupDetailInfo", "3"},
            {"IKernelGroupService", "batchQueryCachedGroupDetailInfo", "2"},
            {"IKernelGroupService", "getGroupExtList", "2"},
            {"IKernelGroupService", "getGroupShutUpMemberList", "2"},
            {"IKernelGroupService", "getGroupMemberLevelInfo", "2"},
            {"IKernelGroupService", "getIdentityList", "3"},
            {"IKernelGroupService", "setIdentityTitleInfo", "2"},
            {"IKernelGroupService", "setGroupIdentityLevelInfo", "2"},
            {"IKernelGroupService", "getJoinGroupLink", "2"},
            {"IKernelGroupService", "publishGroupBulletin", "4"},
            {"IKernelGroupService", "deleteGroupBulletin", "4"},
            {"IKernelGroupService", "uploadGroupBulletinPic", "4"},
            {"IKernelGroupService", "operateSysNotify", "3"},
            {"IKernelGroupService", "destroyGroupV2", "2"},
            {"IKernelGroupService", "transferGroupV2", "4"},
            {"IKernelGroupService", "setGroupMsgMask", "3"},
            {"IKernelGroupService", "getGroupRemainAtTimes", "2"},
            {"IKernelGroupService", "setTop", "3"},
            {"IKernelGroupService", "setHeader", "3"},
    };

    /** 静态自检：类在不在、字段在不在、回调形状对不对。不发任何内核请求。 */
    public static JSONObject audit(Ref ref, String qqVersion) throws Exception {        JSONObject out = new JSONObject();
        JSONArray missing = new JSONArray();
        int ok = 0;

        for (String name : TYPES) {
            if (ref.clsOrNull(name) != null) { ok++; continue; }
            missing.put(new JSONObject().put("kind", "type").put("name", name));
        }
        JSONObject types = new JSONObject().put("ok", ok).put("total", TYPES.length);

        ok = 0;
        Class<?> session = ref.clsOrNull(NS + "IQQNTWrapperSession");
        for (String[] service : SERVICES) {
            String getter = service[0];
            boolean has = session != null && hasMethod(session, getter, 0)
                    && ref.clsOrNull(NS + service[1]) != null;
            if (has) { ok++; continue; }
            missing.put(new JSONObject().put("kind", "service").put("name", getter)
                    .put("needs", NS + service[1]));
        }
        JSONObject services = new JSONObject().put("ok", ok).put("total", SERVICES.length);

        // pskey 主入口：运行时服务 IPskeyManager.getPskey(String[], cb)（0.51.0 起）。
        // 回调接口每版重排混淆名，动态代理只认「某个 on* 方法收一个参数」，形状也一起核。
        // 访客票 guestA2ToPskey 的静态入口在 9.3.85 被删，那条退路已移除。
        Class<?> pskeyManager = ref.clsOrNull("com.tencent.mobileqq.pskey.api.IPskeyManager");
        boolean pskeyOk = pskeyManager != null && hasMethod(pskeyManager, "getPskey", 2)
                && pskeyCallbackShape(pskeyManager);
        if (!pskeyOk) {
            missing.put(new JSONObject().put("kind", "pskey").put("name", "IPskeyManager.getPskey"));
        }
        JSONObject pskey = new JSONObject().put("ok", pskeyOk ? 1 : 0).put("total", 1);

        ok = 0;
        for (String[] entry : QQ_SIDE) {
            Class<?> cls = ref.clsOrNull(entry[0]);
            int argc = Integer.parseInt(entry[2]);
            String hit = null;
            for (String name : entry[1].split("\\|")) {
                if (cls != null && hasMethod(cls, name, argc)) { hit = name; break; }
            }
            if (hit != null) { ok++; continue; }
            missing.put(new JSONObject().put("kind", "qq_side")
                    .put("name", entry[0] + "." + entry[1].split("\\|")[0]));
        }
        JSONObject qqSide = new JSONObject().put("ok", ok).put("total", QQ_SIDE.length);

        ok = 0;
        for (String[] entry : METHODS) {
            Class<?> cls = ref.clsOrNull(NS + entry[0]);
            int argc = Integer.parseInt(entry[2]);
            if (cls != null && hasMethod(cls, entry[1], argc)) { ok++; continue; }
            missing.put(new JSONObject().put("kind", "method")
                    .put("name", entry[0] + "." + entry[1]).put("detail", "needs " + argc + " args"));
        }
        JSONObject methods = new JSONObject().put("ok", ok).put("total", METHODS.length);

        int lifecycleOk = 0;
        for (String method : new String[]{"switchToFront", "switchToBackGround"}) {
            if (session != null && hasMethod(session, method, 0)) lifecycleOk++;
            else missing.put(new JSONObject().put("kind", "session").put("name", method));
        }
        Class<?> foreground = ref.clsOrNull("mqq.app.Foreground");
        if (foreground != null && hasMethod(foreground, "isCurrentProcessForeground", 0)) lifecycleOk++;
        else missing.put(new JSONObject().put("kind", "lifecycle").put("name", "isCurrentProcessForeground"));

        ok = 0;
        for (String[] entry : STRUCT_FIELDS) {
            Class<?> cls = ref.clsOrNull(NS + entry[0]);
            if (cls == null) {
                missing.put(new JSONObject().put("kind", "struct").put("name", entry[0])
                        .put("detail", "class missing"));
                continue;
            }
            boolean complete = true;
            for (int i = 1; i < entry.length; i++) {
                if (!hasField(cls, entry[i])) {
                    missing.put(new JSONObject().put("kind", "field")
                            .put("name", entry[0] + "." + entry[i]));
                    complete = false;
                }
            }
            if (complete) ok++;
        }
        JSONObject structs = new JSONObject().put("ok", ok).put("total", STRUCT_FIELDS.length);

        ok = 0;
        for (String[] entry : CALLBACKS) {
            Class<?> cls = ref.clsOrNull(NS + entry[0]);
            String[] arities = entry[1].split(",");
            boolean complete = cls != null;
            if (complete) {
                // 列表里的参数个数是「或」：同一个回调在不同版本可能多带一个载荷参数。
                boolean any = false;
                for (String arity : arities) {
                    String a = arity.trim();
                    boolean atLeast = a.endsWith("+");
                    int argc = Integer.parseInt(atLeast ? a.substring(0, a.length() - 1) : a);
                    if (hasCallback(cls, argc, atLeast)) { any = true; break; }
                }
                if (!any) {
                    complete = false;
                    missing.put(new JSONObject().put("kind", "callback")
                            .put("name", entry[0]).put("detail", "no on*(…" + entry[1] + ")"));
                }
            } else {
                missing.put(new JSONObject().put("kind", "callback").put("name", entry[0])
                        .put("detail", "class missing"));
            }
            if (complete) ok++;
        }
        JSONObject callbacks = new JSONObject().put("ok", ok).put("total", CALLBACKS.length);


        int total = TYPES.length + SERVICES.length + STRUCT_FIELDS.length + CALLBACKS.length
                + QQ_SIDE.length + METHODS.length + 4;
        out.put("qq_version", qqVersion == null ? "" : qqVersion);
        out.put("checked_epoch_ms", System.currentTimeMillis());
        out.put("ok", missing.length() == 0);
        out.put("passed", types.optInt("ok") + services.optInt("ok") + structs.optInt("ok")
                + callbacks.optInt("ok") + qqSide.optInt("ok") + methods.optInt("ok")
                + lifecycleOk + pskey.optInt("ok"));
        out.put("total", total);
        out.put("types", types);
        out.put("services", services);
        out.put("structs", structs);
        out.put("callbacks", callbacks);
        out.put("qq_side", qqSide);
        out.put("methods", methods);
        out.put("lifecycle", new JSONObject().put("ok", lifecycleOk).put("total", 3));
        out.put("pskey", pskey);
        out.put("missing", missing);
        return out;
    }

    /** 只按名字查方法（-1 参数个数那条用）。 */
    static boolean hasMethodNamed(Class<?> cls, String name) {
        try {
            for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if (m.getName().equals(name)) return true;
                }
                for (Class<?> itf : c.getInterfaces()) {
                    for (Method m : itf.getDeclaredMethods()) {
                        if (m.getName().equals(name)) return true;
                    }
                }
            }
        } catch (Throwable ignore) {}
        return false;
    }

    /** 方法存在性：按名字与参数个数匹配，不比对具体类型（QQ 用 long/ArrayList 等基本形状）。 */
    static boolean hasMethod(Class<?> cls, String name, int argc) {
        try {
            for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if (m.getName().equals(name) && m.getParameterTypes().length == argc) return true;
                }
                for (Class<?> itf : c.getInterfaces()) {
                    for (Method m : itf.getDeclaredMethods()) {
                        if (m.getName().equals(name) && m.getParameterTypes().length == argc) return true;
                    }
                }
            }
        } catch (Throwable ignore) {}
        return false;
    }

    static boolean hasField(Class<?> cls, String name) {
        try {
            for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
                try {
                    c.getDeclaredField(name);
                    return true;
                } catch (NoSuchFieldException ignore) {
                    // 继续往父类找
                }
            }
        } catch (Throwable ignore) {}
        return false;
    }

    /**
     * 回调接口里有没有一个 on* 方法。`atLeast` 为真表示参数个数 >= argc——内核回调常带额外参数
     * （例如 `IBatchGroupFileCountCallback.onResult(int, String, ArrayList, ArrayList)` 是 4 个），
     * 模块只依赖前两个（code、msg）与紧跟的那个载荷。
     */
    static boolean hasCallback(Class<?> cls, int argc, boolean atLeast) {
        try {
            for (Method m : cls.getDeclaredMethods()) {
                if (!m.getName().startsWith("on")) continue;
                int n = m.getParameterTypes().length;
                if (atLeast ? n >= argc : n == argc) return true;
            }
        } catch (Throwable ignore) {}
        return false;
    }

    /** getPskey 的回调接口混淆名每版重排；动态代理只认「某个 on* 方法收一个参数」。 */
    private static boolean pskeyCallbackShape(Class<?> manager) {
        try {
            for (Method m : manager.getMethods()) {
                if (!"getPskey".equals(m.getName()) || m.getParameterCount() != 2
                        || m.getParameterTypes()[0] != String[].class) continue;
                for (Method cb : m.getParameterTypes()[1].getMethods()) {
                    if (cb.getName().startsWith("on") && cb.getParameterCount() == 1) return true;
                }
            }
        } catch (Throwable ignore) {}
        return false;
    }

    // ------------------------------------------------------------ 运行时观测

    private static final ConcurrentHashMap<String, long[]> OBSERVED =
            new ConcurrentHashMap<>();

    /**
     * `ExtraSvc.call` 每次调用记一行：成功 / 超时 / 其它失败。QQ 升级后哪个入口开始不回调，
     * 跑一遍巡检脚本再看这里就知道，比对着一堆 15 秒超时猜要快。
     */
    public static void observe(String label, String outcome) {
        long[] row = OBSERVED.computeIfAbsent(label, k -> new long[3]);
        synchronized (row) {
            if ("ok".equals(outcome)) row[0]++;
            else if ("timeout".equals(outcome)) row[1]++;
            else row[2]++;
        }
    }

    /** 已观测到的内核调用结果。 */
    public static JSONObject observed() throws Exception {
        JSONObject out = new JSONObject();
        JSONArray rows = new JSONArray();
        for (Map.Entry<String, long[]> e : new TreeMap<>(OBSERVED).entrySet()) {
            long[] v = e.getValue();
            rows.put(new JSONObject().put("label", e.getKey())
                    .put("ok", v[0]).put("timeout", v[1]).put("failed", v[2]));
        }
        out.put("calls", rows);
        out.put("count", rows.length());
        // 反射找不到的方法 / 字段：键是「类.方法(实参)」，值里写着新版同名方法的真实签名。
        JSONObject mismatches = new JSONObject();
        for (Map.Entry<String, String> e : Reflect.mismatches().entrySet()) mismatches.put(e.getKey(), e.getValue());
        out.put("signature_mismatches", mismatches);
        return out;
    }
}

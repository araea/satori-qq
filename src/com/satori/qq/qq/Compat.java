package com.satori.qq.qq;

import com.satori.qq.xp.Reflect;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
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
 * <p>表里没有的运行时事实（调用结果、回调是否真的会回调）靠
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
            "com.tencent.qqnt.kernel.nativeinterface.ChatInfo", "com.tencent.qqnt.kernel.nativeinterface.CustomStatus",
            "com.tencent.qqnt.kernel.nativeinterface.DelBuddyInfo", "com.tencent.qqnt.kernel.nativeinterface.DestroyGroupReq",
            "com.tencent.qqnt.kernel.nativeinterface.DigestReq", "com.tencent.qqnt.kernel.nativeinterface.DownloadGroupFileParams",
            "com.tencent.qqnt.kernel.nativeinterface.EssenceKey", "com.tencent.qqnt.kernel.nativeinterface.FaceElement",
            "com.tencent.qqnt.kernel.nativeinterface.FileElement", "com.tencent.qqnt.kernel.nativeinterface.GIMGetManageSettingReq",
            "com.tencent.qqnt.kernel.nativeinterface.GIMLevelName", "com.tencent.qqnt.kernel.nativeinterface.GIMSetGroupLevelInfoReq",
            "com.tencent.qqnt.kernel.nativeinterface.GetGroupProfileCardInfoReq", "com.tencent.qqnt.kernel.nativeinterface.GetIdentityListReq",
            "com.tencent.qqnt.kernel.nativeinterface.GroupBulletinPublishReq", "com.tencent.qqnt.kernel.nativeinterface.GroupFileListForm",
            "com.tencent.qqnt.kernel.nativeinterface.GroupFileSortType", "com.tencent.qqnt.kernel.nativeinterface.GroupInfoSource",
            "com.tencent.qqnt.kernel.nativeinterface.GroupLinkReq", "com.tencent.qqnt.kernel.nativeinterface.GroupMemberCardInfoReq",
            "com.tencent.qqnt.kernel.nativeinterface.GroupMemberExtReq", "com.tencent.qqnt.kernel.nativeinterface.GroupMemberShutUpInfo",
            "com.tencent.qqnt.kernel.nativeinterface.GroupModifyInfo", "com.tencent.qqnt.kernel.nativeinterface.GroupModifyInfoReq",
            "com.tencent.qqnt.kernel.nativeinterface.GroupMsgMask", "com.tencent.qqnt.kernel.nativeinterface.GroupNotifyOperateMsg",
            "com.tencent.qqnt.kernel.nativeinterface.GroupNotifyOperateType", "com.tencent.qqnt.kernel.nativeinterface.GroupNotifyTargetMsg",
            "com.tencent.qqnt.kernel.nativeinterface.GroupProfileCardFetchMode", "com.tencent.qqnt.kernel.nativeinterface.IBatchGroupFileCountCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IBatchQueryCachedGroupDetailInfoCallback", "com.tencent.qqnt.kernel.nativeinterface.IClickInlineKeyboardButtonCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IDeleteGroupFileCallback", "com.tencent.qqnt.kernel.nativeinterface.IDetailInfoByUinCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IDigestCallback", "com.tencent.qqnt.kernel.nativeinterface.IFetchFavEmojiListCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IForwardOperateCallback", "com.tencent.qqnt.kernel.nativeinterface.IGetAioFirstViewLatestMsgCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IGetBuddyRecommendContactArkJsonCallback", "com.tencent.qqnt.kernel.nativeinterface.IGetDraftOperateCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IGetGroupIdentityManageSettingCallback", "com.tencent.qqnt.kernel.nativeinterface.IGetGroupMemberCardInfoCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IGetGroupProfileCardInfoCallback", "com.tencent.qqnt.kernel.nativeinterface.IGetGroupRecommendContactArkJsonCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IGetGroupRemainAtAllTimesOperateCallback", "com.tencent.qqnt.kernel.nativeinterface.IGetIdentityListCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IGetJoinGroupLinkCallback", "com.tencent.qqnt.kernel.nativeinterface.IGetMsgAbstractsCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IGetMsgEmojiLikesListCallback", "com.tencent.qqnt.kernel.nativeinterface.IGetMultiMsgCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IGetOcrDataCallback", "com.tencent.qqnt.kernel.nativeinterface.IGetTempChatInfoCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IGroupFileCommonResultCallback", "com.tencent.qqnt.kernel.nativeinterface.IGroupFileInfoCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IGroupInfoForJoinCallback", "com.tencent.qqnt.kernel.nativeinterface.IGroupItemCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IGroupMemberExtCallback", "com.tencent.qqnt.kernel.nativeinterface.IGroupMemberListCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IKernelBuddyListener", "com.tencent.qqnt.kernel.nativeinterface.IKernelGroupListener",
            "com.tencent.qqnt.kernel.nativeinterface.IKernelMsgListener", "com.tencent.qqnt.kernel.nativeinterface.IKernelSearchListener",
            "com.tencent.qqnt.kernel.nativeinterface.IKickMemberOperateCallback", "com.tencent.qqnt.kernel.nativeinterface.IMoveGroupFileCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IMsgOperateCallback", "com.tencent.qqnt.kernel.nativeinterface.IOperateCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IQueryCachedEssenceCallback", "com.tencent.qqnt.kernel.nativeinterface.IRenameGroupFileCallback",
            "com.tencent.qqnt.kernel.nativeinterface.ISearchGroupFileCallback", "com.tencent.qqnt.kernel.nativeinterface.ISearchOcrDataCallback",
            "com.tencent.qqnt.kernel.nativeinterface.ISetGroupIdentityLevelInfoCallback", "com.tencent.qqnt.kernel.nativeinterface.ISetMsgEmojiLikesCallback",
            "com.tencent.qqnt.kernel.nativeinterface.ITransGroupFileCallback", "com.tencent.qqnt.kernel.nativeinterface.ITransferGroupCallback",
            "com.tencent.qqnt.kernel.nativeinterface.IUploadGroupBulletinPicCallback", "com.tencent.qqnt.kernel.nativeinterface.IVideoPlayUrlCallback",
            "com.tencent.qqnt.kernel.nativeinterface.InlineKeyboardClickInfo", "com.tencent.qqnt.kernel.nativeinterface.LinkInfo",
            "com.tencent.qqnt.kernel.nativeinterface.MarketFaceElement", "com.tencent.qqnt.kernel.nativeinterface.MemberExtInfoFilter",
            "com.tencent.qqnt.kernel.nativeinterface.MemberExtSourceType", "com.tencent.qqnt.kernel.nativeinterface.MsgAttributeInfo",
            "com.tencent.qqnt.kernel.nativeinterface.MsgElement", "com.tencent.qqnt.kernel.nativeinterface.MultiForwardMsgElement",
            "com.tencent.qqnt.kernel.nativeinterface.MultiMsgInfo", "com.tencent.qqnt.kernel.nativeinterface.PicElement",
            "com.tencent.qqnt.kernel.nativeinterface.PttElement", "com.tencent.qqnt.kernel.nativeinterface.QQNTWrapperUtil$CppProxy",
            "com.tencent.qqnt.kernel.nativeinterface.QueryMsgsParams", "com.tencent.qqnt.kernel.nativeinterface.QuitGroupReq",
            "com.tencent.qqnt.kernel.nativeinterface.RMReqExParams", "com.tencent.qqnt.kernel.nativeinterface.RemarkParams",
            "com.tencent.qqnt.kernel.nativeinterface.ReplyElement", "com.tencent.qqnt.kernel.nativeinterface.ReqToFriend",
            "com.tencent.qqnt.kernel.nativeinterface.ReqToGroup", "com.tencent.qqnt.kernel.nativeinterface.RichMediaElementGetReq",
            "com.tencent.qqnt.kernel.nativeinterface.RichMediaFilePathInfo", "com.tencent.qqnt.kernel.nativeinterface.SearchGroupFileParams",
            "com.tencent.qqnt.kernel.nativeinterface.SearchGroupFileSortType", "com.tencent.qqnt.kernel.nativeinterface.SearchMsgWithKeywordsParams",
            "com.tencent.qqnt.kernel.nativeinterface.SendRequestParam", "com.tencent.qqnt.kernel.nativeinterface.SetIdentityTitleInfoReq",
            "com.tencent.qqnt.kernel.nativeinterface.StatusReq", "com.tencent.qqnt.kernel.nativeinterface.StructLongMsgElement",
            "com.tencent.qqnt.kernel.nativeinterface.TextElement", "com.tencent.qqnt.kernel.nativeinterface.VASMsgBubble",
            "com.tencent.qqnt.kernel.nativeinterface.VASMsgElement", "com.tencent.qqnt.kernel.nativeinterface.VASMsgFont",
            "com.tencent.qqnt.kernel.nativeinterface.VideoCodecFormatType", "com.tencent.qqnt.kernel.nativeinterface.VideoElement",
            "com.tencent.qqnt.kernelpublic.nativeinterface.Contact", "com.tencent.qqnt.kernelpublic.nativeinterface.MemberRole",
    };

    /** 会话上的服务入口 → 该服务必须实现的接口。 */
    private static final String[][] SERVICES = {
            {"getMsgService", "IKernelMsgService"},
            {"getGroupService", "IKernelGroupService"},
            {"getProfileService", "IKernelProfileService"},
            {"getBuddyService", "IKernelBuddyService"},
            {"getRichMediaService", "IKernelRichMediaService"},
            {"getRecentContactService", "IKernelRecentContactService"},
            {"getSearchService", "IKernelSearchService"},
    };

    /**
     * 模块会写入的字段名。结构体的字段改名是静默失败：`Ref.put` 找不到字段就没法写入，
     * 服务端只回参数错误。
     */
    private static final String[][] STRUCT_FIELDS = {
            {"ArkElement", "bytesData"},
            {"CustomStatus", "faceId", "faceType", "wording"},
            {"DestroyGroupReq", "groupCode", "needDeleteLocalMsg"},
            {"DigestReq", "groupCode", "msgRandom", "msgSeq"},
            {"DownloadGroupFileParams", "fileId", "fileModelId", "fileName", "fileSize"},
            {"EssenceKey", "groupCode", "msgRandom", "msgSeq"},
            {"FaceElement", "faceIndex", "faceText", "faceType", "packId", "pokeStrength", "pokeType", "sourceType",
                    "stickerId", "stickerType"},
            {"FileElement", "fileMd5", "fileName", "filePath", "fileSize", "fileSubId", "fileUuid"},
            {"GIMGetManageSettingReq", "groupCode"},
            {"GIMLevelName", "level", "name"},
            {"GIMSetGroupLevelInfoReq", "groupCode", "levelFlag", "levelNames", "levelNewFlag", "useNewLevel"},
            {"GetGroupProfileCardInfoReq", "fetchMode", "groupCode", "src", "subSrc"},
            {"GetIdentityListReq", "groupCode", "memberUin"},
            {"GroupBulletinPublishReq", "oldFeedsId", "picInfo", "pinned", "text"},
            {"GroupLinkReq", "additionalParam", "groupCode", "needShortUrl", "srcId"},
            {"GroupMemberCardInfoReq", "groupCode", "memberUin"},
            {"GroupMemberExtReq", "beginUin", "dataTime", "groupCode", "memberExtFilter", "sourceType", "uinList"},
            {"GroupMemberShutUpInfo", "timeStamp", "uid"},
            {"GroupModifyInfo", "addOption", "allowMemberInvite", "fingerMemo", "groupAnswer", "groupFlagExt3",
                    "groupFlagExt3Mask", "groupQuestion", "msgLimitFrequency", "noCodeFingerOpenFlag",
                    "noFingerOpenFlag"},
            {"GroupModifyInfoReq", "filter", "groupCode", "modifyInfo", "operatorUin"},
            {"GroupNotifyOperateMsg", "operateType", "targetMsg"},
            {"GroupNotifyTargetMsg", "groupCode", "postscript", "seq", "type"},
            {"InlineKeyboardClickInfo", "botAppid", "buttonId", "callbackData", "chatType", "guildId", "msgSeq",
                    "peerId"},
            {"MarketFaceElement", "emojiId", "emojiPackageId", "faceName", "key"},
            {"MemberExtInfoFilter", "dataTime", "levelName", "levelNameNew", "specialTitle", "sysShowFlag",
                    "userShowFlag", "userShowFlagNew"},
            {"MsgAttributeInfo", "attrId", "attrType", "vasMsgInfo"},
            {"MsgElement", "arkElement", "elementType", "faceElement", "fileElement", "marketFaceElement",
                    "multiForwardMsgElement", "picElement", "pttElement", "replyElement", "structLongMsgElement",
                    "textElement", "videoElement"},
            {"MultiForwardMsgElement", "fileName", "resId", "xmlContent"},
            {"PicElement", "fileName", "fileSize", "fileSubId", "fileUuid", "isFlashPic", "isInApplicationDataPath",
                    "md5HexStr", "original", "picHeight", "picSubType", "picType", "picWidth", "sourcePath",
                    "summary", "thumbFileSize", "thumbPath"},
            {"PttElement", "canConvert2Text", "duration", "fileId", "fileName", "filePath", "fileSize", "fileSubId",
                    "fileUuid", "formatType", "md5HexStr", "playState", "text", "voiceChangeType", "voiceType",
                    "waveAmplitudes"},
            {"QueryMsgsParams", "chatInfo", "filterMsgFromTime", "filterMsgToTime", "filterMsgType",
                    "filterSendersUid", "isIncludeCurrent", "isReverseOrder", "pageLimit"},
            {"QuitGroupReq", "groupCode", "needDeleteLocalMsg"},
            {"RemarkParams", "remark", "uid"},
            {"ReplyElement", "replayMsgId", "replayMsgSeq", "senderUidStr"},
            {"ReqToFriend", "addFriendSetting", "answer", "buddyUid", "buddyUin", "remark", "sourceID",
                    "sourceSubID", "verifyInfo"},
            {"ReqToGroup", "applyMsg", "auth", "groupCode", "sourceId", "sourceSubId", "token"},
            {"SendRequestParam", "account", "accountType", "reqTargetAccountType", "resendNum", "sendOptions",
                    "sendTimeout", "sendTimeoutOnSlowNet"},
            {"SetIdentityTitleInfoReq", "groupId", "titleId"},
            {"StatusReq", "batteryStatus", "customStatus", "extStatus", "status"},
            {"StructLongMsgElement", "resId", "xmlContent"},
            {"TextElement", "atNtUid", "atType", "atUid", "content"},
            {"VASMsgBubble", "bubbleDiyTextId", "bubbleId", "canConvertToText", "subBubbleId"},
            {"VASMsgElement", "bubbleInfo", "vasFont"},
            {"VASMsgFont", "fontId", "magicFontType", "subFontId"},
            {"VideoElement", "fileFormat", "fileName", "filePath", "fileSize", "fileTime", "fileUuid", "thumbHeight",
                    "thumbMd5", "thumbPath", "thumbSize", "thumbWidth", "videoMd5"},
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
            {"com.tencent.qqnt.kernel.api.IKernelService", "getWrapperSession", "0"},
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
     * QQ 9.5.5（17558）的服务与事件入口。每行是接口、方法和按调用顺序排列的参数类型。
     * 与 9.5.0（17430）共用。只比较用到的入口，不要求旧版回退路径与首选路径同时存在。
     */
    private static final String[][] METHODS = {
            // IKernelMsgService
            {"IKernelMsgService", "addKernelMsgListener", "IKernelMsgListener"},
            {"IKernelMsgService", "clickInlineKeyboardButton", "InlineKeyboardClickInfo",
                    "IClickInlineKeyboardButtonCallback"},
            {"IKernelMsgService", "downloadRichMedia", "RichMediaElementGetReq"},
            {"IKernelMsgService", "fetchFavEmojiList", "String", "int", "boolean", "boolean",
                    "IFetchFavEmojiListCallback"},
            {"IKernelMsgService", "fetchLongMsg", "Contact", "long"},
            {"IKernelMsgService", "forwardMsg", "ArrayList", "Contact", "ArrayList", "HashMap",
                    "IForwardOperateCallback"},
            {"IKernelMsgService", "generateMsgUniqueId", "int", "long"},
            {"IKernelMsgService", "getAioFirstViewLatestMsgs", "Contact", "int", "IGetAioFirstViewLatestMsgCallback"},
            {"IKernelMsgService", "getAllOnlineFileMsgs", "IMsgOperateCallback"},
            {"IKernelMsgService", "getDraft", "Contact", "IGetDraftOperateCallback"},
            {"IKernelMsgService", "getLastMessageList", "ArrayList", "IMsgOperateCallback"},
            {"IKernelMsgService", "getLatestDbMsgs", "Contact", "int", "IMsgOperateCallback"},
            {"IKernelMsgService", "getMsgAbstract", "Contact", "long", "IGetMsgAbstractsCallback"},
            {"IKernelMsgService", "getMsgEmojiLikesList", "Contact", "long", "String", "long", "String", "boolean",
                    "int", "IGetMsgEmojiLikesListCallback"},
            {"IKernelMsgService", "getMsgs", "Contact", "long", "int", "boolean", "IMsgOperateCallback"},
            {"IKernelMsgService", "getMsgsByMsgId", "Contact", "ArrayList", "IMsgOperateCallback"},
            {"IKernelMsgService", "getMsgsBySeqAndCount", "Contact", "long", "int", "boolean", "boolean",
                    "IMsgOperateCallback"},
            {"IKernelMsgService", "getMsgsIncludeSelf", "Contact", "long", "int", "boolean", "IMsgOperateCallback"},
            {"IKernelMsgService", "getMultiMsg", "Contact", "long", "long", "IGetMultiMsgCallback"},
            {"IKernelMsgService", "getOnlineFileMsgs", "Contact", "IMsgOperateCallback"},
            {"IKernelMsgService", "getRichMediaFilePathForMobileQQSend", "RichMediaFilePathInfo"},
            {"IKernelMsgService", "getTempChatInfo", "int", "String", "IGetTempChatInfoCallback"},
            {"IKernelMsgService", "multiForwardMsg", "ArrayList", "Contact", "Contact", "IOperateCallback"},
            {"IKernelMsgService", "queryMsgsWithFilterEx", "long", "long", "long", "QueryMsgsParams",
                    "IMsgOperateCallback"},
            {"IKernelMsgService", "recallMsg", "Contact", "ArrayList", "IOperateCallback"},
            {"IKernelMsgService", "reeditRecallMsg", "Contact", "long", "IOperateCallback"},
            {"IKernelMsgService", "refuseReceiveOnlineFileMsg", "Contact", "long", "IOperateCallback"},
            {"IKernelMsgService", "sendMsg", "long", "Contact", "ArrayList", "HashMap", "IOperateCallback"},
            {"IKernelMsgService", "sendShowInputStatusReq", "int", "int", "String", "IOperateCallback"},
            {"IKernelMsgService", "setAllC2CAndGroupMsgRead", "IOperateCallback"},
            {"IKernelMsgService", "setMsgEmojiLikes", "Contact", "long", "String", "long", "boolean",
                    "ISetMsgEmojiLikesCallback"},
            {"IKernelMsgService", "setMsgRead", "Contact", "IOperateCallback"},
            {"IKernelMsgService", "setSpecificMsgReadAndReport", "Contact", "long", "IOperateCallback"},
            {"IKernelMsgService", "setStatus", "StatusReq", "IOperateCallback"},
            {"IKernelMsgService", "translatePtt2Text", "long", "Contact", "MsgElement", "IOperateCallback"},
            // IKernelGroupService
            {"IKernelGroupService", "addGroupEssence", "DigestReq", "IDigestCallback"},
            {"IKernelGroupService", "addKernelGroupListener", "IKernelGroupListener"},
            {"IKernelGroupService", "batchQueryCachedGroupDetailInfo", "BatchQueryCachedGroupDetailInfoReq",
                    "IBatchQueryCachedGroupDetailInfoCallback"},
            {"IKernelGroupService", "deleteGroupBulletin", "long", "String", "String", "IOperateCallback"},
            {"IKernelGroupService", "destroyGroupV2", "DestroyGroupReq", "IOperateCallback"},
            {"IKernelGroupService", "getAllMemberList", "long", "boolean", "IGroupMemberListCallback"},
            {"IKernelGroupService", "getGroupDetailInfo", "long", "GroupInfoSource", "IOperateCallback"},
            {"IKernelGroupService", "getGroupExtList", "boolean", "IOperateCallback"},
            {"IKernelGroupService", "getGroupIdentityManageSetting", "GIMGetManageSettingReq",
                    "IGetGroupIdentityManageSettingCallback"},
            {"IKernelGroupService", "getGroupInfoForJoinGroup", "long", "boolean", "int",
                    "IGroupInfoForJoinCallback"},
            {"IKernelGroupService", "getGroupList", "boolean", "IOperateCallback"},
            {"IKernelGroupService", "getGroupMemberCardInfo", "GroupMemberCardInfoReq",
                    "IGetGroupMemberCardInfoCallback"},
            {"IKernelGroupService", "getGroupMemberLevelInfo", "long", "IOperateCallback"},
            {"IKernelGroupService", "getGroupProfileCardInfo", "GetGroupProfileCardInfoReq",
                    "IGetGroupProfileCardInfoCallback"},
            {"IKernelGroupService", "getGroupRecommendContactArkJson", "long",
                    "IGetGroupRecommendContactArkJsonCallback"},
            {"IKernelGroupService", "getGroupRemainAtTimes", "long", "IGetGroupRemainAtAllTimesOperateCallback"},
            {"IKernelGroupService", "getGroupShutUpMemberList", "long", "IOperateCallback"},
            {"IKernelGroupService", "getIdentityList", "GetIdentityListReq", "boolean", "IGetIdentityListCallback"},
            {"IKernelGroupService", "getJoinGroupLink", "GroupLinkReq", "IGetJoinGroupLinkCallback"},
            {"IKernelGroupService", "getJoinGroupNoVerifyFlag", "long", "String", "IOperateCallback"},
            {"IKernelGroupService", "getMemberExtInfo", "GroupMemberExtReq", "IGroupMemberExtCallback"},
            {"IKernelGroupService", "getSingleScreenNotifies", "boolean", "long", "int", "IOperateCallback"},
            {"IKernelGroupService", "inviteToGroup", "long", "ArrayList", "IOperateCallback"},
            {"IKernelGroupService", "kickMember", "long", "ArrayList", "boolean", "String",
                    "IKickMemberOperateCallback"},
            {"IKernelGroupService", "modifyGroupDetailInfo", "long", "GroupModifyInfo", "IOperateCallback"},
            {"IKernelGroupService", "modifyGroupDetailInfoV2", "GroupModifyInfoReq", "int", "IOperateCallback"},
            {"IKernelGroupService", "modifyGroupName", "long", "String", "boolean", "IOperateCallback"},
            {"IKernelGroupService", "modifyGroupRemark", "long", "String", "IOperateCallback"},
            {"IKernelGroupService", "modifyMemberCardName", "long", "String", "String", "IOperateCallback"},
            {"IKernelGroupService", "modifyMemberRole", "long", "String", "MemberRole", "IOperateCallback"},
            {"IKernelGroupService", "operateSysNotify", "boolean", "GroupNotifyOperateMsg", "IOperateCallback"},
            {"IKernelGroupService", "publishGroupBulletin", "long", "String", "GroupBulletinPublishReq",
                    "IOperateCallback"},
            {"IKernelGroupService", "queryCachedEssenceMsg", "EssenceKey", "IQueryCachedEssenceCallback"},
            {"IKernelGroupService", "quitGroupV2", "QuitGroupReq", "IOperateCallback"},
            {"IKernelGroupService", "removeGroupEssence", "DigestReq", "IDigestCallback"},
            {"IKernelGroupService", "reqToJoinGroup", "ReqToGroup", "IOperateCallback"},
            {"IKernelGroupService", "setGroupIdentityLevelInfo", "GIMSetGroupLevelInfoReq",
                    "ISetGroupIdentityLevelInfoCallback"},
            {"IKernelGroupService", "setGroupMsgMask", "long", "GroupMsgMask", "IOperateCallback"},
            {"IKernelGroupService", "setGroupShutUp", "long", "boolean", "IOperateCallback"},
            {"IKernelGroupService", "setHeader", "long", "String", "IOperateCallback"},
            {"IKernelGroupService", "setIdentityTitleInfo", "SetIdentityTitleInfoReq", "IOperateCallback"},
            {"IKernelGroupService", "setMemberShutUp", "long", "ArrayList", "IOperateCallback"},
            {"IKernelGroupService", "setTop", "long", "boolean", "IOperateCallback"},
            {"IKernelGroupService", "transferGroupV2", "long", "String", "String", "ITransferGroupCallback"},
            {"IKernelGroupService", "uploadGroupBulletinPic", "long", "String", "String",
                    "IUploadGroupBulletinPicCallback"},
            // IKernelBuddyService
            {"IKernelBuddyService", "addCategory", "String", "IOperateCallback"},
            {"IKernelBuddyService", "addKernelBuddyListener", "IKernelBuddyListener"},
            {"IKernelBuddyService", "approvalFriendRequest", "ApprovalBuddyRequest", "IOperateCallback"},
            {"IKernelBuddyService", "delBuddy", "DelBuddyInfo", "IOperateCallback"},
            {"IKernelBuddyService", "delCategory", "int", "IOperateCallback"},
            {"IKernelBuddyService", "getBuddyList", "boolean", "IOperateCallback"},
            {"IKernelBuddyService", "getBuddyListFromCache", "String", "BuddyListReqType"},
            {"IKernelBuddyService", "getBuddyRecommendContactArkJson", "long", "String",
                    "IGetBuddyRecommendContactArkJsonCallback"},
            {"IKernelBuddyService", "getBuddyRemark", "ArrayList"},
            {"IKernelBuddyService", "getBuddyReq", "IOperateCallback"},
            {"IKernelBuddyService", "renameCategory", "int", "String", "IOperateCallback"},
            {"IKernelBuddyService", "reqToAddFriends", "ReqToFriend", "IOperateCallback"},
            {"IKernelBuddyService", "setBatchBuddyCategory", "ArrayList", "int", "IOperateCallback"},
            {"IKernelBuddyService", "setBlock", "String", "boolean", "IOperateCallback"},
            {"IKernelBuddyService", "setBuddyCategory", "String", "int", "IOperateCallback"},
            {"IKernelBuddyService", "setBuddyRemark", "RemarkParams", "IOperateCallback"},
            {"IKernelBuddyService", "setTop", "String", "boolean", "IOperateCallback"},
            // IKernelProfileService
            {"IKernelProfileService", "getCoreInfo", "String", "ArrayList"},
            {"IKernelProfileService", "getUidByUin", "String", "ArrayList"},
            {"IKernelProfileService", "getUinByUid", "String", "ArrayList"},
            {"IKernelProfileService", "getUserDetailInfo", "String", "IOperateCallback"},
            {"IKernelProfileService", "getUserDetailInfoByUin", "long", "IDetailInfoByUinCallback"},
            {"IKernelProfileService", "getUserSimpleInfo", "boolean", "ArrayList", "IOperateCallback"},
            {"IKernelProfileService", "setBirthday", "int", "int", "int", "IOperateCallback"},
            {"IKernelProfileService", "setGander", "int", "IOperateCallback"},
            {"IKernelProfileService", "setHeader", "String", "IOperateCallback"},
            {"IKernelProfileService", "setLongNick", "String", "IOperateCallback"},
            {"IKernelProfileService", "setNickName", "String", "IOperateCallback"},
            // IKernelSearchService
            {"IKernelSearchService", "addKernelSearchListener", "IKernelSearchListener"},
            {"IKernelSearchService", "cancelSearchChatsWithKeywords", "int", "int", "String"},
            {"IKernelSearchService", "cancelSearchMsgWithKeywords", "int", "int", "String"},
            {"IKernelSearchService", "doOcrOnPicMsg", "String", "int", "int", "IOperateCallback"},
            {"IKernelSearchService", "getOcrDataByAIO", "String", "int", "IGetOcrDataCallback"},
            {"IKernelSearchService", "searchChatsWithKeywords", "ArrayList", "int", "int", "IOperateCallback"},
            {"IKernelSearchService", "searchMoreChatsWithKeywords", "int"},
            {"IKernelSearchService", "searchMoreMsgWithKeywords", "int"},
            {"IKernelSearchService", "searchMsgWithKeywords", "ArrayList", "SearchMsgWithKeywordsParams",
                    "IOperateCallback"},
            {"IKernelSearchService", "searchOcrData", "String", "String", "int", "ISearchOcrDataCallback"},
            // IKernelRichMediaService
            {"IKernelRichMediaService", "batchGetGroupFileCount", "ArrayList", "IBatchGroupFileCountCallback"},
            {"IKernelRichMediaService", "createGroupFolder", "long", "String", "IGroupItemCallback"},
            {"IKernelRichMediaService", "deleteGroupFile", "long", "ArrayList", "ArrayList",
                    "IDeleteGroupFileCallback"},
            {"IKernelRichMediaService", "deleteGroupFolder", "long", "String", "IGroupFileCommonResultCallback"},
            {"IKernelRichMediaService", "getGroupFileInfo", "long", "String", "IGroupFileInfoCallback"},
            {"IKernelRichMediaService", "getGroupFileList", "long", "GroupFileListForm"},
            {"IKernelRichMediaService", "getVideoPlayUrlV2", "Contact", "long", "long", "VideoCodecFormatType",
                    "RMReqExParams", "IVideoPlayUrlCallback"},
            {"IKernelRichMediaService", "moveGroupFile", "long", "ArrayList", "ArrayList", "String", "String",
                    "IMoveGroupFileCallback"},
            {"IKernelRichMediaService", "onlyDownloadFile", "Contact", "String", "ArrayList"},
            {"IKernelRichMediaService", "renameGroupFile", "long", "int", "String", "String", "String",
                    "IRenameGroupFileCallback"},
            {"IKernelRichMediaService", "renameGroupFolder", "long", "String", "String", "IGroupItemCallback"},
            {"IKernelRichMediaService", "searchGroupFile", "ArrayList", "SearchGroupFileParams", "IOperateCallback"},
            {"IKernelRichMediaService", "searchGroupFileByWord", "ArrayList", "ArrayList", "String", "String", "int",
                    "ISearchGroupFileCallback"},
            {"IKernelRichMediaService", "searchMoreGroupFile", "int"},
            {"IKernelRichMediaService", "transGroupFile", "long", "String", "ITransGroupFileCallback"},
            // IKernelRecentContactService
            {"IKernelRecentContactService", "getRecentContactListSyncLimit", "int"},
            // IKernelMsgListener
            {"IKernelMsgListener", "onAddSendMsg", "MsgRecord"},
            {"IKernelMsgListener", "onGroupFileInfoUpdate", "GroupFileListResult"},
            {"IKernelMsgListener", "onMsgInfoListAdd", "ArrayList"},
            {"IKernelMsgListener", "onMsgInfoListUpdate", "ArrayList"},
            {"IKernelMsgListener", "onMsgRecall", "int", "String", "long"},
            {"IKernelMsgListener", "onRecvMsg", "ArrayList"},
            {"IKernelMsgListener", "onRecvOnlineFileMsg", "ArrayList"},
            {"IKernelMsgListener", "onRichMediaDownloadComplete", "FileTransNotifyInfo"},
            {"IKernelMsgListener", "onRichMediaUploadComplete", "FileTransNotifyInfo"},
            {"IKernelMsgListener", "onSearchGroupFileInfoUpdate", "SearchGroupFileResult"},
            // IKernelGroupListener
            {"IKernelGroupListener", "onGroupExtListUpdate", "GroupExtListUpdateType", "ArrayList"},
            {"IKernelGroupListener", "onGroupListUpdate", "GroupListUpdateType", "ArrayList"},
            {"IKernelGroupListener", "onGroupMemberLevelInfoChange", "long", "GroupMemberLevelInfo"},
            {"IKernelGroupListener", "onGroupNotifiesUpdated", "boolean", "ArrayList"},
            {"IKernelGroupListener", "onGroupNotifiesUpdatedV2", "boolean", "long", "ArrayList", "ArrayList"},
            {"IKernelGroupListener", "onGroupSingleScreenNotifies", "boolean", "long", "ArrayList"},
            {"IKernelGroupListener", "onGroupSingleScreenNotifiesV2", "boolean", "long", "long", "boolean", "int",
                    "ArrayList", "ArrayList"},
            {"IKernelGroupListener", "onMemberInfoChange", "long", "DataSource", "HashMap"},
            {"IKernelGroupListener", "onMemberListChange", "GroupMemberListChangeInfo"},
            {"IKernelGroupListener", "onShutUpMemberListChanged", "long", "ArrayList"},
            // IKernelBuddyListener
            {"IKernelBuddyListener", "onBuddyReqChange", "BuddyReqInfo"},
            // IKernelSearchListener
            {"IKernelSearchListener", "onSearchChatsKeywordsResult", "SearchChatsKeywordsResult"},
            {"IKernelSearchListener", "onSearchMsgKeywordsResult", "SearchMsgKeywordsResult"},
    };

    /** 静态自检：类在不在、字段在不在、回调形状对不对。不发任何内核请求。 */
    public static JSONObject audit(Ref ref, String qqVersion) throws Exception {
        JSONObject out = new JSONObject();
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
            if (hasService(session, getter, ref.clsOrNull(NS + service[1]))) { ok++; continue; }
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
            if (hasSignature(ref, cls, entry)) { ok++; continue; }
            missing.put(new JSONObject().put("kind", "method")
                    .put("name", entry[0] + "." + entry[1])
                    .put("detail", "needs (" + String.join(",", Arrays.copyOfRange(entry, 2, entry.length)) + ")"));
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

    static boolean hasService(Class<?> session, String getter, Class<?> expected) {
        if (session == null || expected == null) return false;
        try {
            return expected.isAssignableFrom(session.getMethod(getter).getReturnType());
        } catch (NoSuchMethodException | LinkageError | SecurityException unavailable) {
            return false;
        }
    }

    /** 直接查目标方法，避免对同一个大接口的每一行都重新枚举几百个 Method。 */
    static boolean hasSignature(Ref ref, Class<?> owner, String[] entry) {
        if (owner == null) return false;
        Class<?>[] params = new Class<?>[entry.length - 2];
        for (int i = 0; i < params.length; i++) {
            String name = entry[i + 2];
            params[i] = switch (name) {
                case "int" -> int.class;
                case "long" -> long.class;
                case "boolean" -> boolean.class;
                case "String" -> String.class;
                case "ArrayList" -> ArrayList.class;
                case "HashMap" -> HashMap.class;
                case "Contact", "MemberRole" -> ref.clsOrNull("com.tencent.qqnt.kernelpublic.nativeinterface." + name);
                default -> ref.clsOrNull(NS + name);
            };
            if (params[i] == null) return false;
        }
        try {
            owner.getMethod(entry[1], params);
            return true;
        } catch (NoSuchMethodException | LinkageError | SecurityException unavailable) {
            return false;
        }
    }

    /** 方法存在性：按名字与参数个数匹配，不比对具体类型（QQ 用 long/ArrayList 等基本形状）。 */
    static boolean hasMethod(Class<?> cls, String name, int argc) {
        try {
            for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if (m.getName().equals(name) && m.getParameterCount() == argc) return true;
                }
                for (Class<?> itf : c.getInterfaces()) {
                    for (Method m : itf.getDeclaredMethods()) {
                        if (m.getName().equals(name) && m.getParameterCount() == argc) return true;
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
        if (!cls.isInterface()) return false;
        try {
            for (Method m : cls.getMethods()) {
                if (!m.getName().startsWith("on")) continue;
                Class<?>[] params = m.getParameterTypes();
                if (atLeast ? params.length < argc : params.length != argc) continue;
                if (params.length == 1 && List.class.isAssignableFrom(params[0])) return true;
                if (params.length >= 2 && params[0] == int.class && params[1] == String.class) return true;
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

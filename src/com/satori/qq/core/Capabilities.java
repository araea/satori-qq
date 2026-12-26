package com.satori.qq.core;

import com.satori.qq.net.HttpServer;
import com.satori.qq.qq.ExtraSvc;
import com.satori.qq.satori.Codec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/** {@code internal/capabilities}：这个实现端能做什么、不能做什么、曾经能做什么，一份给客户端协商用的目录。 */
final class Capabilities {
    /**
     * 0.17.0 收掉的 QQ 内核查询与本地会话状态接口。
     *
     * <p>其中 `group_remark` `group_shut_up_list` `user_detail` `mark_read` 已经在 0.29.0
     * 以扩展动作的形式回来（`ExtraSvc` 的注册表），所以从这份名单里去掉——名单只列
     * **当前**仍然没有的动作，两者不能同时成立。
     */
    private static final List<String> REMOVED_0_17 = Arrays.asList(
            "group_overview", "group_extra", "member_info", "group_member_search", "recent_contacts",
            "contact_search", "friend_relation", "profile_self", "group_honor",
            "group_active", "group_anniversary",
            "group_statistic", "voice_to_text",
            "get_resource", "offline");

    /**
     * 0.23.0 收掉的：这些在旧实现里靠通用 Java hook 才成立。`like` 在 0.53.0 改走裸 SSO
     * 通道回来了（ExtraSvc 注册表），所以名单现在是空的。
     */
    private static final Map<String, String> REMOVED_0_23 = Collections.emptyMap();

    private static final String REMOVED_0_17_WHY = "QQ 内核查询接口不再向客户端暴露";

    private Capabilities() {}

    /** 动作是不是「移除过」，是的话返回移除时的版本；从没有过返回 null。 */
    static String removedSince(String name) {
        if (REMOVED_0_23.containsKey(name)) return "0.23.0";
        if (REMOVED_0_17.contains(name)) return "0.17.0";
        return null;
    }

    static String removedWhy(String name) {
        return REMOVED_0_23.getOrDefault(name, REMOVED_0_17_WHY);
    }

    /** `removed` 段的构造：key 是动作名，value 是「哪个版本、为什么」。 */
    private static JSONObject removed() throws Exception {
        JSONObject o = new JSONObject();
        for (Map.Entry<String, String> e : REMOVED_0_23.entrySet()) o.put(e.getKey(), "0.23.0 起移除：" + e.getValue());
        for (String name : REMOVED_0_17) o.put(name, "0.17.0 起移除：" + REMOVED_0_17_WHY);
        return o;
    }

    private static JSONArray array(String... names) { return new JSONArray(Arrays.asList(names)); }

    /**
     * 会落到别人头上的动作：踢、禁言、删别人的文件、发公告、开全员通知之类。客户端据此要
     * 额外的授权，不许拿「普通写动作」的额度把这类事做掉。
     */
    private static final List<String> MANAGE = Arrays.asList(
            "essence", "special_title", "invite", "group_file_delete", "group_file_rename",
            "group_file_move", "group_file_folder_delete", "group_file_folder_rename",
            "group_bulletin_publish", "group_bulletin_delete", "group_quit",
            "group_join_noverify", "online_file_refuse", "group_file_trans",
            "group_kick", "group_mute", "group_transfer", "group_destroy", "group_settings");

    /**
     * 标准方法的参数说明。只写常用的那几个：客户端真正需要读的是下面
     * {@code internal} 动作的说明，标准方法照 Satori 规范走。
     */
    private static Map<String, String> params(String... kv) {
        Map<String, String> out = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) out.put(kv[i], kv[i + 1]);
        return Collections.unmodifiableMap(out);
    }

    private static final Map<String, String> STANDARD_PARAMS = params(
            "message.create", "channel_id, content",
            "message.get", "channel_id, message_id",
            "message.list", "channel_id, next?, limit?, order?",
            "message.delete", "channel_id, message_id",
            "channel.get", "channel_id",
            "channel.list", "guild_id, next?",
            "channel.mute", "channel_id, duration（毫秒；0 解除）",
            "channel.update", "channel_id, name?",
            "guild.get", "guild_id",
            "guild.list", "next?",
            "guild.member.get", "guild_id, user_id",
            "guild.member.list", "guild_id, next?",
            "guild.member.kick", "guild_id, user_id, permanent?",
            "guild.member.mute", "guild_id, user_id, duration（毫秒）",
            "guild.member.role.set", "guild_id, user_id, role_id",
            "guild.member.role.unset", "guild_id, user_id, role_id",
            "guild.member.role.list", "guild_id, user_id",
            "guild.role.list", "guild_id, next?",
            "reaction.create", "channel_id, message_id, emoji_id",
            "reaction.delete", "channel_id, message_id, emoji_id, user_id?",
            "reaction.list", "channel_id, message_id, emoji_id?, next?",
            "user.get", "user_id",
            "friend.list", "next?",
            "friend.delete", "user_id",
            "friend.approve", "message_id, approve",
            "guild.approve", "message_id, approve, comment?",
            "guild.member.approve", "message_id, approve, comment?",
            "upload.create", "type, filename?（multipart 上传）",
            "user.channel.create", "user_id, guild_id?",
            "login.get", "无参数");

    /**
     * 机器可读的能力目录：一条一行，名字、读写/管理分类、参数说明、别名与「会不会改动
     * QQ 那边」都在里面。
     *
     * <p>标准方法与内部动作混在一张表里，是因为调用方要回答同一个问题：「这棵树上有哪些
     * 果子能摘、摘哪个要打招呼」。从前这些只散在文档与 {@code params} 字符串里，智能体
     * 只能靠人一条条写进工具 Schema——QQ 端多接一个动作，客户端就得等一次发版。有了这份
     * 目录，客户端把名字与参数说明原样交给模型就能用（acumen 1.37 起就是这么做的）。
     */
    private static JSONArray catalog() throws Exception {
        JSONArray out = new JSONArray();
        for (String method : Identity.STANDARD_METHODS) {
            boolean mutating = OutboundGuard.isMutation(method);
            out.put(catalogEntry(method, mutating ? (MANAGE.contains(method) ? "manage" : "write") : "read",
                    STANDARD_PARAMS.getOrDefault(method, ""), mutating, new JSONArray(), "标准 Satori 方法"));
        }
        // 核心内部动作：与本类 actions 那份名单同一来源，避免两处口径打架。
        for (String name : CORE_ACTIONS) {
            String kind = CORE_READ.contains(name) ? "read" : (MANAGE.contains(name) ? "manage" : "write");
            out.put(catalogEntry(name, kind, paramsHint(name), !"read".equals(kind),
                    new JSONArray(), noteOf(name)));
        }
        for (ExtraSvc.Spec spec : ExtraSvc.actions()) {
            String kind = !spec.write ? "read" : (MANAGE.contains(spec.name) ? "manage" : "write");
            out.put(catalogEntry(spec.name, kind, spec.params, spec.write,
                    new JSONArray(Arrays.asList(spec.alias)), "QQ 内核扩展动作"));
        }
        return out;
    }

    private static String paramsHint(String name) {
        return switch (name) {
            case "poke" -> "channel_id|guild_id?, user_id (private:uin may supply target)";
            case "invite" -> "guild_id, user_id";
            case "reaction_clear" -> "channel_id, message_id, emoji_id?; scope=self";
            case "reaction_summary" -> "channel_id, message_id; cached counts and self flags";
            case "card" -> "guild_id, user_id?, card；批量改本号：guild_ids[] 或 all:true";
            case "special_title" -> "guild_id, user_id, title";
            case "title_display" -> "guild_id, show?";
            case "title_wear" -> "guild_id, title_id?|role?（owner/admin/level/off）|name?，title?（≤6字，群主专属），strategy?（auto/identity/special），verify?，settle_ms?";
            case "honor_display" -> "guild_id, show?";
            case "sign" -> "guild_id";
            case "essence" -> "guild_id, message_id, remove?";
            case "dice", "rps" -> "channel_id|guild_id";
            case "get_forward" -> "id 或 native:<父消息 ID>，可选 channel_id";
            case "chat_screenshot" -> "channel_id, start_message_id, end_message_id（含端点，最多 40 条）";
            case "message_search" -> "keyword；可选 channel_id|guild_id、user_id、before/after（unix 秒）、limit（≤50）、mode（auto/kernel/local）、next；默认走 QQ 本地全文索引（整段历史），按时间倒序";
            case "message_context" -> "message_id；可选 before/after（各 ≤40）；取同频道前后文";
            case "message_forward" -> "message_id 或 message_ids[]（同一来源）, target 或 targets[]（群号 / private:QQ号，≤10）, channel_id?（来源，消息不在缓存时用）";
            case "voice_to_text" -> "message_id, channel_id?, wait?（秒，默认 12）；返回 {text}";
            case "request_list" -> "refresh?（默认 true）；返回 {data:[未处理的 friend-request / guild-member-request / guild-request 事件]}";
            case "media.info" -> "uri（internal: 资源链接）；返回统一 MediaRef 元数据";
            default -> "";
        };
    }

    private static String noteOf(String name) {
        return switch (name) {
            case "reaction_clear" -> "撤掉自己在某条消息上的表态";
            case "card" -> "改群名片；带 user_id 时是管理动作";
            case "special_title" -> "设置群专属头衔（需群主或管理员）";
            case "essence" -> "加/撤群精华（需群主或管理员）";
            case "get_forward" -> "展开合并转发";
            case "chat_screenshot" -> "把一段群聊截成一张图";
            case "message_search" -> "按关键词检索 QQ 本地整段聊天历史；无 channel_id 时扫最近会话与全部群";
            case "message_context" -> "取某条消息同频道的前后几条";
            case "message_forward" -> "把已有消息原样转发到别的群或私聊（媒体不重传）";
            case "voice_to_text" -> "QQ 自带的语音转文字";
            case "request_list" -> "还没处理的好友申请、入群申请与群邀请";
            case "media.info" -> "读取 internal 媒体的 owner/mime/filename/sha256/TTL/range 元数据";
            case "capabilities" -> "这份目录本身";
            case "compat", "selftest" -> "内核兼容性自检";
            case "restart" -> "重启 QQ 进程";
            case "clean_cache" -> "清理模块的临时文件";
            case "status", "version" -> "模块运行状况与版本";
            case "stealth" -> "痕迹自检：maps、线程名、环境变量、宿主目录、hidden API 豁免";
            default -> "QQ 专有扩展动作";
        };
    }

    private static JSONObject catalogEntry(String name, String kind, String params, boolean mutating,
            JSONArray aliases, String note) throws Exception {
        return new JSONObject()
                .put("name", name)
                .put("kind", kind)
                .put("params", params)
                .put("mutating", mutating)
                .put("aliases", aliases)
                .put("note", note);
    }

    /** 这份实现端认不认这个名字（标准方法、核心内部动作或内核扩展）。 */
    static boolean declares(String name) {
        return Identity.serves(name) || CORE_ACTIONS.contains(name) || ExtraSvc.find(name) != null;
    }

    /** 只读的内部动作（与 {@link #CORE_ACTIONS} 同一份名单的子集）。 */
    private static final List<String> CORE_READ = Arrays.asList(
            "get_forward", "reaction_summary", "title_display", "chat_screenshot",
            "message_search", "message_context", "voice_to_text", "request_list",
            "media.info", "media_info", "search_probe", "status", "version", "capabilities",
            "compat", "stealth");

    /** 核心内部动作的完整名单；目录、`actions` 与 {@link #declares} 共用。 */
    private static final List<String> CORE_ACTIONS = Arrays.asList(
            "poke", "invite", "reaction_clear", "reaction_summary",
            "card", "special_title", "title_display", "honor_display", "sign", "essence",
            "dice", "rps", "get_forward", "chat_screenshot", "message_search", "message_context",
            "message_forward", "voice_to_text", "request_list", "media.info", "search_probe",
            "capabilities", "compat", "status", "version", "stealth", "clean_cache", "restart");

    private static volatile JSONObject cached;

    /** The catalog is immutable for the lifetime of the process; build it once. */
    static JSONObject build() throws Exception {
        JSONObject existing = cached;
        if (existing != null) return existing;
        synchronized (Capabilities.class) {
            existing = cached;
            if (existing == null) {
                existing = buildFresh();
                cached = existing;
            }
            return existing;
        }
    }

    static boolean isWriteAction(String name) {
        if (Identity.serves(name)) return OutboundGuard.isMutation(name);
        if (CORE_ACTIONS.contains(name)) return !CORE_READ.contains(name);
        ExtraSvc.Spec spec = ExtraSvc.find(name);
        return spec != null && spec.write;
    }

    static boolean isReadAction(String name) {
        if (Identity.serves(name)) return !OutboundGuard.isMutation(name);
        if (CORE_ACTIONS.contains(name)) return CORE_READ.contains(name);
        ExtraSvc.Spec spec = ExtraSvc.find(name);
        return spec != null && !spec.write;
    }

    private static JSONObject buildFresh() throws Exception {
        JSONArray actions = new JSONArray(CORE_ACTIONS);
        JSONObject params = new JSONObject()
                .put("poke", "channel_id|guild_id?, user_id (private:uin may supply target)")
                .put("reaction_clear", "channel_id, message_id, emoji_id?; scope=self")
                .put("reaction_summary", "channel_id, message_id; cached counts and self flags")
                .put("invite", "guild_id, user_id")
                .put("card", "guild_id, user_id?, card；批量改本号：guild_ids[] 或 all:true")
                .put("special_title", "guild_id, user_id, title；别名 set_group_special_title")
                .put("title_display", "guild_id, show?（省略 show/enable 则只读当前开关状态，不写）")
                .put("honor_display", "guild_id, show?")
                .put("sign", "guild_id")
                .put("essence", "guild_id, message_id, remove?")
                .put("dice", "channel_id|guild_id")
                .put("rps", "channel_id|guild_id")
                .put("get_forward", "id 或 native:<父消息 ID>，可选 channel_id")
                .put("chat_screenshot", "channel_id, start_message_id, end_message_id（含端点，最多 40 条；返回 PNG internal: 资源）")
                .put("message_search", "keyword；可选 channel_id|guild_id、user_id、before/after（unix 秒）、limit（≤50）、mode（auto/kernel/local）、next；默认走 QQ 本地全文索引（整段历史），按时间倒序")
                .put("message_context", "message_id；可选 before/after（各 ≤40）；取同频道前后文")
                .put("message_forward", "message_id 或 message_ids[]（同一来源）, target 或 targets[]（群号 / private:QQ号，≤10）, channel_id?（来源，消息不在缓存时用）")
                .put("voice_to_text", "message_id, channel_id?, wait?（秒，默认 12）；返回 {text}")
                .put("request_list", "refresh?（默认 true）；返回 {data:[未处理的 friend-request / guild-member-request / guild-request 事件]}")
                .put("search_probe", "keyword, chat_type?, peer_uid?, page_limit, search_fields?, search_id?；诊断本地 FTS 原始回包")
                .put("compat", "force?")
                .put("stealth", "无参数；返回 maps / threads / env / files / native 五段");
        JSONArray reads = new JSONArray(CORE_READ);
        List<String> writeActions = new ArrayList<>();
        for (String name : CORE_ACTIONS) if (!CORE_READ.contains(name)) writeActions.add(name);
        JSONArray writes = new JSONArray(writeActions);
        // 0.29.0 起的扩展动作来自 ExtraSvc 的注册表，目录由它生成，不手抄第二份。
        for (ExtraSvc.Spec spec : ExtraSvc.actions()) {
            actions.put(spec.name);
            params.put(spec.name, spec.params);
            (spec.write ? writes : reads).put(spec.name);
            for (String alias : spec.alias) params.put(alias, "别名，等价于 " + spec.name);
        }
        JSONObject extension = new JSONObject()
                .put("standard_methods", Identity.standardMethods())
                .put("event_types", array("message-created", "message-deleted",
                        "guild-added", "guild-updated", "guild-removed",
                        "channel-added", "channel-updated", "channel-removed",
                        "guild-member-added", "guild-member-updated", "guild-member-removed",
                        "reaction-added", "reaction-removed",
                        "friend-request", "guild-member-request", "guild-request",
                        "internal", "login-updated"))
                .put("message_elements", array("text", "at", "sharp", "quote", "emoji", "a", "br", "p",
                        "img", "audio", "video", "file", "message"))
                .put("catalog", catalog())
                .put("special_faces", new JSONObject()
                        .put("dice", Codec.DICE_FACE).put("rps", Codec.RPS_FACE)
                        .put("face_type", GroupOps.SPECIAL_FACE_TYPE))
                .put("params", params)
                .put("read_actions", reads)
                .put("write_actions", writes)
                .put("removed", removed())
                .put("contract_receipt", true)
                .put("media_info", true)
                .put("app_version", SatoriHub.APP_VERSION)
                .put("contract", "satori-link/v1");
        JSONObject out = new JSONObject()
                // 与 satori-wx 共用的口径：adapter / version / platform / methods / events / elements / actions /
                // unsupported / limits / platform_profile，另附可校验的能力摘要 digest。
                .put("contract", "satori-link/v1")
                .put("adapter", Identity.ADAPTER)
                .put("version", SatoriHub.APP_VERSION)
                .put("platform", Identity.PLATFORM)
                .put("platform_profile", Identity.platformProfile())
                .put("methods", Identity.standardMethods())
                .put("events", array("message-created", "message-deleted", "guild-added", "guild-updated", "guild-removed",
                        "channel-added", "channel-updated", "channel-removed", "guild-member-added",
                        "guild-member-updated", "guild-member-removed", "reaction-added", "reaction-removed",
                        "friend-request", "guild-member-request", "guild-request", "internal", "login-updated"))
                .put("elements", array("text", "at", "sharp", "quote", "emoji", "a", "br", "p", "img", "audio", "video", "file", "message"))
                .put("actions", actions)
                .put("unsupported", array("reaction.clear", "message.update", "channel.create", "channel.delete",
                        "guild.role.create", "guild.role.update", "guild.role.delete"))
                .put("limits", new JSONObject()
                        .put("upload_bytes", HttpServer.MAX_UPLOAD_BYTES)
                        .put("media_max_bytes", HttpServer.MAX_UPLOAD_BYTES)
                        .put("inline_media_bytes", 12L << 20)
                        .put("inline_image_bytes", 8L << 20)
                        .put("message_elements", 8)
                        .put("messages_per_request", 16)
                        .put("images_per_message", 4)
                        .put("send_timeout_ms", 30_000)
                        .put("media_ttl_ms", 300_000)
                        .put("media_received_ttl_ms", 604_800_000L)
                        .put("media_streaming", true)
                        .put("media_range", true)
                        .put("replay_events", 4096)
                        .put("heartbeat_ms", 15_000))
                .put("platform_extension", extension);
        // Capabilities payload itself must stay contract-shaped; the digest covers the payload
        // without `digest` using canonical sorted-key JSON (same as host/Rust).
        JSONObject payload = new JSONObject();
        for (Iterator<?> it = out.keys(); it.hasNext(); ) {
            String k = String.valueOf(it.next());
            if ("contract".equals(k) || "adapter".equals(k) || "platform".equals(k) || "version".equals(k)) continue;
            payload.put(k, out.opt(k));
        }
        payload.put("updated_at_ms", System.currentTimeMillis());
        payload.put("version", 1);
        payload.put("digest", Json.sha256Hex(Json.canonical(payload)));
        // Keep contract/adapter/platform/version at the top level for direct /internal/capabilities
        // readers while the payload remains the canonical capability snapshot.
        out.put("digest", payload.opt("digest"));
        out.put("updated_at_ms", payload.opt("updated_at_ms"));
        out.put("version", payload.opt("version"));
        // Capability snapshot is strictly contract-shaped; platform metadata lives in
        // platform_extension and never at the top level.
        out.remove("contract");
        out.remove("adapter");
        out.remove("platform");
        return out;
    }
}

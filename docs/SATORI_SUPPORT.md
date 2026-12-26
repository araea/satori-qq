## 统一契约（0.66.0 / satori-link/v1）

- **鉴权**：HTTP Bearer 或 `access_token` query、WS `op=3` 或 query token，常量时间比较；401/403、WS 4004/4008。
- **READY/会话/重放**：READY 保留 Satori 顶层字段并携带 `contract/kind/layer/session{id,epoch}/sequence/timestamp_ms/payload{logins,capabilities,resume}`；session epoch 持久化单调、session id 随机；事件带稳定 `event_id`/`sequence`/`timestamp_ms`；`resume` 只接受同 session 且光标在窗口内的回放。
- **能力快照**：`internal/capabilities` 返回 `digest/version/updated_at_ms/methods/events/elements/actions/unsupported/limits/platform_profile/platform_extension`；平台内核（QQ 9.5.x/内核回调/WebUI 旧字段）隔离在 `platform_extension`，canonical digest 与宿主/微信端一致。
- **发送回执**：`message.create` 支持 `Idempotency-Key` 与 `X-Satori-Contract: 1`；返回统一 `SendReceipt`（`status`: sent/accepted/partial/unknown/failed，`retry_class`: never/safe_immediate/safe_after_delay/unknown_outcome）；QQ 内核回调、上线稳定期、出站队列、熔断、限频与 outcome unknown 统一映射；幂等账本持久化 24h，部分发送带 `sent_count/message_ids/error`。
- **统一媒体**：`upload.create` 请求体流式落盘并增量 SHA-256（文件上限见 `limits.upload_bytes`），返回 `MediaRef`（owner_login/mime/filename/size/sha256/max_bytes/streaming/range/ttl_ms/expires_at_ms）；临时上传 TTL 5 分钟、接收媒体 7 天并定期清理；`GET/HEAD /v1/proxy/...` 支持 Range/ETag/`X-Media-Owner`/`X-Media-Sha256`/`Expires`，416 返回 JSON 错误并区分 `media_not_found`/`media_expired`；`internal/media.info` 查询元数据；移除无条件 base64 猜测。
- **健康/状态/错误**：`GET/HEAD /healthz` 与 `internal/status` 返回公共统计 `contract/ok/version/platform_adapter/capabilities/connections/send/events/heartbeat/media/queue/circuit/uptime_ms` 与 `platform_extension`；错误统一 `{contract,code,message,category,retry_class,retry_after_ms,diagnostic_ref,platform_error}`。
- 仍适配 QQ 9.5.5（17558）并兼容 9.5.0（17430）。

# Satori v1 接口

列出 QQ 9.5.5（NT，构建 17558）与 9.5.0（17430）已核验的接口、事件与消息元素。

`typing` 与 `mark_read` 是实验性 JNI 扩展，不属于标准 Satori。内核回调以现场回执为准，超时不可推断为成功或失败。`typing` 是给人看的状态、不是消息：它不过出站闸门，不占每分钟发送额度，也不会排在真正要说的话前面。

## 连接约定

- **HTTP**：`POST /v1/{resource}.{method}`，JSON body，`upload.create` 用 multipart。`Satori-Platform` 与 `Satori-User-ID` 省略、留空或为 `0` 时按未指定处理，只有明确指向别的平台（非 `red`）或别的账号才回 403（官方服务端的 `login not found`）。
- **状态码**：缺失鉴权 401，令牌不对 403（WebSocket 的 IDENTIFY 令牌不对用 4004 关闭）。标准方法在 QQ 上没有对应能力回 404（不是 501），`GET` 打到方法路由回 405，参数缺失或格式错误 400，请求体超过 64 MiB 回 413。
- **错误体**：每个非 2xx 响应都是 `{"code": "<机器可读的短名>", "message": "<给人看的>"}`，客户端按 `code` 判断。常用的：`missing_token` / `invalid_token`、`login_not_found`、`unsupported_method`（404）、`invalid_request`、`payload_too_large`（413，`message` 里写着单个文件的上限）、`kernel_offline`、`session_stabilizing`、`outbound_queue_full` / `outbound_queue_timeout` / `outbound_circuit_open`（503）、`outbound_rate_limited`（429）。
- **暂时不可用**：请求在交给 QQ 之前被挡下（内核离线、上线后的稳定期、出站队列满、熔断中）回 **503**，超出每分钟发送额度回 **429**。能给出恢复时间的带 `Retry-After`（秒）。这几种情况消息没有发出，原样再发一次是安全的。内核离线没有可承诺的时间，不带 `Retry-After`。发出之后才出的错（`send outcome unknown`）不在此列。
- **事件**：`GET /v1/events` 升级 WebSocket，须在 10 秒内发 `IDENTIFY`，服务端回 `READY` 与 `EVENT`。省略 `sn` 建新会话，`sn=0` 回放缓冲区内 `sn>0` 的事件。账号未知时不发 `READY`，可知后补发。
- `READY` 里的登录账号就是之后每个请求要带回来的 `Satori-User-ID`。
- **官方客户端的登录域内路由**：动作 `POST /v1/internal/{platform}/{selfId}/_api/{name}`（`bot.internal.*`，参数按 `JsonForm` 编码，带 `Satori-Pagination: true` 时回 `{data, …}`）、资源 `GET /v1/internal/{platform}/{selfId}/_tmp/{id}`（`upload.create` 返回的 `internal:` 回落地址，免令牌）。两者只服务本机登录自身，其他登录 404。`POST /v1/internal/{name}` 是模块自己的简写。
- `POST /v1/meta` 取元信息；`POST /v1/meta/webhook.create`（`url`、`token?`）/ `webhook.delete`（`url`）登记或撤掉 WebHook，与官方服务端同形：每个事件（含 `login-updated`）原样 POST 到登记的地址，头里带 `Satori-Opcode: 0` 与 `Authorization: Bearer <token>`。登记写在模块数据目录的 `webhooks.json`，QQ 进程重启后接着推；每个地址一条队列、按序送达、不重试（对方挂了丢的是它自己的事件，要补就用 WebSocket 的 `sn`）。元信息 API 不看 `Satori-Platform` / `Satori-User-ID`。`GET`（及 `HEAD`，不带正文、`Content-Length` 照旧）`/v1/proxy/{url}` 代理本机资源，不需要任何头：不是合法 URL 或 `internal:` 格式不对回 400，登录或资源不存在 404，合法但不在 `proxy_urls` 的外链 403。本实现不下载外链，`proxy_urls` 恒为空。回包按块从文件读出，不整份进堆；支持单段 `Range`（`bytes=a-b`、`a-`、`-n` 回 206，越界 416，多段忽略当整份回）。
- **分页**：`guild.list`、`guild.member.list`、`guild.role.list`、`guild.member.role.list`、`channel.list`、`friend.list` 返回 `{data, next?}`。不带 `next` / `limit` 时一次给完，带时按偏移分页，`next` 是下一次的偏移量。非法令牌返回 400，不会悄悄从头重放。`message.list` 双向分页，见下表。
- `platform` 为 `red`，`adapter` 为 `satori-qq`。群频道的 `channel.id` 与 `guild.id` 均为群号、`channel.type=0`，私聊频道为 `private:{uin}`、`channel.type=1`。
- 消息 ID 用 QQ NT `msgId` 字符串，历史游标用 `message_seq`。`<quote>` 与 `[CQ:reply]` 的 `id` 可直接用于 `message.get` 与 `message.delete`。

QQ 没有等价能力的方法返回 404。下表中「受限」表示本地调用正确，结果可能受 QQ 服务端权限或风控限制。

## 标准方法

| 方法 | 状态 | 说明 |
| --- | --- | --- |
| `login.get` | 支持 | 登录账号、在线状态与功能列表 |
| `message.create` | 支持 | 发送消息；标准 `<message>` 可拆分多条，`<message forward>` 使用合并转发 |
| `message.get` | 支持 | 按 QQ `msgId` 查询，也接受当前进程内的旧式存储 ID |
| `message.list` | 支持 | `before`、`after`、`around` 双向分页，游标为 `message_seq` |
| `message.delete` | 支持 | 按 QQ `msgId` 撤回 |
| `channel.get` / `channel.list` | 支持 | 每个群映射为一个文字频道 |
| `channel.update` | 支持 | 群主或管理员修改群名与群头像 |
| `channel.mute` | 支持 | 全员禁言。`duration` 为毫秒，`0` 解除；也可只传 `enable`，`false` 解除、`true` 表示停到手动解除（按 30 天上限计时） |
| `user.channel.create` | 支持 | 创建 `private:{uin}` 私聊频道 |
| `guild.get` / `guild.list` | 支持 | 查询群；群资源另带扩展字段 `member_count` / `max_member_count`（内核群列表缓存里的人数，读不出时不带） |
| `guild.member.get` / `guild.member.list` | 支持 | 查询成员及 owner、admin、member 角色；扩展字段 `last_sent_at`（QQ 服务器记的最后发言，毫秒，0 = 进群后没说过话）与 `level`（群聊等级，取内核 `memberRealLevel`，旧字段 `memberLevel` 仅在缺失时回落）。`guild.member.get` 先读本地成员表，表里没有才向服务器重拉一遍（最多等 4 秒）；`guild.member.list` 带 `refresh: true` 先向服务器重拉名单 |
| `guild.member.kick` | 支持 | `permanent` 对应拒绝再次加群 |
| `guild.member.mute` | 支持 | `duration` 单位为毫秒 |
| `guild.member.role.set` / `unset` | 支持 | 仅支持 `role_id=admin` |
| `guild.member.role.list` | 支持 | 返回该成员的角色，取值同 `guild.role.list` |
| `guild.role.list` | 支持 | 返回 owner、admin、member |
| `user.get` | 支持 | 查询用户资料 |
| `friend.list` / `friend.delete` | 支持 | 查询或删除好友，删除时不额外拉黑 |
| `friend.approve` | 受限 | 处理好友申请，`message_id` 为申请 flag |
| `guild.approve` / `guild.member.approve` | 受限 | 处理群邀请或加群申请 |
| `reaction.create` / `delete` / `list` | 支持 | `emoji_id` 为表情 ID，只能操作自己的表态 |
| `reaction.clear` | 不支持 | 标准语义是清除所有用户的表态，QQ JNI 无此能力；清自己的用 `internal/reaction_clear` |
| `upload.create` | 支持 | 上传多个文件，返回 `internal:red/{uin}/_tmp/{id}`；请求体流式落盘，进堆的只有一个 128 KiB 窗口，单个文件上限见 `limits.upload_bytes` |
| `message.update` / `channel.create` / `channel.delete` | 不支持 | 返回 404 |
| `guild.role.create` / `update` / `delete` 及其余表态管理 | 不支持 | 返回 404 |

QQ 只能为当前登录号添加或撤销表态，因此 `reaction.delete` 传其他 `user_id` 时返回 400，`reaction.list` 必须提供 `emoji_id`，只在第一页合并自己的表态。明确的内核错误不会伪装成空列表。

`message.create` 的 `forward_mode` 可设为 `auto`、`native` 或 `fake`，`auto` 优先使用 QQ 原生合并转发。`channel.update.data.avatar` 接受本地路径、`file:`、`http(s):`、`data:` 与 `internal:`。全员禁言的自动解除计时不跨 QQ 进程重启保留。

### 有时效的消息

`message.create` 的 `satori_qq` 扩展用于复读等允许丢弃的即时回复：

```json
{
  "channel_id": "123",
  "content": "哈哈",
  "satori_qq": {
    "if_latest_message_id": "触发本次回复的 message.id",
    "expires_at": 1788870003000
  }
}
```

两个字段必须一起提供。`expires_at` 为 Unix 毫秒截止时间，`if_latest_message_id` 必须仍是本进程最近向应用推送的该频道消息 ID。取得出站队列发送权后，以及媒体转换、重试等待后交给 QQ 内核前，各检查一次。任意新消息都会让旧条件失效。过期、频道状态未知或已被淘汰时跳过发送并返回 `[]`，不计作 QQ 发送失败，不触发熔断。多条拆分发送只返回已发送的部分。

调用方与实现端的系统时钟应保持一致。频道状态最多保留 4096 项，历史回放不更新频道状态。

## QQ 扩展方法

`POST /v1/internal/{name}`。写操作按顺序执行，受限频与熔断保护。

### 能力目录（`catalog`）

`internal/capabilities` 的返回里有 `catalog`，一条能力一行：

```json
{"name":"group_remark","kind":"write","params":"guild_id, remark","mutating":true,
 "aliases":["set_group_remark"],"note":"QQ 内核扩展动作"}
```

- `kind`：`read`（只看，重复调用没有副作用）、`write`（会改 QQ 那边的状态）、`manage`（落在别人头上：踢、禁言、删别人的文件、发公告、开全员通知）。客户端按它决定要不要额外的授权与额度。
- `params`：参数说明，与老字段 `params` 同一份文字。`aliases` 是等价的别名。
- 标准方法、核心内部动作与 `ExtraSvc` 注册表全在同一张表里，由各自的唯一注册表生成。内核多接一个动作，这里就有它，客户端不必等一次发版；acumen 1.37 起把它原样交给模型（`satori_action` 的 `action: capability`）。

### 幂等调用信封

`POST /v1/internal/call`，body：`{"action":"group_file_upload","params":{…},"key":"…"}`。

- `action` 取 `catalog` 里任何一个名字（标准方法也认），`params` 原样转给那条动作，`key` 可省。
- 给了 `key` 时**同一把钥匙只真正执行一次**：重发拿回第一次那份回执，多一个 `"replayed": true`。回执丢在半路（超时、连接被掐、客户端重启）时重发是安全的。
- 成功回 `{"ok":true,"action":…,"replayed":false,"result":…}`；失败仍是统一的 `{code,message}`，HTTP 状态照旧。
- 只有「调用方该知道的失败」（参数不对、对象不存在）会被记住并原样回放；限流（429）与内核离线（503）不记账，重发就真的再试一次。
- 账本只留 5 分钟、最多 128 条：它是给「刚刚那一下」补的，不是长期历史。

动作名从来不存在时回 `404 code=unknown_action`；移除过的动作仍是 `404 code=removed_action`（带版本与原因）。

| 类别 | 方法 | 说明 |
| --- | --- | --- |
| 互动 | `poke` / `invite` | 戳一戳、邀请入群；poke 支持 `channel_id`（群号或 `private:QQ号`） |
| 提及 | `at_all_quota` | 本号此刻能否在该群 @全体成员、今天还剩几次，见下 |
| 表态 | `reaction_summary` / `reaction_clear` | 消息的回应计数与自己是否回应；仅清除自己的回应 |
| 群成员 | `special_title` / `card` | 设置群头衔或群名片；`special_title` 只设头衔，不带显示开关参数。`card` 不带 `user_id` 时改本号；带 `guild_ids[]` 或 `all:true` 一次改本号在多个群的名片（每个群单独过出站闸门，回执逐群列出） |
| 群身份 | `title_list` / `title_wear` | 读群身份目录（群主 300、管理员 301、群主授予的专属头衔 302、群等级 315）与账号在本群的角色；给自己佩戴 / 更换 / 摘下。`role` 认 `owner`/`admin`/`level`/`off` 与中文，`title` 是群主专属的六字以内文字，`strategy` 认 `auto`/`identity`/`special`，`verify` 回读确认。300/301 只有真的拥有角色才戴得上；普通成员要用「群主 / 管理员」字样，需要群主写一枚专属头衔 |
| 群显示 | `title_display` / `honor_display` | 群头衔、群荣誉的显示开关；不带 `show` / `enable` 时只读当前状态，不写 |
| 群消息 | `sign` / `essence` | 群打卡；设置或取消精华消息。`essence` 附带 `guild_id` 时，本进程没缓存过的旧消息也能由内核补取 |
| 特殊消息 | `dice` / `rps` | 发送 QQ 原生骰子或猜拳（超级表情） |
| 消息检索 | `message_search` / `message_context` | 默认走 QQ 本地全文索引，检索**整段聊天历史**（不是本进程见过的四千条）：`keyword`，可选 `channel_id` / `guild_id`、`user_id`、`before` / `after`（unix 秒）、`limit` ≤ 50、`mode`（`auto` / `kernel` / `local`）、`next`（翻页令牌）、`scan_chats`（全库时最多看多少个会话，≤256，默认 128）。不带 `channel_id` 时先做会话级检索，再只对真的命中的会话补消息；按时间倒序。`message_context` 以一条消息为中心取同频道前后文（各 ≤ 40 条），中心消息不在本地环时按 `msgSeq` 从内核历史取。只读、不占出站额度 |
| 转发 | `message_forward` | 把已有消息原样转发到别的群或私聊：`message_id` 或 `message_ids[]`（同一来源，≤100），`target` 或 `targets[]`（群号或 `private:QQ号`，≤10），消息不在缓存里时加来源 `channel_id`。走 QQ「转发」菜单那条内核调用 `forwardMsg`，图片、文件、语音不重新上传；目标会话里是本号发的新消息，不显示「转发自」 |
| 语音 | `voice_to_text` | QQ 自带的语音转文字（长按语音「转文字」）：`message_id`，可选 `channel_id`、`wait`（秒，默认 12，≤25）。回 `{text, cached}`；内核把识别结果写回那条消息，同一条再问直接读缓存 |
| 申请 | `request_list` | 还没处理的好友申请、入群申请与群邀请，形状与推送的 `friend-request` / `guild-member-request` / `guild-request` 一样（`message.id` 就是 `*.approve` 要的 ID）。默认先让内核重拉一遍（`refresh:false` 只读缓存）。客户端重启、错过事件时用它补 |
| 消息读取 | `get_forward` / `chat_screenshot` | `chat_screenshot` 的范围渲染见下；`get_forward` 读取合并转发。`id` 是转发卡片里的 resId，或 `native:<父消息 ID>`。resId 走伪造节点协议，NT 客户端发的图片会整段丢失；`native:` 走 QQ 内核，图片、逐条消息 ID 与时间都在，优先使用。父消息不在模块缓存里时（模块重启或消息较旧）附带 `channel_id` 即可读取 |
| 能力查询 | `capabilities` / `help` / `compat` | `capabilities` 与 satori-wx 共用一份口径（另见下面的能力目录与幂等信封）：`adapter`、`version`、`platform`、`standard_methods`（与 `login.features` 同源）、`unsupported`、`event_types`、`message_elements`（`message.create` 接受的元素）、`limits`（`upload_bytes`：`upload.create` 单个文件的字节上限，acumen 取片时按它收窄），再加本实现端的扩展动作清单（`actions`、`params`、`removed`）；`compat` 是内核接口面静态自检与运行时调用观测，QQ 升级后先跑它，`force=true` 强制重算 |
| 状态查询 | `status` / `version` | 健康状态或版本 |
| 维护 | `restart` / `clean_cache` | 退出 QQ 进程、立刻清理模块的临时文件（平时每小时自动收一次） |

### 全库消息检索

`POST /v1/internal/message_search` 与本进程的 `MsgStore` 无关：它调用 QQ 聊天记录搜索页同一条本地
FTS（`IKernelSearchService.searchMsgWithKeywords` / `searchChatsWithKeywords`），覆盖 `nt_msg.db`
里的整段历史，包括模块启动前、重启后和从未推送过的消息。

```json
{"keyword":"灵宠","channel_id":"194825405","limit":20}
```

- **指定会话**：`channel_id` 为群号或 `private:QQ号`。返回 `source=kernel_fts`、`scanned=1`、
  `elapsed_ms` 与 `data`；每条含 `message_id`、`channel_id`、`user_id`、`time`、`message_seq`、
  `text`、`sender{nickname,card}`。`has_more=true` 时把 `next` 原样带回来继续翻，翻页令牌
  120 秒内有效；服务端只对内核 `searchMoreMsgWithKeywords` 续取，不重跑第一页。
- **不指定会话**：先做一次会话级检索（`searchChatsWithKeywords`），拿到命中的会话摘要；
  摘要里自带 `msgItem` 的直接用，没有消息样本的会话再各自补一页。`scan_chats` 只限制
  兜底路径最多扫多少个会话，不会截断会话级检索的结果。`source=kernel_fts`，`partial=true`
  表示有会话没在预算内返回。
- **模式**：`auto`（默认）内核优先、失败/索引未就绪时用本进程四千条兜底；`kernel` 只用内核，
  不可用回 503 `kernel_search_unavailable`；`local` 只搜本进程见过的消息（旧行为，便于诊断）。
- **过滤**：`user_id`、`before` / `after` 在结果整形时过滤；内核分页继续按需拉取，指定会话时
  不会因为第一页被过滤空而误报没有。全库模式下每个会话先取一页，极旧且被时间条件排除的
  命中可能需要缩小 `channel_id` 或用 `next` 继续。
- 多个空格分隔的词作为多个关键词交给内核；单个中文短语不切字。
- `internal/search_probe` 是只读诊断口，原样返回内核摘要或消息条目（`chats:true` 看会话级、
  `search_id` 看下一页），QQ 升级适配时用。

### 范围截图（离屏渲染）

`POST /v1/internal/chat_screenshot`（或登录域 `_api/chat_screenshot`），JSON 例如 `{"channel_id":"123456","start_message_id":"QQ消息ID","end_message_id":"QQ消息ID"}`。首尾必须是**同一频道**可从 QQ 本地历史查到的 NT 消息 ID，按 `message_seq` 正序，最多 40 条且含两端。返回 `file`（`internal:red/{selfId}/_tmp/{id}`）、`mime=image/png`、`count`。

由 QQ 内核历史读记录，经 Android `Canvas` 在 QQ 进程内渲染文字气泡。图片、语音、视频、文件只画类型占位，没有 QQ 客户端聊天页的皮肤、头像、媒体像素或跨屏截取，也不调用 MediaProjection 与截屏权限。内核历史漏掉起止消息、游标不前进、超过数量或画布超过 8192px 时失败，不返回截断图。图片在 QQ 的本地临时缓存中，资源 URL 仅本机监听且不带鉴权，任何能访问本机端口并拿到不透明 ID 的程序可读取。不要把 URL 公开转发，这些临时文件由模块每小时自动清理一小时前的那些（0.55.1 起），`clean_cache` 仍可手动收一次。

### 扩展动作注册表

上表是逐条手写文档的核心动作。`ExtraSvc` 另有一份代码里登记的注册表，`capabilities` 的目录、参数说明、读写分类都从它生成。这里只按域列出方法名，完整参数以 `capabilities` / `help` 的返回为准：

| 域 | 方法（部分带别名，见 `capabilities`） |
| --- | --- |
| 消息 | `typing`、`mark_read`、`mark_read_seq`、`mark_all_read`、`message_abstract`、`click_inline_keyboard`、`reedit_recall`、`image_ocr`、`ocr_data`、`ocr_by_aio` |
| 群管理 | `group_detail`、`group_settings`、`group_kick`、`group_mute`、`group_transfer`、`group_destroy`、`group_msg_mask`、`group_shut_up_list`、`group_join_link`、`group_essence_list`、`group_essence_latest`、`group_essence_cached`、`group_remark`、`group_quit`、`group_join`、`group_join_info`、`group_join_noverify`、`group_bulletin_publish`、`group_bulletin_delete`、`group_bulletin_get`、`group_ext_list`、`group_member_level`、`group_identity_list`、`group_member_card`、`group_profile_card` |
| 群文件 | `group_file_count`、`group_file_list`、`group_file_get`、`group_file_search`、`group_file_folder_create`、`group_file_folder_delete`、`group_file_folder_rename`、`group_file_delete`、`group_file_rename`、`group_file_move`、`group_file_trans`、`group_file_download`、`group_file_upload` |
| 头衔 / 身份原语 | `identity_title_info`、`identity_level_info`：`setIdentityTitleInfo` / `setGroupIdentityLevelInfo` 的单次调用，不做读回校验；日常切换显示开关用上表的 `title_display`，它在这两条之外还加了本地 DB 补写与读回确认 |
| 资料与好友 | `user_detail`、`user_detail_by_uin`、`user_simple_info`、`long_nick`（别名 `signature`）、`nick`（QQ 昵称）、`avatar`（QQ 头像）、`pskey`、`feed_publish`（QQ 空间说说）、`group_bulletin_get`（读群公告）、`group_essence_list`（读群精华）、`friend_remark_get`、`friend_remark_set`、`friend_category_add`、`friend_category_delete`、`friend_category_rename`、`friend_category_set`、`friend_category_set_batch`、`friend_add`、`friend_block`、`session_top`、`profile_set`、`online_status`、`user_info`、`like` |
| 群荣誉与名片 | `group_honor`（别名 `group_honors`）、`contact_card`（别名 `share_contact`）、`fav_emoji_list`（别名 `custom_face_list`） |
| 其它 | `online_file_list`、`online_file_refuse`、`temp_chat_info` |

**群公告**（0.37.0 起）：`POST /v1/internal/group_bulletin_publish`，参数 `guild_id, text, pinned?, image?`。`image` 接受本地路径、`file:`、`data:`、`http(s):` 与 `internal:`，先经 `uploadGroupBulletinPic` 换成配图信息再发布。p_skey 由本端自取：先读票据管理器缓存，再走 `IPskeyManager.getPskey`。9.3.85 删掉了 `IKernelLoginService.getLoginService`，访客票 `guestA2ToPskey` 那条退路已移除。调用方不必（也不该）再传；`text` 由本端做 `encodeURI` 之后交给内核。账号须是群主或管理员。`group_bulletin_delete` 同样自取 p_skey。

**账号级动作**（0.40.0 起）：`nick`（QQ 昵称，内核 `setNickName`）、`avatar`（QQ 头像，内核 `setHeader`，入参同群公告 `image`）、`long_nick`（个性签名，别名 `signature`）都只写不回读。`feed_publish` 发 QQ 空间说说：凭据走空间域 `p_skey`（本端自取）与 `g_tk`，请求是空间 H5 的 `emotion_cgi_publish_v6`，只支持文本（`text`），可选 `auto_sig` / `to_sign` / `qzonetoken`；失败时回包带空间 CGI 的原始 `raw`。

**群管理补齐**（0.53.0 起，内核签名按 9.3.95 安装包核对）：

- `group_detail`：`guild_id, refresh?, raw?`。回固定字段 `{guild_id, name, remark, owner_id, created_at, member_count, max_member_count, admin_max, active_member_count, intro, memo, class, grade, frozen, mute_all_until, self:{role, joined_at, muted_until, msg_mask, pinned}, settings:{join, question, answer, searchable_by_name, searchable_by_code, msg_limit, allow_recall}}`，时间都是毫秒，`mute_all_until` / `muted_until` 为 0 表示没在禁言。先读内核缓存（`batchQueryCachedGroupDetailInfo`），没有或带 `refresh` 时 `getGroupDetailInfo` 拉一次再读；`raw:true` 附内核原样。
- `group_settings`（群主或管理员）：`join`（`any` 允许任何人 / `verify` 需要验证 / `deny` 不允许 / `question_review` 回答问题并由管理员审核 / `question_answer` 正确回答问题，或直接写 1–5）、`question` / `answer`（成对写）、`allow_invite`、`searchable`（或分开的 `search_by_name` / `search_by_code`）、`msg_limit`（发言频率）、`intro`（群介绍）。走 `modifyGroupDetailInfoV2`，只把带了的字段写进 filter，其余不动；回执带 `changed`。什么都不带时读当前值（同 `group_detail.settings`）。`join` 的名字与数字的对应按 QQ 设置页口径，拿不准时先用 `group_detail` 读当前值对照。
- `group_kick`：`guild_id, user_ids[]（≤50）, permanent?, reason?`，一次踢多人；`group_mute`：`guild_id, user_ids[], duration`（毫秒，0 解除，上限 30 天），一次禁言多人。单人仍可用标准的 `guild.member.kick` / `guild.member.mute`。
- `group_transfer`：`guild_id, user_id`（新群主），只有群主能做，回执带服务端的 `result` / `error` / `prompt`。`group_destroy`：`guild_id, confirm`（再写一遍群号，不等就拒绝）、`delete_local_msg?`，不可撤销。
- `group_msg_mask`：本号对这个群的接收方式，`mode` 取 `notify` 接收并提醒 / `receive` 接收不提醒 / `assistant` 收进群助手 / `shield` 屏蔽。
- `session_top`：`channel_id|guild_id|user_id, top?`，置顶或取消置顶会话。`friend_block`：`user_id, block?`，拉黑或解除。
- 分类：`group_kick`、`group_mute`、`group_transfer`、`group_destroy`、`group_settings` 在能力目录里是 `manage`。

**账号资料补齐**（0.53.0 起）：

- `profile_set`：`nick?, long_nick?, gender?（male/female）, birthday?（YYYY-MM-DD）`，一次改几项，回执 `results` 逐项给出 `{ok, code, msg}`。单改昵称、签名、头像仍可用 `nick` / `long_nick` / `avatar`。
- `online_status`：`status` 取 `online` 10 / `away` 30 / `invisible` 40 / `busy` 50 / `qme` 60 / `dnd` 70（或数字），可选 `ext_status`，走 `IKernelMsgService.setStatus`。
- `user_info`：`user_id`，回 `{user_id, uid, nick, remark, long_nick, gender, age, birthday, qid, country, province, city, hometown, college, registered_at, vip, svip, vip_level, level, status, ext_status, blocked, avatar}`，来自 `getUserDetailInfoByUin`。`user_detail_by_uin` 仍回内核原样。
- `like`：`user_id, times?`（1–20，每天上限由 QQ 决定）。手机 QQ 的资料卡点赞是老式 WUP `VisitorSvc.ReqFavorite`（桌面端的 `0x7E5_104` 在手机 appid 上一律回 `oidb=319`）；0.23 以前借 QQ 自己的发送通道、要 Java 钩子收回包，0.53.0 起由本端编码 JCE、经裸 SSO 通道收发。成功判据是回包 `RespHead.iReplyCode == 0`，失败时 `msg` 是服务端原文，常见 `10003`（对方设置不允许点赞）、`54`（不能赞自己）。

**群公告 / 群精华的读**（0.41.0 起，0.51.0 重做凭据与接口）：内核的 `getGroupBulletinList` 与 `fetchGroupEssenceList` 在 9.3.75/9.3.80 上调用即段错误，因此两条读都走客户端 H5 页自己的数据接口——`web.qun.qq.com/cgi-bin/announce/get_t_list`（带 `qid`）与 `qun.qq.com/cgi-bin/group_digest/digest_list`。凭据是 qun.qq.com 的 p_skey（依次取票据管理器缓存与 `IPskeyManager.getPskey`；访客票 `guestA2ToPskey` 的静态入口在 9.3.85 被删，且只给访客模式发票，已移除）加上能拿到的 skey，bkn 先按 skey 算、被拒再按 p_skey 算。回包规整成固定字段：公告 `{id, sender_id, published_at, title, text, pinned, read_count, images}`（正文已解开 HTML 转义），精华按页翻（`page` 从 0 起、`page_limit` ≤ 50），每条 `{message_seq, message_random, sender_id, sender_name, sent_at, operator_id, operator_name, added_at, text, images}`。失败时带 `error` 与原回包 `raw`。

**群荣誉榜**（0.52.0 起）：`group_honor` 参数 `guild_id`、`kind?`（`talkative` 龙王 / `performer` 群聊之火 / `legend` 群聊炽焰 / `newbie` 冒尖小春笋 / `emotion` 快乐源泉 / `all`，默认 `all`）、`limit?`（每类 ≤50，默认 10）。数据来自客户端「群荣誉」页背后的 `qun.qq.com/cgi-bin/qunapp/honor_*`（页面已改成前端渲染，旧的 `interactive/honorlist` 里不再内嵌数据）。回 `{ok, group, honors: {类别: {title, current?, list[{user_id, name, avatar, days, total_days?, longest_days?}]}}}`，`current` 是当前龙王；拿不到的类别带 `error`。这批网页接口的 bkn 按 p_skey 的前 10 个字符算（网页自己的写法），整串算出来的回 `csrf error`；群精华、群公告也照这个顺序试。

**名片卡**（0.52.0 起）：`contact_card` 参数 `type`（`group` / `user`）与 `id`，回 `{type, id, ark}`，`ark` 是 QQ「推荐给好友」那张卡的载荷。发送时更省事的写法是元素 `<satori-qq:contact type="group" id="群号"/>`（或 `type="user"`），本端取卡后按 ark 发出。

**收藏表情**（0.52.0 起）：`fav_emoji_list` 参数 `count?`（默认 48，≤200）、`refresh?`，回内核 `FavEmotionRspData` 原样（`emojiInfoList` 里有 url 与本地路径），拿到的图片用 `<img sub-type="1">` 发就还是表情。

**群文件读写**（0.40.0 起）：`group_file_list` 按 `folder_id`（根目录 `/`）翻页列出，只走内核 `getGroupFileList`（回包从 `IKernelMsgListener.onGroupFileInfoUpdate` 按请求号取回；0.50 以前按条目的群号分发、又漏填 `sortType`，列表恒为空）。0.51–0.56 先发 raw OIDB 的退路已经删掉：QQ 用的是旧式 `OidbSvc.0x6d8_1` + `oidb_0x6d8.ReqBody`，`OidbSvcTrpcTcp.0x6D8_1` 一直只回空 body，每条列表都白等一次。条目统一成内核 `GroupFileInfo` / `GroupFolderInfo` 的字段名外加 `type`（`file` / `folder`）；0.52.0 起去掉按 UTF-8 硬解出来的二进制 `md5` / `sha`（不可逆，留着只是乱码），上传时间从内核误放的 `uploadedSize` 归位到 `uploadTime`，`limit` 按条数截断（`next_index` 接着翻）。回执的 `source` 恒为 `kernel`。

`group_file_search` 走 `searchGroupFile(keywords, SearchGroupFileParams, IOperateCallback)`：它返回 reqId，结果从 `onSearchGroupFileInfoUpdate` 回来（`ISearchGroupFileCallback` 只回 ack）。`SearchGroupFileParams` 的 `groupIds` 与 `groupNames` 必须一一对应，缺名字时内核直接返回 0（原生日志 `group id does not match group name`），所以本端会把群名一起填上。空词直接 400，不再让内核回调缺席拖 15 秒；`data.item` 只保留真正命中关键词的条目（内核的 `matchWords` / `fileNameHits`，或文件名包含关键词），另外带 `isEnd`、`totalMatchCount`、`ownerMatchCount`、`syncCookie`、`scanned`、`word`。`isEnd=false` 时本端会用 `searchMoreGroupFile` 翻下一批，直到够 `count` 或没有新条目。`searchGroupFile` 不可用时退回 `searchGroupFileByWord`（带 `source:by_word`），两条路都不再等 15 秒。`group_file_get` 先查群根目录列表（9.5.0 上字段与 `getGroupFileInfo` 一致，毫秒级返回），列表里没有才问内核 `getGroupFileInfo`。`group_file_download` 走 9.5.0 的三参数 `onlyDownloadFile(Contact, fileId, ArrayList<DownloadGroupFileParams>)`（完成通知按 `file_id`/文件名/路径尾段对上），等不到或落盘路径无效时退 `transGroupFile`，再按文件名在 `QQfile_recv` 里找最新落盘文件；成功回执带 `path` 与 `url`（`internal:` 资源，字节经 `GET /v1/proxy/internal:…` 或 `GET /v1/internal/red/{selfId}/_tmp/{id}` 取走）。`group_file_upload` 把可读的本地文件（或 `upload.create` 得到的 `internal:` 资源、`http(s)`、`data:`）经 `MsgService.sendMsg` 的 `FileElement`（`fileBizId=102`）上传并提交进群根目录：9.5.0 的 `onlyUploadFile` 不会把文件写入群目录；发送前文件会暂存到 QQ 的 `QQfile_recv` 并用纯 Java 计算 MD5，再用群文件列表按名字核实（列表暂无条目时标 `assumed`）。

`group_shut_up_list`、`group_member_level`、`group_ext_list` 的内容走 `IKernelGroupListener` 的 `onShutUpMemberListChanged` / `onGroupMemberLevelInfoChange` / `onGroupExtListUpdate`，不再等那三个只回 ack 的 `IOperateCallback`（过去每次都 15 秒超时）。`group_shut_up_list` 在群里没人被禁言时 9.3.95 既不回 ack 也不推空列表，本端约 2 秒后回 `{data:[], empty:true, assumed:true}`；真的有人被禁言时事件会到，`assumed` 不出现。`group_essence_latest` 走精华页的数据接口（内核 `getGroupLatestEssenceList` 在 9.3.95 回 `code=2 system error!`）。

`group_remark`、`group_shut_up_list`、`user_detail`、`mark_read` 走反射内核服务这一条 JNI 通道，不发新的原始封包。批量查询与管理类的参数结构体字段名随 QQ 版本变化的风险比核心动作更高，调用前先用 `capabilities` 核对。

完整参数用 `capabilities` 或 `help` 查询，返回里的 `params` 字段逐条列出参数。扩展动作返回的内核原始数据由反射导出，QQ 增删字段时跟着变。`reaction_summary` 通过 JNI 消息服务读取本地消息快照，不批量查询用户，返回的计数可能晚于刚完成的动作。

### 群身份头衔

QQ 里「头衔」有三层，能做什么由账号在本群的角色决定：

- **身份头衔**：内核用 `getIdentityList` 读、`setIdentityTitleInfo` 写。群主 `300`、管理员 `301` 只有真的拥有对应角色才会出现在目录里；群等级是 `315`（同一个 id 在不同群显示不同名字，如青铜、彗星）；群主授予的专属头衔是 `302`，名字就是那段自定义文字。
- **专属头衔**：群主给成员写的自定义文字（最多六字），走 `0x8FC_2`。写成功后身份目录里会多出一枚 `302`，任何成员都能用 `title_wear` 戴上它。普通成员自己写会回 `oidb=1013`，管理员也写不了——这是 QQ 的权限，不是接口缺失。
- **群等级头衔**：群主 / 管理员配置的等级名；普通成员只能戴自己已经获得的那一枚。

所以「普通成员把 300 / 301 直接报上去」在 9.3.80 上并不可行：服务器回 `20000 medal not available`。`title_wear` 会先读目录，只在 300/301 真的存在时才走身份通道；想要「群主 / 管理员」这几个字，只有账号真的是群主、由群主写专属头衔这一条路。`role=off` 会清掉 302 并回到本角色的默认身份头衔（群主 300 / 管理员 301 / 等级 315）。

`identity_manage` 只读当前群的完整身份管理设置（等级名、展示开关、可佩戴标识）；`identity_level_names` 让群主批量改六级等级名，请求体是 `level_names: [{level, name}, …]`，普通成员调用会回 `code=11 no permission`。这两个动作不改变头衔选择本身。

回包里 `accepted` 表示 QQ 收下了这次写入，`worn` 表示回读身份目录时确实戴着，`reason` / `hint` 说明没戴上的原因。`ok` 只表示请求被处理完（不是“已经戴上”），这样普通成员的预期拒绝不会反复触发实现端的出站熔断。

## 事件

| 事件 | 来源 |
| --- | --- |
| `message-created` / `message-deleted` | 收到、发出或撤回消息 |
| `guild-added` / `guild-updated` / `guild-removed` | 加群、群资料变化或退群 |
| `channel-added` / `channel-updated` / `channel-removed` | 对应群的单频道变化 |
| `guild-member-added` / `guild-member-updated` / `guild-member-removed` | 成员加入、禁言或离开。禁言走 `guild-member-updated` + `_type=satori-qq/mute`，`_data.duration` 为毫秒、`0` 是解除；灰条里读不出时长时不带 `duration`，改带 `_data.duration_unknown=true`。`user` 是被禁言的成员，`operator` 是动手的管理员（灰条里只有一个人时没有 `operator`）。这三类事件还带着群名（`guild.name`、`channel.name`）与当事人的名字（`user.nick`、`member.nick`，从本地成员表或资料服务里读，读不到就不带）——客户端渲染「谁进了哪个群」不必再各问一次 `guild.get` / `guild.member.get`。身份变动（设为 / 取消管理员、转让群主）也走 `guild-member-updated`，带 `_type=satori-qq/role`、`_data.role`，`member.roles` 是新身份。同一次进群只投递一次：入群灰条与成员列表回调按进群时刻去重（灰条取消息时间，回调取成员的进群时间，相差一分钟以内算同一次），不依赖中间收到过离开事件；被移出后再进群会再发一条 `guild-member-added` |
| `reaction-added` / `reaction-removed` | 消息表态计数变化；QQ 回调不提供操作者 |
| `friend-request` / `guild-member-request` / `guild-request` | 好友申请、加群申请或群邀请 |
| `internal`，`_type=satori-qq/poke` | 戳一戳 |
| `login-updated` | QQ 内核上线或离线 |

QQ 客户端手动发出的消息以 `qq-client:{selfUin}` 作为虚拟作者，并在 `satori_qq.manual_self` 中携带实际身份。机器人 API 的发送回声会去重。登录期间的群列表同步不生成群变更事件。

推送的事件遵守协议的资源提升：`channel`、`guild`、`user`、`member` 只在事件顶层，`message` 里不再重复，`member` 里也没有 `user`。`message.get` / `message.list` 返回的 `Message` 才是嵌套形态，必需资源在它里面。

`user` 是这个人本身，`name` 与 `nick` 都是 QQ 昵称，在每个群里一样；群名片归成员，在 `member.nick`。

每个事件的顶层都带 `sn`、`type`、`timestamp`、`login`，以及 `self_id` 与 `platform`（Event 类型里与 `login` 并列的扁平字段。只有 `login` 时客户端也能工作，但按协议类型实现的一方读的是扁平字段）。`login.get` 与 `READY` 里的 login 带 `sn`、`adapter`、`platform`、`self_id`、`hidden`、`status`、`user` 与 `features`。

## 消息元素与媒体

| 方向 | 元素 |
| --- | --- |
| 发送 | `text` `at` `sharp` `quote` `emoji` `a` `br` `p` `img` `audio` `video` `file`、修饰元素与 `<message>`；另接受 `face` `json` `mface` `poke` |
| 接收 | `text` `at` `quote` `emoji` `face` `img` `audio` `video` `file` `json` `mface`；合并转发为 `<message forward id="resid"/>` |

### @ 某人

`<at id="123456"/>` 编成 QQ 的 `TextElement`：`atType=2`、`atUid` 填号码，`atNtUid` 填 uid。QQ 服务端按 `atNtUid` 判定这是不是真 @；缺了 uid 的 @ 会退化成普通文字，不发提醒、也点不开。实现端在缺 uid 时按「成员表缓存 → 资料服务」补齐再发，两步都是本地调用；元素里的 `name` 优先作为 @ 后面的文字，其次群名片、昵称，最后退回号码。

### @全体成员

收发都用标准写法 `<at type="all"/>`：发送时 `type="all"`（以及 `id="all"`、只有 `role="all"`）都编成 QQ 的 `atType=1`；收到的 @全体成员 一律给出 `<at type="all"/>`。`type="here"`（在线成员）QQ 没有对应物，按文字「@在线成员」发出。

QQ 只让群主、管理员 @全体成员，并按天限次。发之前可以先问 `POST /v1/internal/at_all_quota`（参数 `channel_id` 或 `guild_id`），返回

```json
{"allowed": true, "remaining": 9, "group_remaining": 19, "reason": ""}
```

`remaining` 是本号今天还剩的次数，`group_remaining` 是全群的，`reason` 是不能发时 QQ 给的说法。数据来自内核 `getGroupRemainAtTimes`，也就是 QQ 自己在输入框打出 @ 时去问的那一条；只在真要发之前问，别轮询。satori-wx 有同名同形的方法，微信不限次，两个次数写 `null`。

### 入站元素类型

QQ 内核的 `elementType` 与本端收到的元素一一对应：

| elementType | 内核元素 | 本端 |
| --- | --- | --- |
| 1 | `TextElement`（含 @） | `text` / `at` |
| 2 / 3 / 4 / 5 | 图片 / 文件 / 语音 / 视频 | `img` / `file` / `audio` / `video` |
| 6 / 11 | 表情 / 商城表情 | `emoji` / `mface` |
| 7 | 引用 | `quote` |
| 8 | 灰条（撤回、打卡、成员变动、戳一戳…） | 通知事件 |
| 10 | `ArkElement`（小程序卡、分享卡、音乐卡，合并转发的原生卡也在这一类） | `json`；`com.tencent.multimsg` 转 `<message forward>` |
| 13 / 16 | 长消息 / 合并转发 | `<message forward>` |
| 14 | `MarkdownElement` | 正文以文本投递，保留 Markdown 标记 |
| 17 | `InlineKeyboardElement` | 按钮标签以只读文本投递，不暴露回调数据 |

图片的 `picSubType` 带在 `img` 的 `sub-type` 上：1 是收藏 / 自定义表情，群里斗图多半是这种，普通图片不带这个属性。`summary`（QQ 给的「[动画表情]」这类会话列表摘要）同理。发送时 `<img sub-type="1">` 会按表情的样子发出（小图、无相框，会话列表显示「[动画表情]」），客户端把收到的表情再发一遍就还是表情，而不是一张大图。

14 与 17 是 QQ 官方机器人与 AI 助手发的「Markdown 卡片 + 按钮」。正文及按钮标签作为 `text` 元素进入事件流。按钮只供阅读，本端没有点击 QQ 官方机器人的回调能力。字段结构依据 QQ NT `MsgElement` 类型。

### 卡片载荷

ark 卡整段载荷原样放在 `json` 元素的 `data` 属性里，`raw_message` 里则是 `[CQ:json,data=…]`。客户端读它要注意两点：

- 载荷里的斜杠是转义的（`"qqdocurl":"https:\/\/b23.tv\/xxx"`），在字符串上找不到 `https://`，要按 JSON 解析。
- 「点开这张卡会去哪」写在固定字段里，按可信度取：`meta.detail_1.qqdocurl`（小程序真正打开的那个页面）→ `meta.*.jumpUrl`（分享卡的落地地址）→ `meta.*.url`（多是小程序自己的路由 `m.q.qq.com/a/s/<hash>`）。`icon` / `preview` / `tagIcon` 是图，不是落地地址。

本端不改写载荷，也不替客户端挑地址。Satori 没有卡片元素，裁剪一次就回不去，字段优先级由客户端按用途定（同机的 acumen 在 `command::card_target_url` 里按此序取）。

媒体 `src` 接受 `http(s):`、`data:`、`file:`、本地路径与 `internal:`。收到的图片、语音、视频、文件在事件里是 `internal:red/{selfId}/_tmp/{id}`（与 `upload.create` 同一份存储），不带本机地址：换主机或端口不会让旧链接失效，调用方经 `/v1/proxy/{url}` 读取，原样放进回复里时本端直接从磁盘解析，不请求自己。头像使用 QQ 头像 CDN。

`<audio src>` 先转成 QQ 的 SILK（mp3、wav、amr 都走这条路），整条带重试、最多三次：`MediaCodec` 的解码器在 QQ 进程里会被系统回收，`queueInputBuffer` 抛一个空消息的 `CodecException`，换个解码器重来。重试按时间收口：上次耗时乘二超过 20 秒就不试。`node tests/media-live-probe.js voicerepeat` 能量这件事。`<video>` 需本地取到视频帧做缩略图。`<file>` 既发聊天气泡，也进群文件列表。

### 顺媒体必须单独成条

`audio` / `video` / `file` 在 QQ 里是「顺媒体」：一条消息带了其中一种，就只能有它自己，再挂 `quote`、`at`、`text`、`img`，客户端渲染不出同条内容（顺媒体显示成空，引用与文字一起乱）。实测的现场是「引用 + 视频」在群里只剩一个空气泡。

本端把这种拼法拆成几条发出去（`Batching.splitChunkMedia`，对所有批次生效）：按原顺序拆开，其余段落合成一条先发，每个顺媒体各成一条，只剩 `quote` 的空壳丢掉。顺序与内容不丢，客户端照常写它想写的那条消息即可。拆开后一次 `message.create` 会真的发出多条，回执数组里就有多个消息 ID。

图片不在其列：`img` 可与引用、文字同条（`<quote/><img/>` 是常见形状）。

`message.create` 同步等 QQ 内核回调：语音约 1 秒，文件要等上传，慢时会占满 20 秒的等待窗口（超时后按「无回调」放行，消息通常已经发出）。客户端超时不要低于 30 秒。

## QQ 升级后怎么核对

模块靠反射调用 QQ 的内核接口，QQ 升级时最先坏的是这一层：类改名、方法换参数、结构体删字段，这些都不报错，只会让某个动作静默超时。三道防线：

- **自动察觉**：模块记住上次运行的 QQ 版本与构建号（数据目录的 `qq-version.json`），版本名或 `versionCode` 一变，第一次自检就把「从哪版哪构建升到哪版哪构建、内核接口面过了多少、缺了什么」写进日志，`/healthz` 在升级后 7 天内带 `qq_upgrade: {from, from_code, to, to_code, at, compat_ok, missing}`。旧记录没有构建号时会在首次自检静默补全，不虚报升级。
- **签名错位带出新签名**：反射找不到方法时，错误信息里直接写着新版同名方法的真实签名（`… — have forwardMsg(ArrayList,Contact,ArrayList,HashMap,IForwardOperateCallback)`），也记进 `internal/compat` 的 `observed.signature_mismatches`。照着改参数即可，不必先开反编译器。
- **一条命令核对**：`scripts/qq-upgrade.sh` 把手机上的新安装包存进 `~/archive/qq-apk/qq-<版本>+<构建号>.apk`（没有这个目录时用 `~/dev/legacy/archive/qq-apk/`），与上一版做 `dex-diff`（模块点名的类、内核包增删、成员签名变化，报告存成 `diff-<旧>-<新>.txt`），再让模块强制重算自检，最后只留最新两版安装包。要查某个类或方法在新版里长什么样：`scripts/dex-sig.py <类名正则>`，或 `-m <方法名正则>` 在内核包里按方法名找（内核包解析一次后缓存，第二次查不到一秒）。

`internal/compat` 的 `methods` 还按「接口 + 方法名 + 参数个数」核对关键内核服务入口（9.5.0 起包含 `onlyDownloadFile` 的 3 参数形状、`sendMsg`、`getAllMemberList`、群文件与检索等），`qq_side` 把按字面量反射的 QQ 侧与静态入口列进表：`QRoute.api`、`AppRuntime.getRuntimeService` / `getManager`、`SilkCodecWrapper` 的 `init` / `encode` / `deleteCodec`（旧版 `b` / `d` 作为等价名一起认）、`QQNTWrapperUtil$CppProxy` 的四个文件助手，以及 `IPskeyManager.getPskey` 的回调形状。9.3.85 删掉 `IKernelLoginService.getLoginService`、9.3.90 重排 `IPskeyManager` 回调（`rh2.a` → `ei2.a`）、9.3.95 把 `SilkCodecWrapper` 的混淆名改成可读名（`b` → `init`、`d` → `deleteCodec`、句柄字段 `r` → `e`）这类不在内核 nativeinterface 里的改动，以及 9.5.0 的 `IPskeyManager` 回调类型重排（动态代理按形状适配）、`FileElement` 构造参数新增字段（模块走无参构造与字段写入，不受影响），自检都会报出来。

## 客户端注意事项

- Koishi 的 `server.selfUrl` 须与 `server.port` 一致，QQ 进程才读得到资源地址。
- `manual_self_messages=true` 时投递 QQ 客户端手动发送的消息，`manual_self_user_id` 可覆盖其虚拟作者 ID。
- 私聊自己产生的消息不投递。

## 与官方协议的对照

对照物：`@satorijs/protocol@1.7.0`、`@satorijs/core@4.6.0`、`@satorijs/adapter-satori@1.5.1` 与 `@satorijs/server` 的 satori 服务端实现。

| 面 | 结论 |
| --- | --- |
| 传输 | `GET /v1/events` 升级 WebSocket；动作 `POST /v1/<method>`；扩展 `POST /v1/internal/<name>`。`GET` 打到动作上回 405 |
| 网关 | `IDENTIFY{token,sn}` / `READY{logins,proxy_urls}` / `PING`→`PONG` / `EVENT`，opcode 与协议一致。`sn` 递增，重连时带 `sn` 会补发错过的动作回执 |
| 认证 | HTTP 用 `Authorization: Bearer`，WS 用 IDENTIFY 里的 `token`。`Satori-User-ID` / `Satori-Platform` 必须指向本实现端的登录 |
| 对象 | `Login{sn,adapter,platform,status,features,user}`、`Guild`、`Channel`、`GuildMember`、`Message`、`List{data,next?}`、`Meta{logins,proxy_urls}` |
| 方法 | 官方 37 个里实现 31 个，`features` 只列实现得了的 |
| 上传 | `upload.create` 是 multipart，回 `{<字段名>: <引用>}`，引用形如 `internal:<platform>/<selfId>/_tmp/<id>` |
| 事件名 | `message-created`、`guild-member-added/updated/removed`、`guild-request`、`guild-member-request`、`friend-request` |
| 非标准事件 | 纯自定义走 `type=internal` + `_type` / `_data`。标准事件加细节走 `type=guild-member-updated` + `_type=satori-qq/mute` |

刻意不同的：

- **缺 6 个方法**：`channel.create`、`channel.delete`、`guild.role.create|update|delete`、`message.update`。QQ 的群就是频道、没有自定义角色、也不支持改消息，回 404，能力表里也不列。
- **`channel.update` 的改名只有一条写入路径**：只调内核的 `modifyGroupName`，不做二次写入，也不回读校验。空名字一律拒绝。
- **`reaction-removed`**：事件名是 `reaction-removed`。严格照协议包的客户端要兼容 `reaction-deleted` 别名。
- **`login-updated`**：不在协议包的 `EventName` 里，官方客户端的 WS 分支显式处理它，换号时靠它通知客户端重连。
- **列表分页**：不带 `next` / `limit` 一次给完，指定分页后按 `next` 继续读取。
- **`channel.get` 多回一个 `avatar`**：协议里 `Channel` 没有这个字段，客户端会原样忽略。

对照可以直接跑：`python3 tests/conformance.py --base http://127.0.0.1:3001`，只读黑盒探针，不发聊天消息。`--listen 60` 再核对实时事件的形状。

## 客户端约定

以 [Satori 事件规范](https://satori.chat/zh-CN/protocol/events.html)、[表态规范](https://satori.chat/zh-CN/resources/reaction.html) 和 [扩展规范](https://satori.chat/zh-CN/advanced/internal.html) 为准。

- 恢复连接不重复投递待审批申请。登录事件不进历史回放。
- `READY` 附加 `satori_qq.session_id` 与 `satori_qq.sn`。两者变化说明模块进程重启过。带旧 `sn` 的 `IDENTIFY` 照样回 `READY`。
- `reaction.clear` 从 features 移除并返回 404。只清自己的非标准行为在 `POST /v1/internal/reaction_clear`，参数 `channel_id, message_id, emoji_id?`，返回 `{cleared, scope:"self"}`。无自己表态时返回 0，部分失败明确报错。
- `POST /v1/internal/reaction_summary` 参数 `channel_id, message_id`，返回 `{message_id, data:[{emoji_id,count,self}], source:"kernel_cache", observed_at}`。count 来自 QQ 本地缓存，self 优先使用本模块已确认的动作，两者更新时间可能不同。
- 表态事件的 `_type=satori-qq/reaction`、`_data={before,count,delta}` 解释数量变化。没有可靠操作者时不填写 user。
- QQ 专有元素输出 `satori-qq:json`、`satori-qq:mface`、`satori-qq:poke`，输入也接受裸名称。骰子、猜拳使用标准 `<emoji>`。HTTP poke 是头像戳一戳，消息里的 poke 是表情元素。
- 排队中的写入及媒体转换后的发送会复核登录账号，旧账号请求不会自动改为新账号执行。

真实 QQ 权限、回应缓存时延与服务端频率限制以回执为准。超时是结果未知，客户端不能盲目重发动作。

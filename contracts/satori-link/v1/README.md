# Satori 联动契约 v1（统一适配器模型）

这是 Acumen、satori-wx、satori-qq 和 mock-satori 共用的机器契约。它定义宿主与适配器之间唯一的稳定边界：**Acumen 负责宿主、插件生命周期、权限、调度、存储、统一协议编排和控制台；适配器只负责平台内核、账号、事件、媒体和发送实现。** 平台内核细节只能出现在适配器内部或 `layer: "platform"` / `platform_extension` 中，插件层只读取宿主归一后的标准能力与字段。

## 版本和分层

- `contract` 固定为 `satori-link/v1`。新增可选字段不改变 v1；语义变更以本文档和 schema 同步更新。
- `layer` 分为 `standard`、`internal`、`platform`。标准 API 与标准事件只能读取 `standard` 数据；宿主控制面使用 `internal`；平台私有数据只存在于适配器的 `platform_extension` 或各自专属接口中。
- `platform`/`adapter` 只描述登录身份；调用方**不能**据此猜能力。所有能力判断读取 `capabilities` 快照与 `limits`。

## 统一身份、会话、事件与心跳

- `login_id = "{platform}:{self_id}"`；`platform_profile` 由适配器 READY 声明（别名、私聊/群前缀、头像模板、自聊落点、拒绝形态）。宿主持久化该资料，插件不内置任何平台形状规则。
- `session.id` 为不可预测的会话标识；`session.epoch` 在适配器进程或账号会话重建时**持久化单调递增**（不是随机秒级时间）。旧 epoch 的序号不得跨会话使用。
- 事件 `sequence` 在会话内严格递增，从 1 开始；`resume_after`（兼容 `sn`/`after_sequence`）请求回放只补发 `sequence > cursor` 的事件。只有 `session.id` 相同且 cursor 仍在回放窗口内时 `resume.accepted=true`；否则 READY 明确 `resume={accepted:false, reason}`，客户端从新会话继续，绝不静默复用旧序号。
- 服务端每 `heartbeat_ms` 发送 Satori `op=1 PING`，客户端回应 `op=2 PONG`（任何入站帧也算存活）；两个周期无活动关闭并记录 reaped，WebSocket 关闭码统一：`4004` 鉴权失败、`4008` 心跳超时、`4009` 回放缺口、`1009` 帧超限。
- READY 为标准 Satori 字段与契约 envelope 的并集：顶层保留 `logins`、`proxy_urls`（Satori v1 客户端兼容）；同时包含 `contract`、`kind:"ready"`、`layer:"standard"`、`session`、`sequence`、`timestamp_ms`，`payload` 内为 `ready:true`、`logins`（含 `login_id/self_id/platform/adapter/status/session_epoch/user/platform_profile/capabilities`）、`capabilities` 快照和 `resume`。事件帧顶层保留 Satori 事件字段，同时带 `contract`、`kind:"event"`、`layer:"standard"`、`session`、`sequence`、`timestamp_ms`、`event_id`。

## 统一鉴权

- 若配置了 token，HTTP 必须带 `Authorization: Bearer <token>` 或本机 `access_token` query；缺失返回 `401 missing_token`，错误返回 `403 invalid_token`（`permission_denied/never`）。token 比较必须常量时间。
- WebSocket 建连后 10 秒内发 `op=3` IDENTIFY，`body.token` 必须匹配；缺失或错误统一以 `4004` 关闭。配置 token 为空时仅作为显式 `auth_mode:"disabled"` 的本机开发模式，并在 health/status 中标出。
- 登录选择头 `Satori-Platform` / `Satori-User-ID` 在单账号实现中可省略（使用唯一登录）；一旦提供必须与当前账号匹配，绝不能路由到别的平台/账号。

## 能力快照

`capabilities` 是完整快照而非名字猜测，包含：

- `methods`、`events`、`elements`、`actions`、`unsupported`：标准方法/事件/元素、内部动作与明确不存在的能力；
- `limits`：`upload_bytes`、`media_max_bytes`、`inline_media_bytes`、`inline_image_bytes`、`message_elements`、`messages_per_request`、`images_per_message`、`send_timeout_ms`、`media_ttl_ms`、`media_received_ttl_ms`、`media_streaming`、`media_range`、`replay_events`、`heartbeat_ms`；
- `platform_profile` 与仅宿主可读的 `platform_extension`；
- `digest` = 对去掉 `digest` 字段后的快照做键排序、无空白 UTF-8 JSON 的 SHA-256 小写十六进制；`version` 与 `updated_at_ms` 标识快照版本。

Acumen 在启动、READY、重连与能力变更时缓存并持久化快照到宿主状态目录；离线时保留最后快照并标记 stale。插件只通过宿主 SDK 查询 `capabilities`/`limits`/`can(action|method|element)`，不直连适配器、不按平台名分支。宿主在发送/上传前按能力与 limits 预检，不满足直接返回 `unsupported` / `invalid_target`。

## 统一媒体模型

所有实现端统一使用 `MediaRef`：

- `uri`（`internal:<platform>/<self_id>/...`）、`owner_login`（规范的 `platform:self_id`）、`mime`、`filename`、`size_bytes`、`sha256`、`max_bytes`、`streaming`、`range`、`ttl_ms`、`expires_at_ms`。
- `upload.create` 返回字段 URL（Satori 兼容）以及同名字段的 `<field>__media` 结构化 `MediaRef`；`POST /v1/internal/media.info {uri}` 返回同一 `MediaRef`。`GET/HEAD` 资源路由支持 `Range: bytes=...`（206/416）、`ETag`、`Accept-Ranges: bytes`、`Content-Type`、`Content-Disposition`、`X-Media-Owner`、`X-Media-Sha256`、`X-Media-Expires-At-Ms`。
- 上传/回读必须流式到文件，禁止整文件入内存、无条件 base64、重复拷贝；基础大小上限见 `limits.upload_bytes` / `limits.media_max_bytes`。内联 `data:`/`base64://` 只在调用方显式提供且不超过 `inline_image_bytes` / `inline_media_bytes` 时接受。
- 上传临时文件统一 5 分钟 TTL（`media_ttl_ms`）；收到媒体缓存 TTL 统一按适配器声明（默认 7 天）。过期/清理返回 `404 media_expired`，不存在 `404 media_not_found`，范围错误 `416 range_not_satisfiable`，超大 `413 payload_too_large`，均为 `invalid_target/never`；服务端 IO 失败为 `platform_error` 且带 `diagnostic_ref`。清理必须在 TTL 或容量超限时删除文件并从索引移除，不得误删仍被引用的活资源。

## 统一发送回执与重试

错误类别固定为 `unsupported`、`temporarily_unavailable`、`rate_limited`、`outcome_unknown`、`permission_denied`、`invalid_target`、`platform_error`。错误对象统一使用 `contract`、`category`、`code`、`message`、`retry_class`，可选 `retry_after_ms`、`platform_error`、`diagnostic_ref`；`platform_error` 必须带 `diagnostic_ref`，不把内核堆栈返回给调用方。`retry_class`：`never`、`safe`、`safe_after_delay`（必须带 `retry_after_ms`）、`unknown_outcome`。

- `unsupported`、`permission_denied`、`invalid_target` 永不自动重试；`temporarily_unavailable` 只有确认未派发才可按 `retry_after_ms` 重试；`rate_limited` 退避并复用同一幂等键；`outcome_unknown` 禁止盲目重发，宿主先用 `receipt_id`/`idempotency_key`/消息历史对账。
- `message.create` 无 `X-Satori-Contract` 头时返回 Satori `Message[]`（错误为非 2xx 契约错误体）。带 `X-Satori-Contract: 1` / `Accept: application/vnd.satori-link+json` 时返回 `kind:"response"` envelope，`payload` 为标准 `SendReceipt`：`receipt_id`、`idempotency_key`、`status`（`accepted/sent/partial/failed/unknown`）、`requested_count`、`sent_count`、`message_ids`、`retry_class`、可选 `error`/`session`/`sequence`/`diagnostic_ref`。`partial` 必带 `error` 且 `sent_count < requested_count`；`unknown` 必带 `outcome_unknown/unknown_outcome`；`sent/accepted` 必为 `never`。
- 实现映射：WX 的本地数据库轮询、发送确认窗口、文件/图片/视频/语音确认与流式上传，映射为 `sent`（确认）、`unknown`（确认窗口超时/可能已派发）、`partial`（多段部分成功）、`failed`（明确拒绝/上传失败）及对应 `RetryClass`；QQ 的内核回调、稳定期、队列、熔断、限频、富媒体上传失败与回调超时，同样映射为同一 `SendReceipt`/`RetryClass`（稳定期/队列/熔断/限频为 `safe_after_delay`，`send_unknown` 为 `unknown_outcome`，明确拒收为 `never`）。适配器对幂等键做持久化去重（至少 24h），同键重放返回同一回执，未知结果绝不重新派发。

## 统一 health / status

`GET /healthz`（无需鉴权，本机）与 `POST /v1/internal/status`（鉴权）使用同一组顶层字段：`contract`、`adapter`、`platform`、`version`、`enabled`、`ready`、`online`、`listening`、`auth_mode`、`self_id`、`uptime_ms`、`session{id,epoch,sequence}`、`capabilities{digest,version,updated_at_ms}`、`send`、`events`、`heartbeat`、`media`、`queue`、`circuit`、`platform_extension`。平台专属诊断、版本、保活与内核细节全部放进 `platform_extension`；health 为轻量摘要（`ok/ready/online/listening` + 上述核心字段），status 为完整计数。

## 适配器边界

适配器只负责平台内核、账号、事件、媒体与发送实现；业务规则、插件逻辑、跨平台目标选择、能力缓存与预检全部在 Acumen。平台特有接口（如 WX 的 `pat`/`guild.announcement`，QQ 的扩展动作）留在各自端，由宿主以通用动作目录/能力快照代理，插件不得直接读取平台扩展字段或按平台名写分支。

`fixtures/` 是跨仓库 contract smoke 的输入和期望。运行 `python3 validate.py --all-repos` 校验 schema、fixture、能力摘要、重试规则与三个仓库的契约副本哈希；`python3 smoke.py` 离线验证双适配器 READY、重连、回放、媒体、回执、鉴权、心跳与健康状态语义。

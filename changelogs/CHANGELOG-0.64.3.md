# 知弦 0.64.3 · Satori 联动契约 v1 与错误分类统一

- 新增 satori-link/v1 共享契约与 fixture 校验：仓库内置与其他实现端相同的 schema、fixture、validate/smoke 脚本与同步清单，并将校验接入 `./test.sh`。
- READY 与事件携带 `contract`、`session`（id/epoch）、`sequence`、`timestamp_ms`；事件序列号与 `sn` 对齐，时间统一为 Unix 毫秒（修复历史时间戳被重复放大的问题）；能力目录新增 `methods`/`events`/`elements` 平台中立别名与 `limits`（`inline_media_bytes`、`message_elements`、`messages_per_request`、`images_per_message`、`send_timeout_ms`）。
- 错误体统一携带 `category`/`retry_class`/`retry_after_ms`/`diagnostic_ref`：不支持的方法/动作、鉴权/登录权限、无效目标/载荷过大、内核确定性失败分别映射到 `unsupported`/`permission_denied`/`invalid_target`/`platform_error`；`session_stabilizing`、`media_transfer_failed`、`outbound_*` 与 `rate_limited` 等未派发拒绝映射为 `temporarily_unavailable`/`rate_limited` 并带安全延迟，`safe_after_delay` 必带 `retry_after_ms`；`send_unknown`/结果不明映射为 `outcome_unknown`/`unknown_outcome`，禁止盲目重发；`Retry-After` 头转换为 `retry_after_ms`。
- 补充 HttpServer、HubHttp、HubDelivery 的契约断言，覆盖 READY、能力目录、事件元数据与错误语义。
- 仍适配 QQ 9.5.5（17558）并兼容 9.5.0（17430）。安装后需重启手机，模块更新保留现有设置。

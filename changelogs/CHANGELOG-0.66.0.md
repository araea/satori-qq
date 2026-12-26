# 知弦 0.66.0 · 统一适配器协议、流式媒体与健康状态

- 与 acumen 5.0.0 共享的 `satori-link/v1` 契约升级：统一能力快照（methods/events/elements/actions/unsupported/limits/platform_profile/digest/version/updated_at_ms）、`SendReceipt`/`RetryClass`、错误 envelope、`MediaRef` 与 `HEAD /healthz`、`internal/status` 公共字段。
- READY/事件统一 envelope：携带 contract/kind/layer/session/session_epoch/sequence/event_id/timestamp_ms/payload，并保留 Satori 顶层字段；会话纪元持久化与随机 session_id，`resume` 校验同 session 与序号窗口。
- 鉴权统一为 Bearer 与 `access_token` query（常量时间比较，401/403/4004）；Satori PING/PONG 心跳、4008 超时。
- 发送路径统一 `SendReceipt`/`RetryClass`：持久化 24 小时幂等账本、分块 partial/unknown/failed 分类、队列/熔断/限频/稳定期映射；`X-Satori-Contract: 1` 返回契约响应 envelope。
- 媒体统一：上传流式 SHA-256 与 5 分钟 TTL，接收媒体 7 天 TTL、owner/mime/filename/size/sha256/range/ETag/expires 响应头、`internal/media.info`、416 JSON 错误与过期/不存在区分；清理过期文件并统计；移除无条件 base64 猜测。
- `GET/HEAD /healthz` 与公共 health/status 统计（send/events/heartbeat/media/queue/circuit/capability），平台内核细节隔离在 `platform_extension`；`docs/SATORI_SUPPORT.md` 已同步。
- 仍适配 QQ 9.5.5（17558）并兼容 9.5.0（17430）。安装后需重启手机，模块更新保留现有设置。

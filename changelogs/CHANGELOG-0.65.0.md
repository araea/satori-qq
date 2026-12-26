# 知弦 0.65.0 · 平台资料声明、会话纪元与幂等发送

- `Identity.platform_profile` 声明平台资料（aliases、私聊/群聊线网前缀、头像模板、self_chat、peer_reject_prefixes/suffixes），宿主统一目标解析与跨平台拒绝，不再猜 ID 形状。
- READY、登录对象与事件携带/保留 `session_epoch`；`Capabilities` 暴露平台资料，协议与服务端测试同步覆盖。
- `message.create` 读取 `Idempotency-Key` 并缓存首次结果，重复请求不再触发内核重复发送。
- 与 acumen 4.0.0 / satori-link/v1 共享契约同步（schema/fixtures/sync-manifest），`test.sh`（JVM + qqguard）全部通过。
- 仍适配 QQ 9.5.5（17558）并兼容 9.5.0（17430）。安装后需重启手机，模块更新保留现有设置。

# Satori 联动契约 v1

这是 Acumen、satori-wx、satori-qq 和 mock-satori 共用的机器契约。它定义了适配器和宿主之间的稳定边界，平台内核字段只能出现在 `layer: "platform"` 的扩展字段中。

## 版本和分层

- `contract` 固定为 `satori-link/v1`。兼容性按主版本处理，新增可选字段不改变 v1，改变必填字段或语义时开 v2。
- `layer` 分为 `standard`、`internal`、`platform`。标准 API 与标准事件只能读取 `standard` 数据。宿主控制面使用 `internal`。`platform` 只由适配器产生，插件不得依赖它。
- `platform` 和 `adapter` 是登录身份的描述字段，不是能力判断条件。调用方先读取 `capabilities` 和 `limits`，再决定是否发送。

## 统一单位和顺序

- 时间字段以 Unix epoch 毫秒表示，字段名以 `_ms` 结尾。`timestamp_ms`、`created_at_ms`、`expires_at_ms` 都是整数。
- 大小字段以字节表示，字段名以 `_bytes` 结尾。上传、内联媒体和元素大小都不能用 KB/MB 字符串。
- `session.epoch` 在适配器进程或账号会话重建时递增。`session.id` 是本次会话的不可预测标识。
- `sequence` 是单调递增的事件游标，重连时用 `resume_after` 请求回放。换账号或会话 epoch 变化时，旧序号不得跨 epoch 使用。
- 会产生副作用的请求必须带 `idempotency_key`。相同账号、目标、方法和 key 只能产生一个发送操作。

## 错误与重试

错误类别固定为 `unsupported`、`temporarily_unavailable`、`rate_limited`、`outcome_unknown`、`permission_denied`、`invalid_target`、`platform_error`。`platform_error` 必须带 `diagnostic_ref`，引用可检索日志，不把内核堆栈直接返回给调用方。错误对象统一使用 `category`、`code`、`message`、`retry_class`，可选带 `retry_after_ms`、`platform_error`、`diagnostic_ref` 以及 `contract: "satori-link/v1"` 标记；平台内核细节放进 `platform_error`，不混入标准错误字段。`retry_class` 取值为 `never`、`safe`、`safe_after_delay`、`unknown_outcome`；`safe_after_delay` 必须带 `retry_after_ms`，`safe` 表示适配器确认请求尚未派发。Acumen 优先读取这些机器可读字段，缺失时兼容旧 `code`/`message` 推断。

- `unsupported`、`permission_denied`、`invalid_target` 永不自动重试。
- `temporarily_unavailable` 只有在适配器确认请求尚未交给内核时才可按 `retry_after_ms` 重试。
- `rate_limited` 按 `retry_after_ms` 退避并保留同一个幂等键。
- `outcome_unknown` 禁止盲目重发。宿主先用 `receipt_id`、`idempotency_key` 或消息历史对账，仍无法确认才显示未确定。
- `platform_error` 默认不重试，除非同时声明 `retry_class: safe_after_delay` 且诊断明确说明尚未派发。

## 适配器边界

适配器负责账号/事件/媒体/发送实现，以及将内核错误映射到上述错误类别。Acumen 负责生命周期、权限、调度、存储、协议编排和控制台。插件只调用 Acumen 标准服务，不能读取平台专有字段或按 `platform` 字符串猜测能力。

`fixtures/` 是跨仓库 contract smoke 的输入和期望。运行 `python3 validate.py` 会校验 schema、fixture、场景覆盖和三个仓库的契约哈希。`python3 smoke.py` 是离线双适配器 smoke，可在没有 Android 内核时验证 READY、重连、回放、媒体发送、部分成功、慢发送控制面、超大上传、未支持方法和不确定回执语义。

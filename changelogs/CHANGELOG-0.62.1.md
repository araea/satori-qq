# 知弦 0.62.1

- **修复 0.62.0 在重启后拿不到内核会话**：QQ 的 `Application` 是 RFix 代理（`QFixApplicationImplProxy`），只委托 Context/Application 方法，没有 `MobileQQ.peekAppRuntime()` / `mAppRuntime` 这些成员。native 引导把代理直接交给 Java 后，0.62.0 的运行时与会话探测落在代理上，导致 `session-missing` 并一直显示等待登录。现在运行时、账号与会话探测优先取 `MobileQQ.getMobileQQ()` 的真身，仅在它暂时不可用时退回 native 交来的代理；通知、版本与生命周期跟踪仍可使用真实 Context。
- **在线判定与诊断保持 0.62.0 的分项现场**：`healthz.online_detail` 会准确区分 `session-missing`、`listener-missing`、`login-screen`、`runtime-logout` 等；本修复针对本轮在真机重启后复现出的 `no-runtime(QFixApplicationImplProxy)` 根因。
- **附件与发布**：同步修复后的模块包与阿里云镜像；刷入后需整机重启生效。

QQ 适配仍为 9.5.0（17430）。

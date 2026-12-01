# 0.56.0 — 适配 QQ 9.3.90

QQ 客户端 9.3.85 → 9.3.90（versionCode 17090）。内核接口面静态自检 192/192 通过，没有运行时签名错位。dex-diff 报 557 行成员变化，源码点名的类一个没少。

### 核对结果

- `IPskeyManager.getPskey` 的回调接口从 `rh2.a` 重排到 `ei2.a`。两个方法仍是 `onSuccess(Map)` 与 `onFail(String)`，动态代理按参数形状认，不用改代码；注释与文档补上这一版的名字。
- `SilkCodecWrapper` 里没被模块调用的 `f()` 改名为 `g()`；语音转码实际用的 `b` / `encode` / `d` 与字段 `r` 都没变。
- `QRoute` 字段类型、`LoginActivity` 混淆方法名、会话新增的 `getFileRelayHostService` 与群轮询 / 群黑名单入口都不在模块调用范围内。`IKernelGroupService`、`IKernelMsgService` 只增方法，没有删改模块用到的签名。
- 群公告 / 精华 / 荣誉走的网页接口仍认 9.3.90 的 UA，`QunWeb` 的 `QQ/9.3.90` 跟着客户端升上去。

### 自检补盲

- `qq_side` 增加 `SilkCodecWrapper.b/encode/d`：语音转码一直是按名字反射调用的，之前内核包那几张表盖不到它。9.3.90 只改了没被调用的 `f()`，以后若动了 `encode` 这类入口，自检会像 `IKernelLoginService` 那次一样直接报出来。
- 全量巡检里仍把 `group_honor`、`group_detail`、`session_top`、`group_msg_mask`、`voice_to_text`、`message_context`、`message_search` 当成「已收掉、必须 404」的旧预期，实际它们在 0.52.0 / 0.53.0 就回来了；名单去掉这几项，巡检不再误报。

### 真机验证

- 静态自检 192/192；全量功能巡检、写操作巡验（含改群名与还原、全员禁言、成员禁言、上/下管理）均通过。
- 戳一戳换成员后正常；群管理、网页凭据与媒体发送没有因 9.3.90 出现新的失败。

改动在 Java 层，dex 内嵌在 `libsatori.so` 里：装机后**重启手机**才生效。

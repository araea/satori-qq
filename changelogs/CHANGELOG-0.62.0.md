# 知弦 0.62.0

## 修复「服务已就绪却一直等待登录」

- **登录页判定不再扫描全部最近任务**：旧逻辑遍历 `ActivityManager.getAppTasks()`，只要任意任务栈顶是 `LoginActivity` 就判离线；QQ 留在最近任务里的历史登录任务会把状态永久钉在「等待登录」。现在只认生命周期回调里真正 resumed 的 Activity，并在回调不可用时退回 `MobileQQ.getResumeActivity()`。
- **宿主 Application 由 native 引导直接交给 Java**：不再依赖 `MobileQQ.getMobileQQ()` 反射是否成功；`appContext`、`appRuntime` 与 `currentUin` 都从同一个宿主对象出发，并兼容 `sMobileQQ`、`peekAppRuntime` / `mAppRuntime` 双候选、`getCurrentAccountUin` / `getAccount` / `getLongAccountUin` / `lUin`、内核 `currentUin` 字段及 `getLastLoginUin` 兜底。`AppRuntime.isLogin()` 判为未登录时再与 `MobileQQ.isLoginByNT()` 交叉核对。
- **内核会话与消息监听恢复多路径**：除 `getRuntimeService(IKernelService)` + `getWrapperSession()` 外，补上 `runtimeServices` 表、QRoute、无参/字段扫描（如 `wrapperSession`）与 `IKernelMsgListener` 注册方法兜底；失败现场记进 `session` 与 `online_detail.listener_error`，不再静默卡死。
- **在线状态分项现场**：`/healthz` 新增 `online_detail`（`reason`、`session`、`msg_service`、`listener`、`login_visible`、`account`、`runtime_login`、`top_activity`、`listener_error`），管理页据此区分「内核通道未就绪」「正在识别账号」「等待登录」「连接就绪」；当前 QQ 构建号与模块适配的 9.5.0（17430）不同时，桥接未就绪会直接提示可能随 QQ 更新变化。
- **常驻通知更可靠**：`getActiveNotifications()` 在部分 ROM 上不可靠时不再假装存在；QQ 回到前台后 300ms / 1s 两次补发，未知状态低频自检；QQ 通知权限被关闭或「知弦服务状态」渠道被关时，管理页显示提示卡并可直接打开 QQ 通知设置。
- **状态循环启动与异常隔离**：Monitor 不再经主线程 Handler 才启动；首拍立即刷新通知；在线探针异常不再吞掉整拍通知刷新；上下文晚到时补挂 Keepalive。

## M3E 管理页焕新

- 采用 Material 3 Expressive 令牌与更深一层的明 / 暗配色、品牌图标、磨砂顶栏与实时状态胶囊；响应式双栏布局，宽屏同时呈现连接、设置、模块、守护、更新与诊断，手机端保持单手可读的高密度单栏。
- 状态卡改为可意会的结论 + 说明 + 下一步动作，右侧集成「客户端 / 连续在线 / 监听端口 / 当前账号」四项指标；连接链路改为三段式状态条；诊断改为带语义色点的紧凑双列网格，新增「在线判定」「内核会话」。
- 连接区可一键复制 Koishi `adapter-satori` 接入配置；通知权限异常有独立提示卡；保存状态、更新卡、确认弹窗、Snackbar 均按 Expressive 形状与强调缓动重做，并补齐焦点、无障碍与减少动效适配。
- 探测轮询在服务在线时复用 `/healthz` 的 QQ 版本号，省掉每次 `dumpsys package`；`qqguard status` 跳过一次重复的 `/healthz` 探测。

## 测试

- 新增 `OnlineStateTest`，覆盖登录页类名识别与 `Presence` 诊断序列化；40 项 JVM 测试、qqguard 状态机测试与 M3E 页面预览全部通过。

QQ 适配仍为 9.5.0（17430）；刷入模块后需整机重启生效。

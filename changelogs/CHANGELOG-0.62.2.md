# 知弦 0.62.2

## 启动可靠性与「未连接」诊断

- **可选的 Activity 生命周期安装不再挡在桥接启动之前**：0.62.1 把 `installActivityState()` 放在 `SatoriHub.start()` 之前；在部分机型上早期反射/注册若变慢或阻塞，会拖住 HTTP 监听。现在先启动 hub，再把生命周期跟踪放到独立守护线程里执行，失败也不影响端口与 `qq.installHooks()`。
- **Monitor 启动与端口绑定双保险**：Monitor 的引导线程加顶层异常保护，任何上下文/通知异常都会回退到 `startServing()`；`startServing()` 自身捕获异常并复位 `serving`，不会出现「状态标志已置位但端口没起」；HTTP 服务记录最近一次绑定/accept 失败原因。
- **配置无效不再误报未连接**：配置文件解析失败时管理页直接显示「设置文件无效」并提供前往设置的操作（服务出于安全仍保持不监听，保存有效 config.json 后重启 QQ 即可）。
- **启动阶段落盘与诊断**：`files/.svc/stage` 只记录当前 pid 走到了哪一步（`boot` / `started` / `running` / `listen-error` / `config-invalid` / `failed:…`），不含账号、令牌或消息内容。管理页在拿不到 `/healthz` 时据此区分「模块未被加载」「模块文件缺失」「启动失败」「端口绑定失败」「服务在跑但地址不一致」。
- **Zygisk 加载状态与模块日志**：`ctl.sh probe` 读取 Zygisk Next 的 `modules_info` 判断知弦是否已被加载，并在无响应时附带最近 24 条 `Q.Kernel` 日志；诊断新增「启动阶段」「Zygisk 加载」两行，复制报告一并带上。
- **补充「读取模块状态失败」**：root 桥接正常但 `ctl.sh probe` 没有返回模块信息时不再误判成没有 root。

QQ 适配仍为 9.5.0（17430）；刷入后需整机重启生效。

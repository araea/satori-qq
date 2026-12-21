# 知弦 0.62.3

## 修复部分机型打开 QQ 闪退

- **模块线程不再让异常爬出杀死 QQ 进程**：Android 上任何线程的未捕获异常都会终止宿主进程。会话轮询 `peekSession()`、监听注册线程、主开关监视线程、通知主线程看门狗 / 补发任务 / Activity 生命周期回调、重启工作线程现在都有顶层 `Throwable` 保护；某个 QQ 版本上某条反射/扫描路径失配时只会让探针重试并把原因写进 `session` 诊断，不会再闪退。
- **反射扫描更保守**：`hasNoArgMethod` / `scanNoArgReturning` / `scanFieldsReturning` / `describeMethods` / `invokeAddListenerFallback` 整段包在异常保护里；`getDeclaredMethods()`、字段类型解析遇到缺失类（`NoClassDefFoundError` 等）也只会返回失败，不会终止线程。
- **配合 0.62.2 的启动链路**：0.62.2 先启动 hub，再在独立线程安装可选生命周期跟踪；本版补齐会话探测与注册线程的保护后，即使 QQ 新版本的内核反射路径变化，QQ 本体也能正常启动，管理页会显示具体的 `session` / `online_detail` 诊断而不是服务消失或闪退。

QQ 适配仍为 9.5.0（17430）；刷入后需整机重启生效。

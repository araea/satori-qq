# 知弦 0.62.4

## 修复 RFix/Tinker 子类加载器下拿不到内核会话

用户诊断显示 `no-runtime(QFixApplicationImplProxy)` 且 `内核接口` 自检异常，但端口和通知都正常；根因是部分 QQ 安装的 RFix/Tinker 会把真实的 `MobileQQ` 与内核类放在子类加载器里，而 native 传进来的代理 `Application` 的加载器只能看到另一份静态字段为空的类，导致 `MobileQQ.getMobileQQ()` 永远返回 null。

- **动态定位 QQ 真正的 classloader**：`Ref` 支持 `rebind(ClassLoader)`（清空类缓存并递增 epoch）；`QQClient.mobileQQ()` 先试当前加载器，再遍历 Application 代理/委托对象图（`delegateApplication`、`applicationLike`、`mApplicationReal` 等所有 `com.tencent`/`mqq` 字段，以及生命周期回调记录的真实 Activity/Application）收集候选加载器，逐个尝试 `MobileQQ.getMobileQQ()` / `sMobileQQ`；找到后立即切换共享 `Ref`，会话、监听器、兼容自检、SSO 钩子全部跟着切换到同一份 QQ 类。
- **即使找不到 MobileQQ 也能找到 AppRuntime**：对象图中直接识别带无参 `getCurrentUin()` + `isLogin()` / `getAccount()` 的 `AppRuntime` 实例，避免只依赖 `MobileQQ` 入口。
- **SSO 原生钩子区分加载器**：`nativeInstallSsoHook` 改为传入模块加载器与 QQ 真实加载器，`IQQNTWrapperSession$CppProxy` 用 QQ 加载器加载，回调类用模块加载器加载；首次安装推迟到 `onSession()` 取得会话与正确加载器之后。
- **兼容性自检容错与缓存失效**：`Compat` 的反射方法/字段/回调探测全部加异常保护；兼容自检缓存绑定 `Ref` 的 loader epoch，加载器切换后自动重算，不再把错误结果缓存 10 分钟。
- **诊断**：`/healthz` 增加 `loader` 字段（当前加载器、是否找到 MobileQQ/AppRuntime、epoch 与对象图摘要）；管理页新增「类加载器」诊断行，内核接口错误直接显示原因而不是 `undefined / undefined`。
- **线程安全**：延续 0.62.3 的顶层 `Throwable` 保护，所有新增的反射/对象图扫描均包在异常保护内，任何 QQ 变体下只会降级诊断，不会影响 QQ 启动。

QQ 适配仍为 9.5.0（17430）；刷入后需整机重启生效。

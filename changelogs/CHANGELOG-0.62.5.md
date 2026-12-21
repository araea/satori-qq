# 知弦 0.62.5

## 修复 Android 13 及以下设备 `Reflect` 加载失败（NoClassDefFoundError）

用户诊断报告：

- `类加载器：app=BaseApplicationImpl loader=PathClassLoader epoch=0`：0.62.4 的 Application 图兜底已经能拿到真实 QQ Application；
- 但 `内核会话：getRuntimeService2:NoClassDefFoundError / getRuntimeService1:NoClassDefFoundError`，且 `内核接口：自检异常：java.lang.NoClassDefFoundError: com.satori.qq.xp.Reflect`。

根因：0.60.0 为反射热路径缓存引入了 `java.lang.ClassValue`，这个类 **Android 14（API 34）才有**，而模块 minSdk 是 26。在 Android 13 及更早的设备上，`com.satori.qq.xp.Reflect` 一加载就失败，随后所有 `Ref` 调用（`mobileQQ`、`getRuntimeService`、`Compat.audit`）全部抛 `NoClassDefFoundError`，QX 进程里能看到服务在跑，却一直 `session-missing`。开发机是 Android 16（API 37），所以本地测试完全没暴露。

同时排查并清理了全部高于 minSdk 26 的 API 依赖：

- `Reflect` 的 `ClassValue` 缓存换成 `ConcurrentHashMap<Class<?>, ClassCache>`（QQ 类在进程内不卸载，热路径仍是一次查表）。
- 源码里的 `record`（`History`、`Events`、`Requests`、`CallLedger`、`QunWeb.Ticket`）在 D8 下会引用 Android 14 才有的 `java.lang.Record` / `java.lang.runtime.ObjectMethods`，全部改成普通 `final class` + 访问器。
- `List.of` / `Map.of` / `Map.entry` / `Map.ofEntries`（API 30）、`Stream.toList()`（API 34）替换为 `Arrays.asList` / `Collections.singletonList` / `Collections.emptyMap` 等 API 1 级集合。
- `Notification.Builder.setFlag(int, boolean)`（API 30）改为 build 后直接修 `Notification.flags |= FLAG_NO_CLEAR`。
- `PackageInfo.getLongVersionCode()`（API 28）改为读取 `versionCode`（QQ 与模块的 versionCode 都在 int 范围内）。
- **新增 `scripts/api-check.py`**：`build.sh` 在 `javac` 后把 class 常量池与 SDK 的 `api-versions.xml` 对照，发现任何 > API 26 的类/方法/字段引用直接失败。当前输出 `api-check OK: no API > 26 references`。
- 诊断增强：`/healthz` 增加 `android`（系统版本 + API level），管理页诊断报告增加「系统版本」；异常文本会带上完整 cause 链，缺类/初始化失败不再只显示一个类名。

41 项 JVM 测试 + qqguard 状态机通过，`./build.sh` 通过 API 26 检查。刷入后需整机重启生效。

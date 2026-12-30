# 知弦 satori-qq

QQ NT 的 Satori v1 实现端，通过 Zygisk 提供本机 Satori 接口。

## 安装

需要 Android 8.0+、`arm64-v8a`、QQ 9.5.5（17558）或兼容版本，以及 [Zygisk Next](https://github.com/Dr-TSNG/ZygiskNext)。

从 [Releases](https://github.com/araea/satori-qq/releases) 下载 `SatoriQQ-module.zip`，在 KernelSU、APatch 或 Magisk 中刷入并重启设备。打开模块管理页确认 QQ 账号与连接状态。

## 使用

默认监听 `127.0.0.1:3001`。端口、令牌和运行状态在模块管理页配置。

- [构建](build.sh)
- [发布](scripts/release.sh)
- [QQ 升级检查](scripts/qq-upgrade.sh)
- [管理页源码](webroot-src/)
- [Satori 事件与接口实现](src/com/satori/qq/satori/)
- [QQ 适配实现](src/com/satori/qq/qq/)
- [后台看守](scripts/qqguard.sh)

接口与行为以源码和 `module.prop` 为准。

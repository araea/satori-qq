# 知弦（satori-qq）

QQ 的 Satori v1 实现端：Zygisk 注入 QQ NT 内核，本机提供 Satori 接口

[![GitHub](https://img.shields.io/badge/GitHub-araea%2Fsatori--qq-181717?logo=github&logoColor=white)](https://github.com/araea/satori-qq)
[![Release](https://img.shields.io/github/v/release/araea/satori-qq?logo=github&logoColor=white&color=2ea44f)](https://github.com/araea/satori-qq/releases)

## 安装

需要 Android 8.0+（`arm64-v8a`）、QQ 9.5.5（17558）与 [Zygisk Next](https://github.com/Dr-TSNG/ZygiskNext) 1.5.0+；使用 Magisk 时关闭内置 Zygisk。

从 [Releases](https://github.com/araea/satori-qq/releases) 下载 `SatoriQQ-module.zip`，在 KernelSU / APatch / Magisk 中刷入并重启设备。在 root 管理器里点「知弦」打开管理页，确认账号与连接状态。

## 使用

服务默认监听 `127.0.0.1:3001`，默认不校验令牌；端口与令牌在管理页「连接设置」里修改，保存后重启 QQ 生效。

[接入与限制](docs/usage.md) · [Satori v1 接口](docs/SATORI_SUPPORT.md) · [后台看守](docs/qqguard.md)

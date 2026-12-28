# 知弦（satori-qq）

QQ 的 Satori v1 实现端。Zygisk 注入 QQ NT 内核，本机提供 Satori 接口，收发消息与媒体。

[![GitHub](https://img.shields.io/badge/GitHub-araea%2Fsatori--qq-181717?logo=github&logoColor=white)](https://github.com/araea/satori-qq)
[![Release](https://img.shields.io/github/v/release/araea/satori-qq?logo=github&logoColor=white&color=2ea44f)](https://github.com/araea/satori-qq/releases)

## 安装

- Android 8.0 或更高版本，`arm64-v8a`；模块原生库支持 16 KiB 内存页。
- QQ `com.tencent.mobileqq`，当前适配 QQ 9.5.5（17558），兼容 9.5.0（17430）。
- [Zygisk Next](https://github.com/Dr-TSNG/ZygiskNext) 1.5.0 或更高。使用 Magisk 时关闭内置 Zygisk；不需要 LSPosed 或 Xposed。

1. 在 KernelSU / APatch / Magisk 中刷入 `SatoriQQ-module.zip`（可从 [GitHub Releases](https://github.com/araea/satori-qq/releases) 下载；模块管理页检查更新时优先使用阿里云镜像，失败自动回退 GitHub）。
2. 重启设备。重启 QQ 或热重载不能替代整机重启。
3. 在 root 管理器的模块列表里点「知弦」打开管理页，确认 QQ 账号与连接状态。

不需要另装应用。Magisk 没有模块网页界面，可以直接用模块自带的 `ctl.sh`。

## 管理页

<p>
  <img src="artwork/webui/overview.png" width="30%" alt="知弦概览，展示连接状态和接入地址">
  <img src="artwork/webui/connection.png" width="30%" alt="深色模式下的连接设置">
  <img src="artwork/webui/diagnostics.png" width="30%" alt="运行诊断和需关注筛选">
</p>

- **概览**：状态仪显示结论、登录账号、三项读数（客户端 / 已在线 / 监听端口）与可执行按钮；连接链路依次展示 QQ 账号、本机服务与 Satori 客户端。点整行即可复制地址或令牌，也可直接复制 Koishi 配置或打开 QQ。
- **连接**：修改端口与令牌（实时校验、可撤销、保留草稿、冲突提醒），并分别复制 HTTP 和 WebSocket 地址。保存后重启 QQ 生效。
- **管理**：集中放置模块开关、保活看守、重启 QQ、通知设置、版本更新、「外观」主题（跟随系统 / 浅色 / 深色）与停止运行。安装新版后需要重启手机。
- **诊断**：17 项检查按「运行状态 / 连接与内核 / 设备与资源」分组，可筛出需关注的项目。复制报告会保留全部检查项，排除账号、令牌、消息和原始日志。

页面先呈现上次状态再刷新；源码在 `webroot-src/`，`scripts/build-webui.sh`（esbuild）生成 `webroot/`。截图使用模拟数据。[管理页设计、兼容性与验证方法](docs/WEBUI.md)记录了性能与轮询测试。

## 使用

服务默认监听 `127.0.0.1:3001`，默认不校验令牌。端口与令牌在管理页的「连接设置」里改，保存后重启 QQ 生效。

Koishi 用 `adapter-satori` 连接：

```yaml
plugins:
  server:
    port: 5140
    selfUrl: 'http://127.0.0.1:5140'
  assets-local: {}
  adapter-satori:
    endpoint: 'http://127.0.0.1:3001'
    token: ''
```

`selfUrl` 与 `server.port` 必须一致。配置令牌后，客户端要使用相同的值。管理页的「模块开关」是总开关，关闭后不监听端口、不显示通知、不持有唤醒锁、不保活。常驻通知与唤醒锁默认自动管理，细节见[运行行为](docs/usage.md)。

## 接口

已核验的方法、事件与消息元素见 [Satori v1 接口](docs/SATORI_SUPPORT.md)。HTTP 请求带 `Authorization: Bearer <token>`：缺失令牌返回 401，令牌不对返回 403。每个非 2xx 响应都是 `{"code": "...", "message": "..."}`，客户端按 `code` 判断。QQ 没有对应能力的方法返回 404。性能数据见[性能](docs/performance.md)。

## 检查后台状态

在 root shell 运行 `sh /data/adb/satori-qq/qqguard.sh status --json`。用 `running` 判断看守是否在运行，`online` 表示本次探测到的 QQ 登录状态。管理页会用「内核通道未就绪 / 正在识别账号 / 等待登录」区分端口就绪但还没接通 QQ 内核的情况；排查时点「复制报告」即可带走不含令牌与账号的诊断。详见[后台看守](docs/qqguard.md) 与[运行行为](docs/usage.md)。

## 限制 / 风险

- QQ 会检查运行环境。检测到注入框架或 hook 引擎时可能触发登录风控、掉线或反复验证。知弦用 Zygisk 注入，不含 ART hook 引擎。
- 发送与群管理靠反射调用混淆过的类，QQ 升级后可能失配，接收不受影响。升级后模块会在 `/healthz` 的 `qq_upgrade` 里报出断在哪，核对办法见 [QQ 升级后怎么核对](docs/SATORI_SUPPORT.md#qq-升级后怎么核对)。
- QQ 被系统冻结或结束时服务断开。知弦带进程内保活，root 侧另有看守 `qqguard`。保持在线会增加耗电。
- 媒体最多等 45 秒确认，文字 20 秒。超时返回 `send outcome unknown`，原消息可能稍后送达，不要盲目重发。
- 资源链接（收到的媒体与 `upload.create` 的结果，形如 `internal:red/{uin}/_tmp/{id}`）经 `/v1/proxy` 回读。该路由只监听本机、不带鉴权，不要公开转发。
- 写操作没有开关；成功表示已交给 QQ 派发，不代表投递确认。落盘只在 `files/.svc`，通知与后台细节见[运行行为](docs/usage.md)。

## 链接

- [Satori v1 接口](docs/SATORI_SUPPORT.md)
- [Satori 协议](https://satori.chat/zh-CN/protocol/api.html)
- [MIT](LICENSE-MIT) / [Apache-2.0](LICENSE-APACHE)

# 知弦（satori-qq）

QQ 的 Satori v1 实现端。Zygisk 注入 QQ NT 内核，本机提供 Satori 接口，收发消息与媒体。

[![GitHub](https://img.shields.io/badge/GitHub-araea%2Fsatori--qq-181717?logo=github&logoColor=white)](https://github.com/araea/satori-qq)
[![Release](https://img.shields.io/github/v/release/araea/satori-qq?logo=github&logoColor=white&color=2ea44f)](https://github.com/araea/satori-qq/releases)

## 安装

- Android 8.0 或更高版本，`arm64-v8a`；模块原生库支持 16 KiB 内存页。
- QQ `com.tencent.mobileqq`，当前适配 QQ 9.5.0。
- [Zygisk Next](https://github.com/Dr-TSNG/ZygiskNext) 1.5.0 或更高。使用 Magisk 时关闭内置 Zygisk；不需要 LSPosed 或 Xposed。

1. 在 KernelSU / APatch / Magisk 中刷入 `SatoriQQ-module.zip`。
2. 重启设备。重启 QQ 或热重载不能替代整机重启。
3. 在 root 管理器的模块列表里点「知弦」打开管理页，确认 QQ 账号与连接状态。

不需要另装应用。Magisk 没有模块网页界面，可以直接用模块自带的 `ctl.sh`。

## 使用

服务默认监听 `127.0.0.1:3001`，默认不校验令牌。端口与令牌在管理页的「连接设置」里改，保存后重启 QQ 生效。

常驻状态通知与唤醒锁不需要设置：模块开启时自动在通知栏显示服务状态（点按回到 QQ），并自动持有 CPU / Wi-Fi 唤醒锁；关闭模块时一起撤销。通知没有任何操作按钮。QQ 回到前台时会清掉自己的通知，模块会在一次呼吸内补回来。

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

`selfUrl` 与 `server.port` 必须一致。配置令牌后，客户端要使用相同的值。

管理页的「模块开关」是总开关。关闭后不监听端口、不显示通知、不持有唤醒锁、不保活，效果与没有安装模块相同；开关写在 QQ 数据目录的 `files/.svc/enabled`，拨动后一两秒内生效。

## 性能

- 读接口（消息列表、成员列表、群/好友列表、检索、能力目录等）按状态版本缓存已序列化的响应，重复读取不再进入内核或重新转换；消息、目录、登录各有独立版本号，收到消息、成员变动或写动作会立即让对应缓存失效。
- 反射层按 Class 缓存字段、方法重载、构造器与 Class 查找结果，只设置一次可访问性；事件转换、历史与成员查询不再反复 `Class.forName` / 拼接签名。
- 历史页、成员页、好友资料、群资料、群名、uin↔uid、CoreInfo 与图片下载都有内存缓存；WebSocket 事件写线程按批一次 flush，HTTP keep-alive 连接复用线程池。
- JSON 响应与事件帧直接序列化成 UTF-8 字节（不经过大字符串），事件帧不再做 `JSONObject → String → UTF-8 bytes` 的两次拷贝；HTTP 头解析在缓冲区内一次扫描。
- 读接口第一次仍要等 QQ 内核；缓存只在数据未变时生效，不会为了快而返回过期消息。
- 本机基准（20 次 p50）：`message.list` 11.15→0.11ms、`internal/message_search` 72.96→0.11ms、`guild.member.list(1589 人)` 6.75→0.26ms、`friend.list` 2.93→0.12ms、`internal/capabilities` 1.68→0.13ms、`login.get` 0.41→0.11ms。

## 接口

已核验的方法、事件与消息元素见 [Satori v1 接口](docs/SATORI_SUPPORT.md)。

HTTP 请求带 `Authorization: Bearer <token>`。缺失令牌返回 401，令牌不对返回 403。每个非 2xx 响应都是 `{"code": "...", "message": "..."}`，客户端按 `code` 判断。QQ 没有对应能力的方法返回 404。

## 限制 / 风险

- QQ 会检查运行环境。检测到注入框架或 hook 引擎时可能触发登录风控、掉线或反复验证。知弦用 Zygisk 注入，不含 ART hook 引擎。
- 发送与群管理靠反射调用混淆过的类，QQ 升级后可能失配。接收不受影响。升级后模块会自己察觉并在 `/healthz` 的 `qq_upgrade` 里报出断在哪，核对办法见 [QQ 升级后怎么核对](docs/SATORI_SUPPORT.md#qq-升级后怎么核对)。
- QQ 被系统冻结或结束时服务断开。知弦带进程内保活，root 侧另有看守 `qqguard`。保持在线会增加耗电。
- 媒体最多等 45 秒确认，文字 20 秒。超时返回 `send outcome unknown`，原消息可能稍后送达，不要盲目重发。
- 资源链接（收到的媒体与 `upload.create` 的结果，形如 `internal:red/{uin}/_tmp/{id}`）经 `/v1/proxy` 回读。该路由只监听本机、不带鉴权，不要公开转发。
- 落盘只在 QQ 数据目录的隐藏目录 `files/.svc`，线程名、通知渠道 id 与唤醒锁 tag 都不带模块名。
- 常驻通知是低重要性、无声、不可手动清除的条目。部分 ColorOS 机型开启了「隐藏静默通知图标」后，状态栏不显示图标，但通知中心里仍能看到它。
- 写操作没有开关，成功表示已交给 QQ 派发，不代表投递确认。

## 检查后台状态

在 root shell 运行 `sh /data/adb/satori-qq/qqguard.sh status --json`。用 `running` 判断看守是否在运行，`online` 表示本次探测到的QQ登录状态。正常在线期间，持久化的最后在线时间最多间隔约 5 分钟刷新一次。

看守默认每 30 秒探测一次登录，每 5 秒检查冻结状态。使用同一脚本的 `pause` 暂停看守，`start` 恢复。保持在线会增加耗电。系统回收进程、网络切换和账号掉线仍可能中断服务。

## 链接

- [Satori v1 接口](docs/SATORI_SUPPORT.md)
- 消息检索默认走 QQ 本地全文索引（`internal/message_search`），覆盖整段聊天历史，支持 `next` 翻页与全库/单会话两种范围
- 群身份头衔：`internal/title_list` 读目录与角色，`internal/title_wear` 给自己佩戴身份头衔，或由群主写一枚「群主 / 管理员」专属头衔
- [Satori 协议](https://satori.chat/zh-CN/protocol/api.html)
- [MIT](LICENSE-MIT) / [Apache-2.0](LICENSE-APACHE)

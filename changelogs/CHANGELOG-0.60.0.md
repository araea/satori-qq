# 知弦 0.60.0

## QQ 9.5.0 适配

- `internal/compat` 新增 `methods` 表：按接口、方法名与参数个数核对 74 个关键内核入口；升级后第一眼就能看到方法签名失配，不必等动作超时。
- `internal/compat` 静态自检 266/266 通过（9.5.0 安装包：类型 99、服务 7、结构体 27、回调 45、QQ 侧 10、方法 74、生命周期 3、pskey 1）。
- `group_file_get` 先查群根目录列表（9.5.0 上字段与 `getGroupFileInfo` 一致，毫秒级返回），列表里没有才问内核；`group_file_download` 恢复 9.5.0 的三参数 `onlyDownloadFile(Contact, fileId, ArrayList<DownloadGroupFileParams>)` 主路径并回填 `url`，完成通知按 `file_id`/文件名/路径尾段匹配，等不到时再退 `transGroupFile` 与 `QQfile_recv` 文件名回查。
- `group_ext_list` 的 `force=true` 在 9.5.0 上若只推到缓存列表，1.5 秒后自动退回缓存的 `force=false` 查询并标 `stale`，不再固定等 6 秒超时。
- `honor_display` 不带 `show`/`enable` 时恢复为纯读，不再默认写群设置（与 `title_display` 和文档一致）；`group_settings` 只读模式在详情缓存缺失时自行拉一次。
- `like` 的 JCE 回包解析兼容 9.5.0 的嵌套 `sBuffer`（`{"RespFavorite":{"QQService.RespFavorite":bytes}}`）、长度头包含/不包含自身、通道已剥头以及字符串形态的字节值；解析失败时带回原始十六进制片段便于定位。
- `guild.member.list` 过滤已删除（`isDelete=true`）与 uin=0 的幽灵成员，不再出现 `user.id = "0"` 的条目。
- 图片双通道下载取消时不再把 `InterruptedIOException` 当错误刷 logcat；发送图片不再在正常路径写错误日志。

## 性能

- 新增读接口响应缓存：按 `消息 / 目录 / 登录` 三个独立版本号与 TTL 缓存最终 JSON 字节；写动作与内核事件推进对应版本，缓存立即失效。重复读取同一消息页、成员表、好友表、能力目录、检索结果不再进入内核或重复序列化。
- 反射层重写：按 Class 缓存字段、方法重载、构造器与字段/方法解析结果；`Class.forName` 结果缓存；`setAccessible` 只做一次；零参数调用走无分配快路径；`getOrNull`/`getLong` 单次字段查找。
- `Capabilities.build()` 进程内只构建一次；`ExtraSvc.find()` 从线性扫描改为哈希索引；兼容性自检每 10 分钟只算一次。
- 目录缓存直接绑定版本号：群列表、群名、成员页、好友页、好友 CoreInfo、uin↔uid、CoreInfo 资料、应用运行时与在线状态、QQ 版本号都按真实变更或短 TTL 缓存，不再靠每 5 秒重建大 JSON。
- 历史查询的诊断 trace 只在 verbose 日志开启时构建；常规读取不再无条件采样记录、反射字段、拼接诊断串。
- HTTP 服务改用可复用的缓存线程池（含连接集合与停服清理），不再每个 TCP 连接新建线程。
- 本地消息检索的纯文本与大小写缓存进 `MsgStore.Rec`，重复检索不再反复解析元素串。
- Stealth 快照缓存从 5 秒延长到 60 秒，减少 `/healthz`、`internal/status` 在稳定期的 `/proc` 扫描开销。

- `group_file_upload` 改用 `MsgService.sendMsg` 携带 `FileElement`（`fileBizId=102`）上传并提交到群根目录：9.5.0 的 `onlyUploadFile` 只触发传输通知、不会把文件写进群目录（实测还会回 `2006012`）；发出去的文件消息计入回声抑制，再用群文件列表按名字核实。
- 文件上传/发送统一先暂存到 QQ 自己的 `QQfile_recv` 目录，并用纯 Java 计算 MD5：放在缓存或 `/sdcard` 的源文件会让 9.5.0 原生富媒体上传直接回 `rich media transfer failed`；`/sdcard` 下 QQ 无权读取的文件会明确报错并提示改用 `upload.create`。
- 读缓存 TTL 按版本号尽量延长（消息/成员/目录/登录/能力目录），目录版本并入群列表与成员版本，外部成员或群变化立即失效；写动作按类型精确失效（发消息不再清空成员/目录缓存）。JSON 响应与事件帧直接写 UTF-8 字节，HTTP 头在缓冲区内一次扫描、小响应头体单包写出；成员列表直接由内核 `MemberInfo` 构造 Satori 成员，不再经过中间 JSON；内核服务对象按会话缓存。
- 真机基准（`~/bench.py`，同机 20 次 p50）：`login.get` 0.41→0.11ms，`internal/capabilities` 1.68→0.13ms，`guild.list` 1.10→0.10ms，`friend.list` 2.93→0.12ms，`guild.member.list(129187254)` 6.75→0.26ms，`message.list` 11.15→0.11ms，`internal/message_search` 72.96→0.11ms，`mode=local` 1.48→0.10ms。

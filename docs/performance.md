# 性能

- 读接口（消息列表、成员列表、群/好友列表、检索、能力目录等）按状态版本缓存已序列化的响应，重复读取不再进入内核或重新转换；消息、目录、登录各有独立版本号，收到消息、成员变动或写动作会立即让对应缓存失效。
- 反射层按 Class 缓存字段、方法重载、构造器与 Class 查找结果，只设置一次可访问性；事件转换、历史与成员查询不再反复 `Class.forName` / 拼接签名。
- 历史页、成员页、好友资料、群资料、群名、uin↔uid、CoreInfo 与图片下载都有内存缓存；WebSocket 事件写线程按批一次 flush，HTTP keep-alive 连接复用线程池。
- JSON 响应与事件帧直接序列化成 UTF-8 字节（不经过大字符串），事件帧不再做 `JSONObject → String → UTF-8 bytes` 的两次拷贝；HTTP 头解析在缓冲区内一次扫描。
- 读接口第一次仍要等 QQ 内核；缓存只在数据未变时生效，不会为了快而返回过期消息。
- 管理页探测在服务在线时直接复用 `/healthz` 返回的 QQ 版本号，省掉每次轮询的 `dumpsys package`；`qqguard status` 在管理页探测里跳过一次重复的 `/healthz` 请求。
- 本机基准（20 次 p50）：`message.list` 11.15→0.11ms、`internal/message_search` 72.96→0.11ms、`guild.member.list(1589 人)` 6.75→0.26ms、`friend.list` 2.93→0.12ms、`internal/capabilities` 1.68→0.13ms、`login.get` 0.41→0.11ms。

## 0.66.0 流式媒体与统一回执

- 上传请求体流式写入临时文件并增量 SHA-256，避免整段读入内存；接收资源发布时记录 owner/mime/filename/size/sha256/TTL，读取走流式与 Range。
- 幂等账本与回执分类避免 unknown 盲目重发，发送统计/队列/熔断/限频在 health/status 统一可见。

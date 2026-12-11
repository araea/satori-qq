# 0.57.0 · 适配 QQ 9.3.95，修群文件搜索与一批静默超时

## QQ 9.3.95

- `SilkCodecWrapper` 的混淆名被替换：`b` → `init`、`d` → `deleteCodec`、解码 `c` → `decode`，native 句柄字段 `r` → `e`。语音发送与 SILK 解码按新名优先、旧名回退；`internal/compat` 的 `qq_side` 同时认两套名字。
- `IPskeyManager` 回调类再次重排（`ei2.a` → `ek2.a`），本端原本就按方法形状动态代理，不受影响。
- `QRoute` 只有混淆字段变化，`QRoute.api` 不变。
- 自检 192/192 通过。

## 注入

- Zygisk 的 `PROCESS_ON_DENYLIST` 只表示进程在加载器名单里，加载器已经执行过策略。native 侧过去再拒绝一次，QQ 被加进名单后重启就完全不再注入（端口消失）。现在与 satori-wx 一致：只按主进程 / 主用户条件判断，名单交给加载器。

## 群文件

- `group_file_search` 改用 `searchGroupFile(keywords, SearchGroupFileParams, IOperateCallback)`：`groupIds` / `groupNames` 成对传入，结果从 `onSearchGroupFileInfoUpdate` 取；`searchGroupFileByWord` 作为退路，并用正确的 `ISearchGroupFileCallback` 与显式 `int.class`。空关键词 400，不再 15 秒超时。
- 回执的 `data.item` 只保留真正命中的文件，新增 `isEnd`、`totalMatchCount`、`ownerMatchCount`、`syncCookie`、`scanned`、`word`；`isEnd=false` 时用 `searchMoreGroupFile` 翻页。
- `group_file_list` 删掉一直只回空 body 的 raw OIDB `OidbSvcTrpcTcp.0x6D8_1` 退路，只走内核；回执不再带 `oidb_error`。
- `group_essence_latest` 改走精华页数据接口（内核 `getGroupLatestEssenceList` 在 9.3.95 回 `code=2 system error!`）。
- `group_file_download` / `upload` 的传输等待句柄用完即删，不再泄漏。

## 群读

- `group_shut_up_list`、`group_member_level`、`group_ext_list` 的结果本来就在 `IKernelGroupListener` 里，过去等只回 ack 的 `IOperateCallback` 每次 15 秒超时。现在按监听器事件取；禁言名单为空时回 `empty/assumed`，不再干等。
- `guild.member.list` 增加成员版本号缓存：成员资料一变就失效，重复读取大群名单从 ~105ms 降到内存级。

## 热路径与资源

- 每次 `message.create` 不再同步执行 6 次 `getMsgsByMsgId` 回查和 `dumpSent` 的 6 次回查、也不再无条件把元素反射结果写 logcat；发送回执只登记 msgId，真正的 `MsgRecord` 由内核回声并入。
- HTTP/1.1 keep-alive：同一 TCP 连接可连续请求，不再每个请求新建连接和线程。
- WebSocket 每条连接一个**有界**发送队列和写线程；慢客户端只影响自己，不会在 QQ 内核回调线程或全局事件锁里阻塞；队列满直接断开。
- 常驻通知的内容没变时，`getActiveNotifications()` 从每秒一次降到 5 秒一次（每天少八万多次 binder 调用）；`getAppTasks()` 同样缓存 5 秒。
- 反射 `getOrNull` 增加字段缓存；媒体临时目录只解析一次。
- `guild.member.list` 首次历史转换的成员表等待从 15 秒降到 2 秒，超时后后台刷新。

## 不兼容变化

- `group_file_search` 的 `data.item` 现在是**命中项**，不是内核原始第一页；需要原始页的客户端请从 `capabilities` 改用新的 `syncCookie` 语义或直接读 `scanned`。
- 空关键词从「15 秒超时」改为 HTTP 400 `invalid_request`。
- `group_file_list` 回执不再有 `oidb_error`，`source` 恒为 `kernel`。
- 参数错误统一为 HTTP 400（过去部分扩展动作会回 500）。

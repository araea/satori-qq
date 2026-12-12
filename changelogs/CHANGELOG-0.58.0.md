# 知弦 0.58.0

## 全库检索：从「最近四千条」到 QQ 的整段本地历史

`internal/message_search` 不再只扫模块自己的 `MsgStore` 环，而是走 QQ 聊天记录搜索页同一条
本地 FTS：`IKernelSearchService.searchMsgWithKeywords` 与 `searchChatsWithKeywords`，读
`nt_msg.db` 旁的 `group_msg_fts.db` / `buddy_msg_fts.db`。模块启动前、QQ 重启后、从未推送过
的消息都能搜到，语料从最多 4000 条变成整个本地历史（本机实测索引约 920 MB）。

- 指定 `channel_id`：一次内核检索拿到命中页，`next` 继续翻，只调 `searchMoreMsgWithKeywords`；
  不再重跑第一页。
- 不带 `channel_id`：先做会话级检索拿命中会话摘要，再只对摘要里没有消息样本的会话补一页；
  不再把联系人表逐个扫一遍（旧实现最多扫 128 个会话，实测 3.7 秒；新路径先做一次会话级检索，
  通常 1 秒出头）。
- `mode=auto|kernel|local`、`scan_chats`、`user_id`、`before`/`after`、`limit` 和 `next` 分页。
- `message_context` 的中心消息不在本地环、或前后文不够时，按 `msgSeq` 从内核历史补一段；
  重启后对旧消息仍然可用。
- 新增只读诊断口 `internal/search_probe`，原样看内核 FTS 回包，QQ 升级适配时不用猜。

## 读历史不再一条条补

- `getHistory` 遇到空壳记录时，原来一条记录发一次 `getMsgsByMsgId`；现在整页 id 一次
  `getMsgsByMsgIds` 批量补齐。实测旧游标翻 50 条从多次往返降到约 50 毫秒。
- 游标页即使记录是空壳也不再退回「最新一页」，翻旧消息不会悄悄变成第一页。
- 群成员表加了 `uin → member` 索引；大群按号码找成员从扫几千人变成 O(1)。
- 删除了每条消息都无条件拼接、却从未被读取的 `lastParseDebug` 诊断串。

## 事件热路径

- 事件转换（读内核字段、拼 Satori JSON、补群名/成员名）移出全局投递锁；锁里只留编号、序列化与入队。
- `selfUin()` / `selfNick()` 加 1 秒短缓存，不再每条消息反复反射 `AppRuntime`；事件里的 `login`
  按账号昵称缓存。
- 重放缓冲改存已序列化帧，不再为每条事件保留一份 `JSONObject`；重放直接发原帧。
- WebSocket 写线程按批合并帧、一次 flush；高流量群里不再每条事件一次 write/flush 系统调用。
- 撤回等「原消息已投递」改看真正的投递集合，不再把「已登记」当成「已投递」。

## 诊断

- `internal/status.events` 给出事件条数、转换/投递平均与最大耗时；`inbound` 计数照旧。
- `internal/status` 的检索结果带 `source`、`scanned`、`elapsed_ms`、`partial`，调优不必猜。

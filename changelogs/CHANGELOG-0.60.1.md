# 知弦 0.60.1

- 修复 `guild.member.get` / `guild.member.list` 的群聊等级异常：改读内核 `MemberInfo.memberRealLevel`（QQ 客户端自己用的 `TroopMemberInfo.realLevel`，与群身份页的等级一致），旧字段 `memberLevel` 只在真实等级缺失时回落。此前读旧字段可能比实际等级滞后一档。
- 新增 `MemberLevelTest`，钉住真实等级优先、旧字段回落与空成员安全。

QQ 适配仍为 9.5.0；改动在 Java 层（dex 内嵌在 `libsatori.so`），装机后需重启手机生效。

# 后台看守

在 root shell 运行 `sh /data/adb/satori-qq/qqguard.sh status --json`。用 `running` 判断看守是否在运行，`online` 表示本次探测到的 QQ 登录状态。正常在线期间，持久化的最后在线时间最多间隔约 5 分钟刷新一次。

看守默认每 30 秒探测一次登录，每 5 秒检查冻结状态。使用同一脚本的 `pause` 暂停看守，`start` 恢复。保持在线会增加耗电。系统回收进程、网络切换和账号掉线仍可能中断服务。

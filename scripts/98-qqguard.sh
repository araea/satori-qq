#!/system/bin/sh
# KernelSU / ReSukiSU service.d：开机恢复 qqguard 状态（独立 watchdog，root 运行）。
#
# 装法（不用知弦模块 zip 时的最小安装）：
#   mkdir -p /data/adb/satori-qq
#   cp scripts/qqguard.sh          /data/adb/satori-qq/qqguard.sh
#   cp scripts/98-qqguard.sh       /data/adb/service.d/98-qqguard.sh
#   chmod 0755 /data/adb/satori-qq/qqguard.sh /data/adb/service.d/98-qqguard.sh
#
# 随模块安装时由模块自己的 service.sh 负责。模块禁用时同样尊重模块状态。
[ -d /data/adb/modules/satori_qq ] && exit 0
GUARD=/data/adb/satori-qq/qqguard.sh
[ -x "$GUARD" ] || exit 0
umask 077
setsid /system/bin/sh "$GUARD" boot </dev/null >/dev/null 2>&1 &

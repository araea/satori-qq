#!/data/data/com.termux/files/usr/bin/bash
# QQ 升级后一条命令核对知弦：
#   1. 把手机上装着的 QQ 安装包存进 ~/archive/qq-apk/qq-<版本>+<构建号>.apk（已有就跳过）；
#   2. 与上一个版本的安装包做 dex-diff（模块点名的类、内核包的增删、成员签名变化），
#      报告存成 ~/archive/qq-apk/diff-<旧>-<新>.txt；
#   3. 让运行中的模块强制重算内核接口面自检，列出缺了什么、哪些调用的签名对不上；
#   4. 自检通过后，安装包只留最新两版（每份约 400 MB）。
#
# 只读：不改模块、不重启 QQ。需要 root（读安装包）与本机 3001 端口上的知弦。
#   scripts/qq-upgrade.sh [--port 3001] [--keep 2]
# 令牌从 SATORI_TOKEN 读取。端口优先级为 --port、SATORI_PORT、本机 SATORI_ENDPOINT。
# 退出码 2 参数，3 连接或 HTTP，
# 4 鉴权，5 自检异常或报告无效，6 运行版本不符，7 接口缺失。
set -euo pipefail
HERE=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
ARCHIVE=${QQ_APK_ARCHIVE:-$HOME/archive/qq-apk}
if [ -z "${QQ_APK_ARCHIVE:-}" ] && [ ! -d "$ARCHIVE" ] && [ -d "$HOME/dev/legacy/archive/qq-apk" ]; then
  ARCHIVE=$HOME/dev/legacy/archive/qq-apk
fi
PORT=${SATORI_PORT:-}
KEEP=2
while [ $# -gt 0 ]; do
  case "$1" in
    --port) PORT=${2-}; [ -n "$PORT" ] || { echo "--port 缺少端口" >&2; exit 2; }; shift 2 ;;
    --keep) KEEP=${2-}; [ -n "$KEEP" ] || { echo "--keep 缺少数量" >&2; exit 2; }; shift 2 ;;
    *) echo "用法：qq-upgrade.sh [--port 3001] [--keep 2]" >&2; exit 2 ;;
  esac
done
if [ -z "$PORT" ]; then
  [[ ${SATORI_ENDPOINT:-http://127.0.0.1:3001} =~ ^http://(127\.0\.0\.1|localhost):([0-9]+)/?$ ]] ||
    { echo "SATORI_ENDPOINT 必须形如 http://127.0.0.1:3001" >&2; exit 2; }
  PORT=${BASH_REMATCH[2]}
fi
[[ $PORT =~ ^[1-9][0-9]{0,4}$ && $PORT -le 65535 ]] || { echo "端口应在 1 至 65535 之间" >&2; exit 2; }
[[ $KEEP =~ ^[1-9][0-9]*$ ]] || { echo "--keep 必须是正整数" >&2; exit 2; }
mkdir -p "$ARCHIVE"
info=$(su -c "dumpsys package com.tencent.mobileqq")
name=$(sed -n 's/^ *versionName=//p' <<< "$info" | head -1)
code=$(sed -n 's/^ *versionCode=\([0-9]*\).*/\1/p' <<< "$info" | head -1)
[[ $name =~ ^[0-9]+(\.[0-9]+)+$ && $code =~ ^[0-9]+$ ]] || { echo "读不到 QQ 版本（root？）" >&2; exit 1; }
ver="$name+$code"
apk="$ARCHIVE/qq-$ver.apk"
if [ ! -s "$apk" ]; then
  base=$(su -c "pm path com.tencent.mobileqq" | sed -n 's/^package://p' | grep 'base.apk$' | head -1)
  echo "== 存安装包 $ver"
  part=$(mktemp "$ARCHIVE/.qq-apk.XXXXXX")
  trap 'rm -f -- "$part"' EXIT
  su -c "cat '$base'" > "$part"
  [ -s "$part" ] || exit 1
  mv "$part" "$apk"
fi

# 老归档缺少构建号时按同名首版排序。回退安装时绝不清理更新的包。
mapfile -t versions < <(find "$ARCHIVE" -maxdepth 1 -type f -size +0c -name 'qq-*.apk' -printf '%f\n' |
  sed -nE 's/^qq-([0-9]+(\.[0-9]+)+(\+[0-9]+)?)\.apk$/\1/p' | sort -V)
previous=()
for item in "${versions[@]}"; do
  [ "$item" != "$ver" ] || break
  previous+=("$item")
done
prev=
if (( ${#previous[@]} )); then prev=${previous[-1]}; fi
if [ -n "$prev" ]; then
  report="$ARCHIVE/diff-$prev-$ver.txt"
  echo "== dex-diff $prev → $ver"
  python3 "$HERE/dex-diff.py" "$ARCHIVE/qq-$prev.apk" "$apk" > "$report"
  # 摘要：第一段（源码点名、新版没有的类）最要紧；成员变化只数行数。
  awk '/^== /{sec=$0; print; next} sec ~ /新版没有/ {print} ' "$report" | head -40
  echo "   成员变化 $(grep -c '^   [+-] ' "$report" || true) 行，全文 $report"
else
  echo "== 没有更早的安装包可比，下次升级才有 dex-diff"
fi

echo "== 内核接口面自检（模块重算）"
python3 "$HERE/qq-compat.py" "$PORT" "$name" "$code"

# 只清理已排序且确实比当前版本旧的归档。
for ((i=0; i + KEEP <= ${#previous[@]}; i++)); do
  echo "== 删旧安装包 qq-${previous[i]}.apk"
  rm -f -- "$ARCHIVE/qq-${previous[i]}.apk"
done

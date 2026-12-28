#!/system/bin/sh
# 知弦的管理入口：模块管理器里的网页界面（webroot/）只通过它读写，每个动作一条子命令。
#
#   ctl.sh probe                    一次快照：模块、设置、开关、QQ 进程、看守与服务的 /healthz
#   ctl.sh write-config <base64>    原子写入 config.json（有待生效的模块更新时一并写入）
#   ctl.sh set-enabled 0|1          模块主开关；关闭时暂停看守，重新开启时恢复关闭前的看守
#   ctl.sh guard start|stop|kill    常驻守护：保活 / 暂停 / 暂停并关闭 QQ
#   ctl.sh open | relaunch          打开 QQ / 重新启动 QQ（保持看守原来的模式）
#   ctl.sh notify-settings          打开 QQ 的通知设置（常驻通知权限被关闭时用）
#   ctl.sh update-check [cloud] | update-install <url> <sha256> | reboot
#   ctl.sh purge                    清掉 QQ 目录里属于模块的东西（卸载模块前用）
#
# 输出是 key=value 行，任意文本走 base64。参数都由界面生成，这里仍逐一校验。
MODDIR=${0%/*}
case $MODDIR in /*) ;; *) MODDIR=$(cd "$MODDIR" && pwd) ;; esac

# Android 11 起每个应用有自己的挂载命名空间，管理器给的 root shell 可能沿用它：那里看不到 QQ 的数据目录。
if [ -z "$SATORI_CTL_NS" ] && [ "$(readlink /proc/self/ns/mnt)" != "$(readlink /proc/1/ns/mnt 2>/dev/null)" ]; then
    export SATORI_CTL_NS=1
    for n in /system/bin/nsenter /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox; do
        [ -x "$n" ] || continue
        case $n in */nsenter) exec "$n" -t 1 -m -- /system/bin/sh "$0" "$@" ;; *) exec "$n" nsenter -t 1 -m -- /system/bin/sh "$0" "$@" ;; esac
    done
fi

ID=satori_qq
PKG=com.tencent.mobileqq
M=/data/adb/modules/$ID
U=/data/adb/modules_update/$ID
DATA=/data/user/0/$PKG
# 宿主私有目录里的落盘根，不带模块名（见 src/com/satori/qq/Paths.java）。
STATE_DIR=$DATA/files/.svc
FLAG=$STATE_DIR/enabled
G=/data/adb/satori-qq
CONF=$M/config.json

b64() { base64 -w 0 2>/dev/null || base64; }
# here-string 版本：只启动一个 base64 进程（管道写法还要多一个子 shell）。末尾换行也在编码内，
# 调用方都是 JSON / 行正则解析，不受影响。
b64s() { base64 -w 0 <<< "$1" 2>/dev/null || base64 <<< "$1"; }
prop() { sed -n "s/^$1=//p" "$2" 2>/dev/null | head -n 1; }

guard() {
    for p in "$G/qqguard.sh" "$MODDIR/qqguard.sh"; do
        [ -f "$p" ] && { /system/bin/sh "$p" "$@"; return; }
    done
    return 127
}

# 看守状态：直接读 /data/adb/satori-qq 下的状态文件，输出与 `qqguard.sh status --json` 相同的字段。
# 每次 probe 启动 qqguard.sh 要 200~280ms（解析脚本 + 十几个 fork），这里全是 shell 内建，约几毫秒。
guard_json() {
    local k v gm=PAUSED greason= gsince=0 gconsec=0 glr=0 glo=0
    if [ -r "$G/guard.state" ]; then
        while IFS='=' read -r k v; do
            case $k in
                MODE) [ -n "$v" ] && gm=$v ;;
                REASON) greason=$v ;;
                SINCE) gsince=$v ;;
                CONSEC_FAIL) gconsec=$v ;;
                LAST_RESTART) glr=$v ;;
                LAST_ONLINE) glo=$v ;;
            esac
        done < "$G/guard.state"
    fi
    case $gsince in ''|*[!0-9]*) gsince=0 ;; esac
    case $gconsec in ''|*[!0-9]*) gconsec=0 ;; esac
    case $glr in ''|*[!0-9]*) glr=0 ;; esac
    case $glo in ''|*[!0-9]*) glo=0 ;; esac
    # watchdog：/proc/<pid>/cmdline = sh \0 …/qqguard.sh \0 run \0
    local grunning=false gpid=0 c1= p1= a1=
    if [ -r "$G/guard.pid" ] && read -r gpid < "$G/guard.pid"; then
        case $gpid in ''|*[!0-9]*) gpid=0 ;; esac
        if [ "$gpid" -gt 1 ]; then
            { IFS= read -r -d '' c1 && IFS= read -r -d '' p1 && IFS= read -r -d '' a1; } 2>/dev/null < "/proc/$gpid/cmdline"
            if [ "${c1##*/}" = sh ] && [ "$a1" = run ]; then
                case $p1 in *qqguard.sh) grunning=true ;; esac
            fi
        fi
    fi
    local gr=0 ts _
    if [ -r "$G/guard.restarts" ]; then
        while read -r ts _; do
            case $ts in ''|*[!0-9]*) continue ;; esac
            [ "$ts" -gt $((now - 3600)) ] && gr=$((gr + 1))
        done < "$G/guard.restarts"
    fi
    local gb=${QQGUARD_BACKOFF_BASE:-60} i=0
    while [ "$i" -lt "$gconsec" ] && [ "$gb" -lt 900 ]; do gb=$((gb * 2)); i=$((i + 1)); done
    [ "$gb" -gt 900 ] && gb=900
    local qalive=false qfrozen=false
    [ -n "$pid" ] && qalive=true
    [ "$frozen" = 1 ] && qfrozen=true
    greason=${greason//\"/}; greason=${greason//\\/}
    printf '{"mode":"%s","version":2,"running":%s,"pid":%s,"since":%s,"reason":"%s","qq_alive":%s,"qq_pid":%s,"qq_frozen":%s,"online":false,"restarts_1h":%s,"consec_fail":%s,"backoff_s":%s,"last_restart":%s,"last_online":%s,"log":"%s"}' \
        "$gm" "$grunning" "$gpid" "$gsince" "$greason" "$qalive" "${pid:-0}" "$qfrozen" "$gr" "$gconsec" "$gb" "$glr" "$glo" "$G/guard.log"
}

probe() {
    now=$(date +%s)
    local k v line t h hh hp hz= port= host= en= p zy= f z m dump kl g trim cg cv cc ct cache st
    installed=0; pid=; frozen=0
    version=; version_code=; update_version=; update_code=
    if [ -d "$M" ]; then
        echo module=1
        [ -f "$M/disable" ] && echo disabled=1
        [ -f "$M/remove" ] && echo removing=1
        { [ -d "$U" ] || [ -f "$M/update" ]; } && echo update=1
        if [ -r "$M/module.prop" ]; then
            while IFS='=' read -r k v; do
                case $k in version) version=$v ;; versionCode) version_code=$v ;; esac
            done < "$M/module.prop"
        fi
        echo "version=$version"
        echo "version_code=$version_code"
        if [ -r "$U/module.prop" ]; then
            while IFS='=' read -r k v; do
                case $k in version) update_version=$v ;; versionCode) update_code=$v ;; esac
            done < "$U/module.prop"
            echo "update_version=$update_version"
            echo "update_code=$update_code"
        fi
    fi
    [ -f "$CONF" ] && echo "config=$(b64 < "$CONF")"
    [ -f "$FLAG" ] && { read -r en < "$FLAG"; echo "enabled=$en"; }
    # 有进程就说明已安装，省掉一次 pm path；没进程时才问包管理器。
    p=$(pidof "$PKG" 2>/dev/null); pid=${p%% *}
    if [ -n "$pid" ] || pm path "$PKG" >/dev/null 2>&1; then installed=1; echo installed=1; fi
    echo "pid=$pid"
    frozen=0
    if [ -n "$pid" ]; then
        # cgroup v2：0::<path> 一行给出进程 cgroup；frozen 1 在 cgroup.events；冻结时 wchan 含 freezer。
        cg=
        if [ -r "/proc/$pid/cgroup" ]; then
            while IFS= read -r line; do
                case $line in 0::*) cg=${line#0::}; break ;; esac
            done < "/proc/$pid/cgroup"
        fi
        if [ -n "$cg" ] && [ -r "/sys/fs/cgroup$cg/cgroup.events" ]; then
            while read -r k v; do
                [ "$k" = frozen ] && { [ "$v" = 1 ] && frozen=1; break; }
            done < "/sys/fs/cgroup$cg/cgroup.events"
        fi
        if [ "$frozen" = 0 ] && [ -r "/proc/$pid/wchan" ]; then
            v=; read -r v < "/proc/$pid/wchan"
            case $v in *freezer*) frozen=1 ;; esac
        fi
    fi
    [ "$frozen" = 1 ] && echo frozen=1
    # 服务的 /healthz 不要令牌。先问设置里的端口；改了端口还没重启 QQ 时，旧服务还在默认端口上。
    if [ -r "$CONF" ]; then
        while IFS= read -r line || [ -n "$line" ]; do
            case $line in
                *'"port"'*) t=${line#*\"port\"}; t=${t#*:}; t=${t#"${t%%[![:space:]]*}"}; port=${t%%[!0-9]*} ;;
            esac
            case $line in
                *'"host"'*)
                    t=${line#*\"host\"}; t=${t#*:}
                    case $t in *\"*) t=${t#*\"}; host=${t%%\"*} ;; esac ;;
            esac
        done < "$CONF"
    fi
    # 本机默认地址只探测一次。否则服务冻结时每轮会重复等待 3 秒。
    [ -n "$host" ] || host=127.0.0.1
    if [ -n "$pid" ]; then
        for hp in ${port:-3001} 3001; do
            for hh in 127.0.0.1 "$host"; do
                h=$(curl -s -m 3 --noproxy '*' "http://$hh:$hp/healthz" 2>/dev/null)
                case $h in
                    '{'*) echo "health_port=$hp"; echo "health=$h"; hz=$h; break 2 ;;
                esac
                [ "$host" = 127.0.0.1 ] && break
            done
            [ "$hp" = 3001 ] && break
        done
    fi
    # 服务在线时版本号直接取 /healthz；没服务时才回退 dumpsys（结果缓存 5 分钟，轮询不再每次执行）。
    v=; c=
    if [ -n "$hz" ]; then
        case $hz in *'"qq_version":"'*) t=${hz#*\"qq_version\":\"}; v=${t%%\"*} ;; esac
        case $hz in *'"qq_version_code":'*) t=${hz#*\"qq_version_code\":}; c=${t%%[!0-9]*} ;; esac
    fi
    if [ -z "$v" ] && [ "$installed" = 1 ]; then
        cv=; cc=; ct=0; cache="$G/pkg.cache"
        [ -r "$cache" ] && IFS='|' read -r cv cc ct < "$cache" 2>/dev/null
        case $ct in ''|*[!0-9]*) ct=0 ;; esac
        if [ -z "$cv" ] || [ $((now - ct)) -ge 300 ]; then
            dump=$(dumpsys package "$PKG" 2>/dev/null)
            cv=; cc=
            while IFS= read -r line; do
                trim=${line#"${line%%[![:space:]]*}"}
                case $trim in
                    versionCode=*) [ -z "$cc" ] && { t=${trim#versionCode=}; cc=${t%%[!0-9]*}; } ;;
                    versionName=*) [ -z "$cv" ] && cv=${trim#versionName=} ;;
                esac
                [ -n "$cv" ] && [ -n "$cc" ] && break
            done <<EOF
$dump
EOF
            if [ -n "$cv" ] && [ -n "$cc" ]; then
                mkdir -p "$G" 2>/dev/null
                printf '%s|%s|%s\n' "$cv" "$cc" "$now" > "$G/.pkg.cache.$$" 2>/dev/null &&
                    mv -f "$G/.pkg.cache.$$" "$cache" 2>/dev/null || rm -f "$G/.pkg.cache.$$" 2>/dev/null
            fi
        fi
        v=$cv; c=$cc
    fi
    [ -n "$v" ] && echo "qq_version=$v"
    [ -n "$c" ] && echo "qq_version_code=$c"
    # Zygisk Next 开机时把已加载模块写进 modules_info；模块名对不上就是根本没注入。
    for f in /data/adb/zygisksu/modules_info /data/adb/ksu/log/modules_info; do
        [ -r "$f" ] || continue
        z=missing
        while read -r m _; do
            [ "$m" = "$ID" ] && { z=loaded; break; }
        done < "$f"
        zy=$z
        [ "$zy" = loaded ] && break
    done
    [ -n "$zy" ] && echo "zygisk=$zy"
    if [ -f "$M/zygisk/arm64-v8a.so" ]; then echo so=1; else echo so=0; fi
    if [ -r "$STATE_DIR/stage" ]; then
        st=; read -r st < "$STATE_DIR/stage"
        st=${st//$'\n'/|}
        echo "stage=$st"
    fi
    # 端口没有响应时抓一小段模块日志：注入失败 / 启动异常 / 端口绑定失败一眼可分。
    if [ -z "$hz" ] && command -v logcat >/dev/null 2>&1; then
        kl=$(logcat -d -s Q.Kernel:V 2>/dev/null | tail -n 24)
        [ -n "$kl" ] && echo "kernel_log=$(b64s "$kl")"
    fi
    # 看守状态直接从状态文件拼出；不再启动 qqguard.sh（每次省 200ms 以上）。
    g=$(guard_json)
    echo "guard=$g"
    echo "now=$now"
}

# 痕迹自检：POST /v1/internal/stealth，原样打印 JSON。端口与令牌跟着 config.json 走。
stealth() {
    port=$(sed -n 's/.*"port"[[:space:]]*:[[:space:]]*\([0-9][0-9]*\).*/\1/p' "$CONF" 2>/dev/null | head -n 1)
    token=$(sed -n 's/.*"token"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "$CONF" 2>/dev/null | head -n 1)
    set -- -s -m 5 -X POST -H 'Content-Type: application/json' -d '{}'
    [ -n "$token" ] && set -- "$@" -H "Authorization: Bearer $token"
    curl "$@" "http://127.0.0.1:${port:-3001}/v1/internal/stealth" 2>/dev/null || echo "error=连不上服务"
}

# 原子写入：先写同目录的临时文件、设好属主 0:0、权限 0600 与 module.prop 的 SELinux 上下文，再改名覆盖。
# Zygisk 在 QQ 启动时从模块目录读它，所以改动要重启 QQ 才生效。
write_config() {
    text=$(printf '%s' "$1" | base64 -d 2>/dev/null) || { echo "error=设置不是有效的 base64"; return 1; }
    case $text in '{'*'}') ;; *) echo "error=设置不是 JSON 对象"; return 1 ;; esac
    [ "${#text}" -lt 16000 ] || { echo "error=设置太大"; return 1; }
    umask 077
    wrote=0
    for D in "$M" "$U"; do
        [ -d "$D" ] || continue
        T=$D/.config.json.new
        printf '%s\n' "$text" > "$T" || return 1
        chown 0:0 "$T"; chmod 0600 "$T"
        ctx=$(stat -c %C "$D/module.prop" 2>/dev/null)
        [ -n "$ctx" ] && chcon "$ctx" "$T" 2>/dev/null
        mv -f "$T" "$D/config.json" || return 1
        wrote=1
    done
    [ "$wrote" = 1 ] || { echo "error=没有找到知弦模块"; return 1; }
    echo ok=1
}

# 开关文件在 QQ 的数据目录里，必须归 QQ 的 uid 所有并带上同一 SELinux 上下文，否则 QQ 读不到。
set_enabled() {
    case $1 in 0|1) ;; *) echo "error=参数须为 0 或 1"; return 2 ;; esac
    [ -d "$DATA" ] || { echo "error=没有找到 QQ 的数据目录"; return 1; }
    was=$(sed -n 's/^MODE=//p' "$G/guard.state" 2>/dev/null)
    dir=${FLAG%/*}
    umask 077
    parent=${dir%/*}
    owner=$(stat -c %u:%g "$DATA")
    ctx=$(stat -c %C "$DATA" 2>/dev/null)
    if ! { [ -n "$ctx" ] && [ -n "$owner" ] && [ -d "$parent" ] && [ ! -L "$parent" ] && [ ! -L "$dir" ] &&
        mkdir -p "$dir" && chmod 0700 "$dir" && chown -h "$owner" "$dir" &&
        { [ "$(stat -c %C "$dir")" = "$ctx" ] || chcon -h "$ctx" "$dir"; }; }; then
        echo "error=无法准备 QQ 的模块状态目录"; return 1
    fi
    tmp=$(mktemp "$dir/.enabled.XXXXXX") || { echo "error=没能创建模块开关"; return 1; }
    if ! { printf '%s' "$1" > "$tmp" && chown "$owner" "$tmp" && chcon "$ctx" "$tmp" &&
        mv -fT "$tmp" "$FLAG"; }; then
        rm -f "$tmp"
        echo "error=没能写入模块开关"; return 1
    fi
    # 关闭时把看守一起暂停（否则它还在拉起 QQ），并记下原来的意图；重新开启时照着恢复。
    if [ "$1" = 0 ]; then
        if [ "$was" = ARMED ]; then echo 1 > "$G/guard.resume"; guard stop >/dev/null 2>&1; else rm -f "$G/guard.resume"; fi
    elif [ -f "$G/guard.resume" ]; then
        guard start >/dev/null 2>&1 && rm -f "$G/guard.resume"
    fi
    echo ok=1
}

open_app() { monkey -p $PKG -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; }

notify_settings() {
    am start -a android.settings.APP_NOTIFICATION_SETTINGS \
        --es android.provider.extra.APP_PACKAGE "$PKG" --user 0 >/dev/null 2>&1 || true
    echo ok=1
}

# 不能直接 force-stop：看守把系统里的「强行停止」当成用户意愿，会自己转入 PAUSED。
# 所以保活中就先暂停、关 QQ、重新打开，再恢复保活。
relaunch() {
    armed=
    guard status --json 2>/dev/null | grep -q '"mode":"ARMED"' && { armed=1; guard stop >/dev/null 2>&1; }
    am force-stop $PKG
    sleep 1
    open_app
    [ -n "$armed" ] && guard start >/dev/null 2>&1
    echo ok=1
}

# ---- 更新：云端仅托管静态副本。管理页验签后才会请求安装，命令行默认仍取 GitHub。 ----
REPO=${ID%_*}-${ID#*_}
CLOUD=https://120.26.241.127/bot-updates/$REPO
GITHUB=https://github.com/araea/$REPO/releases/download

update_check() {
    if [ "$1" = cloud ]; then
        url=$CLOUD/latest/signed.json
        limit=6
    else
        url=$(prop updateJson "$M/module.prop")
        limit=20
    fi
    [ -n "$url" ] || { echo "error=模块没有声明 updateJson"; return 1; }
    body=$(curl -fsSL --proto '=https' --proto-redir '=https' --connect-timeout 5 --max-filesize 131072 -m "$limit" -- "$url" 2>/dev/null) ||
        { echo "error=无法读取更新清单"; return 1; }
    printf 'manifest=%s\n' "$(printf '%s' "$body" | b64)"
}

update_install() (
    url=$1 sum=$2
    case $url in "$GITHUB/"*) ;; *) echo "error=安装包来源不匹配"; exit 2 ;; esac
    path=${url#"$GITHUB/"}
    case "$ID" in
        satori_qq) pattern='^[0-9]+-[0-9]+[.][0-9]+[.][0-9]+/SatoriQQ-module[.]zip$' ;;
        satori_wx) pattern='^v[0-9]+[.][0-9]+[.][0-9]+/satori-wx-server-v[0-9]+[.][0-9]+[.][0-9]+[.]zip$' ;;
    esac
    case "$path$sum" in *[!a-zA-Z0-9./-]*) echo "error=安装参数无效"; exit 2 ;; esac
    printf '%s' "$path" | grep -Eq "$pattern" || { echo "error=安装包路径不匹配"; exit 2; }
    printf '%s' "$sum" | grep -Eq '^[0-9a-f]{64}$' || { echo "error=缺少校验值"; exit 2; }
    umask 077
    tmp=$(mktemp -d "/data/adb/$ID-update.XXXXXX") || { echo "error=无法创建更新目录"; exit 1; }
    trap 'rm -rf -- "$tmp"' EXIT
    trap 'exit 1' HUP INT TERM
    f=$tmp/module.zip
    verified=0
    error=下载失败
    for source in "$CLOUD" "$GITHUB"; do
        limit=30
        [ "$source" = "$CLOUD" ] || limit=300
        curl -fsSL --proto '=https' --proto-redir '=https' --connect-timeout 8 --max-filesize 16777216 \
            -m "$limit" -o "$f" -- "$source/$path" 2>/dev/null || continue
        if [ "$(sha256sum "$f" | cut -d ' ' -f 1)" = "$sum" ]; then
            verified=1
            break
        fi
        error=校验失败，安装包与清单不符
    done
    [ "$verified" = 1 ] || { echo "error=$error"; exit 1; }
    if [ -x /data/adb/ksud ]; then log=$(/data/adb/ksud module install "$f" 2>&1)
    elif [ -x /data/adb/apd ]; then log=$(/data/adb/apd module install "$f" 2>&1)
    elif command -v magisk >/dev/null 2>&1; then log=$(magisk --install-module "$f" 2>&1)
    else echo "error=没有找到 KernelSU、APatch 或 Magisk"; exit 1
    fi
    rc=$?
    [ "$rc" = 0 ] || { printf 'error=安装器报错：%s\n' "$(printf '%s' "$log" | tail -n 1)"; exit 1; }
    echo ok=1
)

# 清掉 QQ 目录里属于模块的东西：隐藏目录（开关、日志、缓存）与旧版本留下的条目。
# 升级不需要它——模块自己会在启动时清旧路径；这里给「卸载模块前」用。
purge() {
    rm -rf "$STATE_DIR"
    for p in "$DATA"/files/satori-* "$DATA"/files/qk_sso.log; do
        [ -e "$p" ] && rm -rf "$p"
    done
    echo ok=1
}

case $1 in
    probe) probe ;;
    stealth) stealth ;;
    write-config) write_config "$2" ;;
    set-enabled) set_enabled "$2" ;;
    guard) case $2 in start|stop|kill) guard "$2" >/dev/null 2>&1 && echo ok=1 || echo "error=看守没有响应" ;; *) exit 2 ;; esac ;;
    open) open_app ;;
    notify-settings) notify_settings ;;
    relaunch) relaunch ;;
    update-check) update_check "$2" ;;
    update-install) update_install "$2" "$3" ;;
    reboot) svc power reboot 2>/dev/null || reboot ;;
    purge) purge ;;
    *) echo "usage: ctl.sh probe|stealth|write-config|set-enabled|guard|open|relaunch|update-check|update-install|purge|notify-settings|reboot" >&2; exit 2 ;;
esac

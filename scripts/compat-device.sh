#!/data/data/com.termux/files/usr/bin/bash
# 在 Termux 中用同一份待发布 DEX 对照 QQ APK。仅读本地文件，单独的 ART 进程无需 root。
# 用法：./build.sh 后，scripts/compat-device.sh <qq.apk> [...]
set -euo pipefail
R=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
cd "$R"
[ "$#" -gt 0 ] || { echo "用法：scripts/compat-device.sh <qq.apk> [...]" >&2; exit 2; }
out=${SATORI_QQ_OUT:-$R/build}
dex=$out/module-dex/classes.dex
[ -s "$dex" ] || { echo "请先运行 ./build.sh" >&2; exit 1; }
android=${ANDROID_JAR:-$HOME/dev/android/platform/android-35/android.jar}
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
javac --release 17 -cp "$out/classes:$android:libs/json.jar" -d "$tmp" tests/CompatDevice.java
java -cp libs/r8.jar com.android.tools.r8.D8 --release --min-api 26 --lib "$android" \
    --classpath "$out/classes" --output "$tmp" "$tmp/com/satori/qq/qq/CompatDevice.class"
# Android 14+ 不接受可写 DEX，不改动原件的权限。
cp "$dex" "$tmp/module.dex"
chmod 400 "$tmp/module.dex" "$tmp/classes.dex"
for apk in "$@"; do
    rm -f -- "$tmp/qq.apk"
    cp -- "$apk" "$tmp/qq.apk"
    chmod 400 "$tmp/qq.apk"
    CLASSPATH="$tmp/classes.dex:$tmp/module.dex:$tmp/qq.apk" /system/bin/app_process /system/bin \
        com.satori.qq.qq.CompatDevice "${apk##*/}"
done

#!/data/data/com.termux/files/usr/bin/bash
# 知弦的构建：Java dex → Zygisk 原生模块（纯 JNI 层，无 ART hook 引擎）→ 模块包（带管理页 webroot/）。
# 版本只在 module.prop 里写一处（另有 SatoriHub.APP_VERSION，构建时核对两者一致）。
#
# 0.23.0 起不再依赖 libxposed，也不再带 ART hook 引擎：模块由 Zygisk Next 注入，全部能力走 JNI 层
# （引导用 ActivityThread.currentApplication 轮询，回包用 RegisterNatives 换 native_onSendSSOReply）。
#
# NOTE: libs/r8.jar 与 libs/json.jar 被 gitignore。首次克隆后下载一次：
#   curl -fsSL -o libs/r8.jar https://maven.google.com/com/android/tools/r8/8.9.35/r8-8.9.35.jar
#   curl -fsSL -o libs/json.jar https://repo1.maven.org/maven2/org/json/json/20250517/json-20250517.jar
set -e
SCRIPT_DIR=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
R=${SATORI_QQ_ROOT:-$SCRIPT_DIR}
VER_NAME=$(sed -n 's/^version=//p' "$R/module.prop")
CACHE_ROOT=${SATORI_CACHE_ROOT:-${XDG_CACHE_HOME:-$HOME/.cache}/araea}
# Keep dex, APK/module zips, class files and logs out of the checkout unless a caller explicitly
# supplies SATORI_QQ_OUT for a release staging directory.
OUT=${SATORI_QQ_OUT:-$CACHE_ROOT/satori-qq/$VER_NAME}
# Android SDK 的 android.jar：优先 ANDROID_JAR，其次仓库旁的 ~/dev/android，最后是旧路径。
if [ -z "${ANDROID_JAR:-}" ]; then
  for c in "$HOME/dev/android/platform/android-35/android.jar" \
           "$HOME/android/platform/android-35/android.jar" \
           "${ANDROID_HOME:-}/platforms/android-35/android.jar" \
           "/data/data/com.termux/files/home/dev/android/platform/android-35/android.jar"; do
    [ -f "$c" ] && { ANDROID_JAR=$c; break; }
  done
fi
[ -f "${ANDROID_JAR:-}" ] || { echo "找不到 android-35/android.jar，设 ANDROID_JAR 指过去" >&2; exit 1; }
R8=$R/libs/r8.jar
MODULE=$OUT/module

VER_CODE=$(sed -n 's/^versionCode=//p' $R/module.prop)
grep -q "APP_VERSION = \"$VER_NAME\"" $R/src/com/satori/qq/core/SatoriHub.java \
  || { echo "SatoriHub.APP_VERSION 与 module.prop 的 version=$VER_NAME 不一致" >&2; exit 1; }

echo "== 1. javac =="
mkdir -p "$OUT/classes"
find "$R/src" -name '*.java' -print | sort > "$OUT/sources.txt"
SOURCE_MAP="$OUT/java-sources.sha256"
NEW_SOURCE_MAP="$OUT/java-sources.sha256.new"
while IFS= read -r src; do sha256sum "$src"; done < "$OUT/sources.txt" > "$NEW_SOURCE_MAP"
SOURCE_DIGEST=$(cat "$NEW_SOURCE_MAP"; sha256sum "$ANDROID_JAR" "$R/libs/json.jar")
SOURCE_DIGEST=$(printf '%s\n' "$SOURCE_DIGEST" | sha256sum | awk '{print $1}')
STAMP="$OUT/.java-source-$SOURCE_DIGEST"
if [ ! -f "$STAMP" ]; then
  # A deleted source can leave stale classes. A digest change with the same source set is compiled
  # incrementally; the explicit full switch remains available for generated API changes.
  PREV=$(find "$OUT" -maxdepth 1 -name '.java-source-*' -print -quit)
  if [ -z "$PREV" ] || [ ! -f "$SOURCE_MAP" ] || ! cmp -s <(cut -d' ' -f3- "$SOURCE_MAP") <(cut -d' ' -f3- "$NEW_SOURCE_MAP") || [[ "${SATORI_QQ_FULL_JAVAC:-0}" == 1 ]]; then
    rm -rf "$OUT/classes"
    mkdir -p "$OUT/classes"
    javac --release 17 -classpath "$ANDROID_JAR:$R/libs/json.jar" -encoding UTF-8 \
      -Xlint:all,-deprecation,-serial,-rawtypes -d "$OUT/classes" @"$OUT/sources.txt"
    echo "   full compile $(find "$OUT/classes" -name '*.class' | wc -l) classes"
  else
    # javac resolves dependencies from the existing class directory and emits only changed source
    # units. This is the common save/build loop for platform-neutral Java logic.
    CHANGED="$OUT/java-changed.txt"
    awk 'NR==FNR { old[$3]=$1; next } old[$3] != $1 { print $3 }' "$SOURCE_MAP" "$NEW_SOURCE_MAP" > "$CHANGED"
    if [ ! -s "$CHANGED" ]; then
      echo "   javac source digest changed only for toolchain metadata"
    else
    javac --release 17 -classpath "$OUT/classes:$ANDROID_JAR:$R/libs/json.jar" -encoding UTF-8 \
      -Xlint:all,-deprecation,-serial,-rawtypes -d "$OUT/classes" @"$CHANGED"
    echo "   incremental compile $(wc -l < "$CHANGED") source units ($(find "$OUT/classes" -name '*.class' | wc -l) classes)"
    fi
  fi
  mv -f "$NEW_SOURCE_MAP" "$SOURCE_MAP"
  rm -f "$OUT"/.java-source-*
  : > "$STAMP"
else
  echo "   javac cache hit ($(find "$OUT/classes" -name '*.class' | wc -l) classes)"
  mv -f "$NEW_SOURCE_MAP" "$SOURCE_MAP"
fi
ANDROID_JAR=$ANDROID_JAR python3 "$R/scripts/api-check.py" "$OUT/classes"

echo "== 2. d8 -> dex =="
find "$OUT/classes" -name '*.class' -print | sort > "$OUT/module-classlist.txt"
DEX_INPUT=$(while IFS= read -r class; do sha256sum "$class"; done < "$OUT/module-classlist.txt" | sha256sum | awk '{print $1}')
if [ ! -f "$OUT/module-dex/classes.dex" ] || [ ! -f "$OUT/.dex-input-$DEX_INPUT" ]; then
  rm -rf "$OUT/module-dex" && mkdir -p "$OUT/module-dex"
  java -cp "$R8" com.android.tools.r8.D8 --release --min-api 26 \
    --lib "$ANDROID_JAR" --output "$OUT/module-dex" @"$OUT/module-classlist.txt"
  rm -f "$OUT"/.dex-input-*
  : > "$OUT/.dex-input-$DEX_INPUT"
else
  echo "   d8 cache hit"
fi
echo "   module dex: $(ls -la $OUT/module-dex/classes.dex | awk '{print $5}') bytes"

echo "== 2c. libsatori.so（纯 JNI 层，无第三方依赖） =="
# dex 内嵌进 .so 的 rodata：注入后进程已在应用沙箱里，读不了 /data/adb/modules 下的文件。
cat > "$OUT/dex_blob.S" <<EOF
	.section .rodata
	.global satori_dex_start
satori_dex_start:
	.incbin "$OUT/module-dex/classes.dex"
	.global satori_dex_end
satori_dex_end:
EOF
NATIVE_INPUT=$(sha256sum "$R/native/satori.cpp" "$R/native/zygisk.hpp" "$OUT/module-dex/classes.dex" | sha256sum | awk '{print $1}')
if [ ! -f "$OUT/libsatori.so" ] || [ ! -f "$OUT/.native-input-$NATIVE_INPUT" ]; then
  clang++ -c -o "$OUT/dex_blob.o" "$OUT/dex_blob.S"
  clang++ -shared -fPIC -std=c++20 -O2 -fno-exceptions -fno-rtti -fno-threadsafe-statics -nostdinc++ -nostdlib++ \
    -I "$R/native" \
    -o "$OUT/libsatori.so" "$R/native/satori.cpp" "$OUT/dex_blob.o" \
    -Wl,--no-undefined,-z,relro,-z,now,-z,max-page-size=16384 -llog -ldl -lm
  rm -f "$OUT"/.native-input-*
  : > "$OUT/.native-input-$NATIVE_INPUT"
else
  echo "   native link cache hit"
fi
# 模块运行在 Android 宿主进程，不依赖 Termux 的库目录。
patchelf --remove-rpath "$OUT/libsatori.so"
python3 "$R/scripts/check-native.py" "$OUT/libsatori.so"

echo "== 2d. 管理页静态文件 =="
if [ -x "$R/scripts/build-webui.sh" ] && command -v esbuild >/dev/null 2>&1; then
  "$R/scripts/build-webui.sh"
else
  echo "   esbuild 不可用，沿用现有 webroot/"
fi

echo "== 3. 模块包 =="
rm -rf $MODULE && mkdir -p $MODULE/zygisk
cp $OUT/libsatori.so $MODULE/zygisk/arm64-v8a.so
cp $R/module.prop $R/customize.sh $R/ctl.sh $MODULE/
# 模块没有系统覆盖文件。
touch "$MODULE/skip_mount"
# 模块管理页：KernelSU / APatch 在模块列表里直接打开 webroot/index.html。
cp -r $R/webroot $MODULE/webroot
# 标准 Zygisk 应用模块从 zygisk/<ABI>.so 注册，不使用 ZN 原生服务的 zn_modules.txt。

# 常驻看守：模块自带的 service.sh 在 KernelSU late_start 阶段恢复 qqguard。
# 状态与日志放 /data/adb/satori-qq（模块之外），升级模块不会把 ARMED/PAUSED 冲掉。
cp $R/scripts/qqguard.sh $MODULE/qqguard.sh
chmod 0755 $MODULE/qqguard.sh
cat > $MODULE/service.sh <<'EOF'
#!/system/bin/sh
# KernelSU / ReSukiSU service：开机恢复 qqguard 状态（独立 watchdog，root 运行）。
MODDIR=${0%/*}
DIR=/data/adb/satori-qq
GUARD=$DIR/qqguard.sh
umask 077
mkdir -p "$DIR" || exit 1
TMP=$(mktemp "$DIR/.guard-XXXXXX") || exit 1
if ! cp "$MODDIR/qqguard.sh" "$TMP" || ! chmod 0700 "$TMP" || ! mv -f "$TMP" "$GUARD"; then
    rm -f "$TMP"
    exit 1
fi
/system/bin/sh "$GUARD" boot </dev/null >/dev/null 2>&1 &
EOF
cat > $MODULE/action.sh <<'EOF'
#!/system/bin/sh
# KernelSU 模块管理页的「操作」按钮：切换 Guard ON/OFF。
GUARD=/data/adb/satori-qq/qqguard.sh
[ -x "$GUARD" ] || GUARD="${0%/*}/qqguard.sh"
"$GUARD" toggle
EOF
cat > $MODULE/uninstall.sh <<'EOF'
#!/system/bin/sh
# 卸载模块时先暂停 watchdog，别留下一个还在动 QQ 的看守；再把 QQ 目录里属于模块的
# 东西清掉（files/.svc 与旧条目）。卸载之后模块就没有机会自己清了，这是最后一次。
[ -x /data/adb/satori-qq/qqguard.sh ] && /data/adb/satori-qq/qqguard.sh stop
MODDIR=${0%/*}
case $MODDIR in /*) ;; *) MODDIR=$(cd "$MODDIR" && pwd) ;; esac
[ -f "$MODDIR/ctl.sh" ] && /system/bin/sh "$MODDIR/ctl.sh" purge >/dev/null 2>&1
exit 0
EOF
chmod 0755 $MODULE/service.sh $MODULE/action.sh $MODULE/uninstall.sh $MODULE/ctl.sh

rm -f "$OUT/SatoriQQ-module.zip"
# 刷机包要求 module.prop 在 zip 根目录（Magisk / KernelSU 都按根目录读）。
( cd "$MODULE" && zip -X -qr "$OUT/SatoriQQ-module.zip" . )
echo "   module zip: $(ls -la $OUT/SatoriQQ-module.zip | awk '{print $5}') bytes"

# 每次构建顺带在共享存储下载目录留一份当前版本并清理旧版本（发布时也会再刷一次），
# 方便直接分享；不在 Android / 没存储权限时只提示，不让构建失败。
SATORI_QQ_ZIP="$OUT/SatoriQQ-module.zip" "$R/scripts/share.sh" || true
echo "== DONE =="
ls -la $OUT/SatoriQQ-module.zip

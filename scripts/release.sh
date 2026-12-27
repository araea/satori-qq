#!/data/data/com.termux/files/usr/bin/bash
# 发布：核对版本 → 生成 update.json → 创建 GitHub release 并上传安装包。
#
# 用法：scripts/release.sh [--dry-run] [--notes FILE]
#   先 ./build.sh；默认说明取 changelogs/CHANGELOG-<版本>.md。--dry-run 只生成并核对。
#
# 上传的三个文件：SatoriQQ-module.zip、update.json（模块管理页与 root 管理器的模块列表读它）、
# CHANGELOG.md（模块列表的更新说明）。tag 为 <versionCode>-<versionName>，与历史一致。
# 发布成功后调用 scripts/publish-cloud.sh 同步阿里云更新镜像（SATORI_CLOUD_PUBLISH=0 可跳过），
# 再调用 scripts/share.sh，把当前模块包复制到共享存储下载目录并清理旧版本
#（可用 SATORI_QQ_SHARE_DIR 指定目标目录；失败只提示，不影响 GitHub 发布）。
set -euo pipefail
R=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
cd "$R"
DRY=0
NOTES=
while [ $# -gt 0 ]; do
  case $1 in
    --dry-run) DRY=1 ;;
    --notes) NOTES=${2:?缺少说明文件路径}; shift ;;
    *) echo "usage: $0 [--dry-run] [--notes FILE]" >&2; exit 2 ;;
  esac
  shift
done

NAME=$(sed -n 's/^version=//p' module.prop)
CODE=$(sed -n 's/^versionCode=//p' module.prop)
CACHE_ROOT=${SATORI_CACHE_ROOT:-${XDG_CACHE_HOME:-$HOME/.cache}/araea}
OUT=${SATORI_QQ_OUT:-$CACHE_ROOT/satori-qq/$NAME}
ZIP="$OUT/SatoriQQ-module.zip"
STAGE="$OUT/release"
TAG="$CODE-$NAME"
NOTES=${NOTES:-changelogs/CHANGELOG-$NAME.md}
[ -f "$NOTES" ] || { echo "缺少更新说明：$NOTES" >&2; exit 1; }
[ -f "$ZIP" ] || { echo "缺少 $ZIP，先跑 ./build.sh" >&2; exit 1; }

unzip -tq "$ZIP"
cmp -s module.prop <(unzip -p "$ZIP" module.prop) \
  || { echo "模块包清单与 module.prop 不一致，重新 ./build.sh" >&2; exit 1; }
entries=$(unzip -Z1 "$ZIP")
grep -Fxq 'zygisk/arm64-v8a.so' <<< "$entries" && ! grep -Fxq 'zn_modules.txt' <<< "$entries" \
  || { echo '模块包须使用标准 Zygisk 应用模块布局，重新 ./build.sh' >&2; exit 1; }
if [ "$DRY" = 0 ]; then
  [ -z "$(git status --porcelain)" ] || { echo '先提交变更，再构建和发布' >&2; exit 1; }
  TARGET=$(git rev-parse HEAD)
  REMOTE=$(git ls-remote --exit-code origin refs/heads/master | cut -f1)
  [ "$TARGET" = "$REMOTE" ] || { echo '当前提交尚未推送到 origin/master' >&2; exit 1; }
fi

mkdir -p "$STAGE"
cp "$NOTES" "$STAGE/CHANGELOG.md"
python3 scripts/release-manifest.py --repo araea/satori-qq --tag "$TAG" --notes "$NOTES" \
  --module "$ZIP" --out "$STAGE/update.json"

if [ "$DRY" = 1 ]; then echo "dry-run：不创建 release（tag $TAG）"; exit 0; fi
gh release create "$TAG" "$ZIP" "$STAGE/update.json" "$STAGE/CHANGELOG.md" \
  --repo araea/satori-qq --target "$TARGET" --latest --title "知弦 $NAME" --notes-file "$NOTES"
echo "已发布 $TAG"
# 同步阿里云静态更新镜像；失败只提示，GitHub 发布仍然有效，可稍后单独重跑。
if [ "${SATORI_CLOUD_PUBLISH:-1}" != 0 ]; then
  echo '== 同步阿里云更新镜像 =='
  scripts/publish-cloud.sh || echo '警告：阿里云镜像同步失败，可稍后重跑 scripts/publish-cloud.sh' >&2
fi
# 发布成功后顺手刷新共享存储下载目录里的副本并清理旧版本（best-effort，不影响已完成的发布）。
SATORI_QQ_ZIP="$ZIP" scripts/share.sh || true

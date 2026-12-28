#!/data/data/com.termux/files/usr/bin/bash
# 把当前版本同步到阿里云静态更新镜像（bot-updates/satori-qq）。
# 目录布局与线上一致：<tag>/{SatoriQQ-module.zip,CHANGELOG.md,update.json,signed.json,SHA256SUMS}，
# 发布完成后原子切换 latest 软链。管理页先验签 signed.json，再校验 zip 的 SHA-256；GitHub 仍作回退。
#
# 用法：scripts/publish-cloud.sh [--dry-run]
# 依赖：已构建的 SatoriQQ-module.zip（./build.sh 或 scripts/release.sh 之后），
#      更新签名私钥（默认 ~/.config/acumen/satori-update-rsa.pem，可用 SATORI_UPDATE_KEY 指定），
#      可通过 SATORI_CLOUD_HOST 指定 ssh 目标（默认 bot）。
set -euo pipefail
R=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
cd "$R"
DRY=0
[ "${1:-}" = "--dry-run" ] && DRY=1
[ $# -le 1 ] || { echo "usage: $0 [--dry-run]" >&2; exit 2; }

NAME=$(sed -n 's/^version=//p' module.prop)
CODE=$(sed -n 's/^versionCode=//p' module.prop)
[ -n "$NAME" ] && [ -n "$CODE" ] || { echo '读不到 module.prop 的 version/versionCode' >&2; exit 1; }
TAG="$CODE-$NAME"
CACHE_ROOT=${SATORI_CACHE_ROOT:-${XDG_CACHE_HOME:-$HOME/.cache}/araea}
OUT=${SATORI_QQ_OUT:-$CACHE_ROOT/satori-qq/$NAME}
ZIP="$OUT/SatoriQQ-module.zip"
NOTES="changelogs/CHANGELOG-$NAME.md"
KEY=${SATORI_UPDATE_KEY:-$HOME/.config/acumen/satori-update-rsa.pem}
HOST=${SATORI_CLOUD_HOST:-bot}
REMOTE_ROOT=${SATORI_CLOUD_ROOT:-/var/www/bot-updates/satori-qq}
STAGE="$OUT/cloud/$TAG"

[ -f "$ZIP" ] || { echo "缺少 $ZIP，先运行 ./build.sh" >&2; exit 1; }
[ -f "$NOTES" ] || { echo "缺少更新说明：$NOTES" >&2; exit 1; }
[ -r "$KEY" ] || { echo "缺少签名私钥：$KEY（可用 SATORI_UPDATE_KEY 指定）" >&2; exit 1; }
cmp -s module.prop <(unzip -p "$ZIP" module.prop) \
  || { echo '模块包清单与 module.prop 不一致，重新 ./build.sh' >&2; exit 1; }

# 签名私钥必须与 WebUI 内置公钥配对，避免发布出无法验签的清单。
pub=$(openssl pkey -in "$KEY" -pubout -outform DER 2>/dev/null | base64 | tr -d '\n')
embedded=$(sed -n "s/^[[:space:]]*const UPDATE_KEY = '\\(.*\\)';$/\\1/p" webroot-src/ui.js)
[ -n "$embedded" ] && [ "$pub" = "$embedded" ] \
  || { echo '签名私钥与 webroot-src/ui.js 内置公钥不匹配，拒绝发布' >&2; exit 1; }

rm -rf "$STAGE" && mkdir -p "$STAGE"
cp "$ZIP" "$STAGE/SatoriQQ-module.zip"
cp "$NOTES" "$STAGE/CHANGELOG.md"
python3 scripts/release-manifest.py --repo araea/satori-qq --tag "$TAG" --notes "$NOTES" \
  --module "$ZIP" --out "$STAGE/update.json"

# signed.json：payload 是 update.json 原始字节的 base64，signature 是 RSA-SHA256(PKCS#1 v1.5)。
SIG="$STAGE/.signature"
openssl dgst -sha256 -sign "$KEY" -out "$SIG" "$STAGE/update.json"
openssl pkey -in "$KEY" -pubout -out "$STAGE/.public"
openssl dgst -sha256 -verify "$STAGE/.public" -signature "$SIG" "$STAGE/update.json" >/dev/null \
  || { echo '刚生成的签名校验失败' >&2; exit 1; }
python3 - "$STAGE" <<'PY'
import base64, json, pathlib, sys
stage = pathlib.Path(sys.argv[1])
payload = base64.b64encode((stage / 'update.json').read_bytes()).decode('ascii')
signature = base64.b64encode((stage / '.signature').read_bytes()).decode('ascii')
(stage / 'signed.json').write_text(
    json.dumps({'payload': payload, 'signature': signature}, ensure_ascii=False, separators=(',', ':')) + '\n',
    encoding='utf-8')
PY
rm -f "$SIG" "$STAGE/.public"
( cd "$STAGE" && sha256sum SatoriQQ-module.zip CHANGELOG.md update.json signed.json > SHA256SUMS )

echo "已准备 $TAG：$(du -sh "$STAGE" | cut -f1) · sha256 $(sha256sum "$STAGE/SatoriQQ-module.zip" | cut -d' ' -f1)"
if [ "$DRY" = 1 ]; then
  echo "dry-run：不上传（$STAGE）"
  exit 0
fi

# 传输到远端临时目录，再在远端一次性换入并切换 latest；上传中断不会留下半版。
REMOTE_STAGE=$(ssh -o BatchMode=yes -o ConnectTimeout=10 "$HOST" \
  "mkdir -p '$REMOTE_ROOT' && mktemp -d '$REMOTE_ROOT/.upload-$TAG.XXXXXX'")
trap 'ssh -o BatchMode=yes -o ConnectTimeout=10 "$HOST" "rm -rf -- $REMOTE_STAGE" >/dev/null 2>&1 || true' EXIT
scp -q -o BatchMode=yes -o ConnectTimeout=10 \
  "$STAGE/SatoriQQ-module.zip" "$STAGE/CHANGELOG.md" "$STAGE/update.json" "$STAGE/signed.json" "$STAGE/SHA256SUMS" \
  "$HOST:$REMOTE_STAGE/"
ssh -o BatchMode=yes -o ConnectTimeout=10 "$HOST" \
  "REMOTE_ROOT='$REMOTE_ROOT' REMOTE_TAG='$TAG' REMOTE_STAGE='$REMOTE_STAGE' bash -s" <<'REMOTE'
set -euo pipefail
ROOT=$REMOTE_ROOT; TAG=$REMOTE_TAG; STAGE=$REMOTE_STAGE
umask 022
exec 9>"$ROOT/.publish.lock"
flock -x 9
( cd "$STAGE" && sha256sum -c SHA256SUMS >/dev/null )
chmod -R u+rwX,go+rX,go-w "$STAGE"
chmod 755 "$STAGE"
cleanup() { if [ -n "${STAGE:-}" ]; then rm -rf -- "$STAGE"; fi; }
trap cleanup EXIT
if [ -e "$ROOT/$TAG" ]; then
  OLD=$(mktemp -d "$ROOT/.old-$TAG.XXXXXX")
  rmdir "$OLD"
  mv "$ROOT/$TAG" "$OLD"
  mv "$STAGE" "$ROOT/$TAG"
  STAGE=
  rm -rf "$OLD"
else
  mv "$STAGE" "$ROOT/$TAG"
  STAGE=
fi
ln -sfn "$TAG" "$ROOT/.latest.next.$$"
mv -Tf "$ROOT/.latest.next.$$" "$ROOT/latest"
echo "published $TAG -> $ROOT/latest"
REMOTE

echo "已上线阿里云更新镜像：https://120.26.241.127/bot-updates/satori-qq/latest/signed.json（$TAG）"

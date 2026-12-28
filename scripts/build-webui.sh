#!/data/data/com.termux/files/usr/bin/bash
# 把 webroot-src/ 的可读源码压成 webroot/ 的最终静态文件（管理页直接加载 webroot/）。
# 依赖 esbuild（Termux 上 pkg install esbuild，或设 ESBUILD 指定可执行文件）。
set -euo pipefail
R=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
SRC=$R/webroot-src
OUT=$R/webroot
ESBUILD=${ESBUILD:-$(command -v esbuild || true)}
[ -n "$ESBUILD" ] || { echo '缺少 esbuild：pkg install esbuild' >&2; exit 1; }
mkdir -p "$OUT"
cp "$SRC/index.html" "$OUT/index.html"
"$ESBUILD" "$SRC/ui.css" --minify --target=chrome89 --charset=utf8 --outfile="$OUT/ui.css" --log-level=warning
for f in ui.js app.js; do
  "$ESBUILD" "$SRC/$f" --minify --target=es2018 --charset=utf8 --legal-comments=none --outfile="$OUT/$f" --log-level=warning
done
# 清掉重构前的遗留文件。
rm -f "$OUT/kit.js" "$OUT/kit.css" "$OUT/dashboard.js" "$OUT/icons.js"
printf 'webroot: '
(cd "$OUT" && wc -c index.html ui.css ui.js app.js | tail -n 1)

#!/usr/bin/env bash
# Chrome ウェブストアへ上げる zip を作る。入れるのは下の一覧だけ。同じ内容からは同じ zip になる。
# 使い方: apps/extensions/chrome/scripts/package.sh [出力する zip]
set -euo pipefail

SRC="$(cd "$(dirname "$0")/.." && pwd)"
# 並びは zip の中の順になる
FILES=(
  fill.js
  icons/icon128.png
  icons/icon16.png
  icons/icon32.png
  icons/icon48.png
  manifest.json
  messages.js
  popup.html
  popup.js
  protocol.js
  service_worker.js
)

version="$(sed -n 's/^ *"version": *"\([0-9.]*\)".*/\1/p' "$SRC/manifest.json")"
[ -n "$version" ] || { echo "ext-package: manifest.json の version が読めない" >&2; exit 1; }
OUT="${1:-$SRC/dist/gilkaxa-chrome-$version.zip}"
mkdir -p "$(dirname "$OUT")"
OUT="$(cd "$(dirname "$OUT")" && pwd)/$(basename "$OUT")"

stage="$(mktemp -d)"
trap 'rm -rf "$stage"' EXIT
for f in "${FILES[@]}"; do
  if [ ! -f "$SRC/$f" ] || [ -L "$SRC/$f" ]; then echo "ext-package: $f が無いか、通常のファイルでない" >&2; exit 1; fi
  if grep -q -e 'PRIVATE KEY' "$SRC/$f"; then echo "ext-package: $f に秘密鍵が入っている" >&2; exit 1; fi
  mkdir -p "$stage/$(dirname "$f")"
  cp "$SRC/$f" "$stage/$f"
  chmod 644 "$stage/$f"
  TZ=UTC touch -t 202601010000 "$stage/$f"
done

rm -f "$OUT"
(cd "$stage" && TZ=UTC zip -X -D -q "$OUT" "${FILES[@]}")
echo "$OUT"
unzip -Z1 "$OUT"

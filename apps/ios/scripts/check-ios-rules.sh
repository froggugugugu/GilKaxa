#!/usr/bin/env bash
# iOS アプリのソース規約の静的検査(ARCH §9.2 / FR-002)。bash + grep のみ(macOS の BSD grep で動く)。
#   1. ハードコードした色値がない: Color(red:...) / Color(white:...) / UIColor(red:...) / #colorLiteral / 16 進の色(0xRRGGBB, "#RRGGBB")
#   2. URL の手入力欄がない: keyboardType(.URL) / textContentType(.URL) / URL を示すプレースホルダーの TextField
#      (サーバーの接続先は招待 QR だけで受け取る。FR-002)
# 使い方: apps/ios/scripts/check-ios-rules.sh [検査するディレクトリ(省略時 apps/ios)]
set -u
ROOT="${1:-$(cd "$(dirname "$0")/.." && pwd)}"
status=0
SRC=(--include='*.swift' --include='*.m' --include='*.mm' --include='*.h')

report() { # 見出し, 一致行
  if [ -n "$2" ]; then echo "check-ios-rules: NG — $1" >&2; echo "$2" >&2; status=1; fi
}

hits=$(grep -RnE "${SRC[@]}" \
  -e '(Color|UIColor|NSColor)\((red|white|hue|displayP3Red|cgColor)[:]' \
  -e '#colorLiteral' \
  -e '\.init\((red|white|hue)[:]' \
  -e '0x[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?\b' \
  -e '"#[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?"' \
  "$ROOT" 2>/dev/null | grep -v '^[^:]*:[0-9]*:[[:space:]]*//' || true)
report "ハードコードした色値(セマンティックカラーか Asset Catalog の色を使うこと):" "$hits"

hits=$(grep -RniE "${SRC[@]}" \
  -e 'keyboardType\(\.url\)' \
  -e 'textContentType\(\.URL\)' \
  -e 'TextField\([^)]*(https?://|サーバー *URL|サーバーの *URL|server *url)' \
  "$ROOT" 2>/dev/null || true)
report "URL の手入力欄(接続先は招待 QR だけで受け取ること。FR-002):" "$hits"

# 3. 端末署名を検証しない模擬サーバーを、アプリ本体(GilKaxa/)の `#if DEBUG` の外から参照しない(セキュリティスキャン L-4)。
#    `#if DEBUG` の入れ子を数え、DEBUG の外にある参照だけを拾う(コメント行は除く)
APP="$ROOT/GilKaxa"
[ -d "$APP" ] || APP="$ROOT"
hits=$(find "$APP" -name '*.swift' -print0 2>/dev/null | xargs -0 awk '
  FNR == 1 { depth = 0 }
  /^[[:space:]]*#if[[:space:]]+DEBUG([[:space:]]|$)/ { st[++depth] = 1; next }
  /^[[:space:]]*#if([[:space:]]|$)/ { st[++depth] = 0; next }
  /^[[:space:]]*#(else|elseif)([[:space:]]|$)/ { if (depth > 0 && st[depth] == 1) st[depth] = -1; next }
  /^[[:space:]]*#endif/ { if (depth > 0) depth--; next }
  /^[[:space:]]*\/\// { next }
  /LoopbackServer|LoopbackHarness|loopback:|DebugLaunch/ {
    dbg = 0; for (i = 1; i <= depth; i++) if (st[i] == 1) dbg = 1
    if (!dbg) print FILENAME ":" FNR ":" $0
  }' 2>/dev/null || true)
report "模擬サーバー(LoopbackServer)への参照が #if DEBUG の外にある(Release に入れない。L-4):" "$hits"

[ "$status" -eq 0 ] && echo "check-ios-rules: OK"
exit "$status"

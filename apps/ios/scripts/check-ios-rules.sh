#!/usr/bin/env bash
# iOS アプリのソース規約の静的検査(ARCH §9.2 / FR-002 / L-4)。bash + grep + find + POSIX awk のみ
# (macOS の BSD と Ubuntu の GNU / mawk の両方で動く。CI は ios-check を macOS、test-tools を Ubuntu で回す)。
#   1. ハードコードした色値がない: Color(red:...) / Color(white:...) / UIColor(red:...) / #colorLiteral / 16 進の色(0xRRGGBB, "#RRGGBB")
#   2. URL の手入力欄がない: keyboardType(.URL) / textContentType(.URL) / URL を示すプレースホルダーの TextField
#      (サーバーの接続先は招待 QR だけで受け取る。FR-002)
#   3. 端末署名を検証しない模擬サーバー(LoopbackServer / LoopbackHarness / AppFactory(loopback:) / DebugLaunch)を、
#      アプリ本体(GilKaxa/)の DEBUG 限定の枝の外から参照しない(L-4。判定は debug-only-refs.awk)
#   4. 署名の Team ID を pbxproj に書かない(DEVELOPMENT_TEAM = 値。手元だけの Config/Local.xcconfig に置く。T101)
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

# 3. 模擬サーバーへの参照(L-4)。awk が失敗したら検査の失敗にする(黙って OK にしない)
# 本体(GilKaxa)・自動入力拡張(AutoFill)・両方に入る共有のソース(Shared)・Mac だけのソース(Mac)を見る
APP=()
for d in "$ROOT/GilKaxa" "$ROOT/AutoFill" "$ROOT/Shared" "$ROOT/Mac"; do [ -d "$d" ] && APP+=("$d"); done
[ "${#APP[@]}" -gt 0 ] || APP=("$ROOT")
AWK_PROG="$(cd "$(dirname "$0")" && pwd)/debug-only-refs.awk"
if hits=$(find "${APP[@]}" -name '*.swift' -exec awk -f "$AWK_PROG" {} +); then
  report "模擬サーバー(LoopbackServer)への参照が #if DEBUG の外にある(Release に入れない。L-4):" "$hits"
else
  echo "check-ios-rules: NG — 検査 3 の実行に失敗した(find / awk)" >&2
  status=1
fi

# 4. pbxproj の Team ID(空の値 "" は Xcode が書くことがあるので許す)
hits=$(find "$ROOT" -name project.pbxproj -path '*.xcodeproj/*' -exec grep -nHE 'DEVELOPMENT_TEAM = [^";]+;|DEVELOPMENT_TEAM = "[^"]+";' {} + 2>/dev/null || true)
report "署名の Team ID が pbxproj にある(apps/ios/Config/Local.xcconfig に移して pbxproj から消すこと。T101):" "$hits"

[ "$status" -eq 0 ] && echo "check-ios-rules: OK"
exit "$status"

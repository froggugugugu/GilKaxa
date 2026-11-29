#!/usr/bin/env bash
# apps/ios/scripts/check-ios-rules.sh のテスト(模擬サーバーの参照の検査。L-4)。一時ディレクトリで正例・負例を作り、終了時に必ず削除する。
set -u
SCRIPT="$(cd "$(dirname "$0")/../.." && pwd)/apps/ios/scripts/check-ios-rules.sh"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
fail=0

expect() { # 名前 期待終了コード 実終了コード
  if [ "$2" -eq "$3" ]; then echo "PASS: $1"; else echo "FAIL: $1 (期待 $2, 実際 $3)"; fail=1; fi
}

run() { "$SCRIPT" "$1" >/dev/null 2>&1; echo $?; }

case_dir() { mkdir -p "$TMP/$1/GilKaxa"; printf '%b' "$2" > "$TMP/$1/GilKaxa/X.swift"; echo "$TMP/$1"; }

expect "#if DEBUG の中の LoopbackServer は成功" 0 \
  "$(run "$(case_dir ok1 '#if DEBUG\nlet s = LoopbackServer()\n#endif\n')")"
expect "入れ子の #if の中でも DEBUG なら成功" 0 \
  "$(run "$(case_dir ok2 '#if DEBUG\n#if os(iOS)\nlet x = DebugLaunch.stageFactory()\n#endif\n#endif\n')")"
expect "コメントの中の言及は成功" 0 \
  "$(run "$(case_dir ok3 '// LoopbackServer は DEBUG 専用\nlet a = 1\n')")"
expect "DEBUG の外の AppFactory(loopback:) で失敗" 1 \
  "$(run "$(case_dir ng1 'let f = AppFactory(dataDirectory: d, loopback: s)\n')")"
expect "#if DEBUG の #else 側で失敗" 1 \
  "$(run "$(case_dir ng2 '#if DEBUG\nlet a = 1\n#else\nlet h = LoopbackHarness()\n#endif\n')")"
expect "#endif の後で失敗" 1 \
  "$(run "$(case_dir ng3 '#if DEBUG\n#endif\nlet s = LoopbackServer()\n')")"
expect "実際の apps/ios は成功" 0 "$(run "$(cd "$(dirname "$SCRIPT")/.." && pwd)")"

exit "$fail"

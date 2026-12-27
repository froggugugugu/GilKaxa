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
expect "#if DEBUG || X の中は DEBUG 限定ではないので失敗" 1 \
  "$(run "$(case_dir ng4 '#if DEBUG || targetEnvironment(simulator)\nlet s = LoopbackServer()\n#endif\n')")"
expect "#if DEBUG && os(iOS) の中は成功" 0 \
  "$(run "$(case_dir ok4 '#if DEBUG && os(iOS)\nlet s = LoopbackServer()\n#endif\n')")"
expect "#if !DEBUG の中で失敗" 1 \
  "$(run "$(case_dir ng5 '#if !DEBUG\nlet s = LoopbackServer()\n#endif\n')")"
expect "DEBUG の #else の中の入れ子の #if DEBUG でも失敗" 1 \
  "$(run "$(case_dir ng6 '#if DEBUG\n#else\n#if DEBUG\nlet s = LoopbackServer()\n#endif\n#endif\n')")"
expect "DEBUG の #elseif 側で失敗" 1 \
  "$(run "$(case_dir ng7 '#if DEBUG\nlet a = 1\n#elseif os(iOS)\nlet s = LoopbackServer()\n#endif\n')")"
expect "#elseif DEBUG の中は成功" 0 \
  "$(run "$(case_dir ok5 '#if os(macOS)\nlet a = 1\n#elseif DEBUG\nlet s = LoopbackServer()\n#endif\n')")"
expect "ブロックコメントと行末コメントの中の言及は成功" 0 \
  "$(run "$(case_dir ok6 '/* LoopbackServer は\n   DebugLaunch から作る */\nlet a = 1 // LoopbackServer\n')")"
# 1 つ目のファイルが #if DEBUG を閉じ忘れても、2 つ目のファイルの状態は初期化される
mkdir -p "$TMP/ng8/GilKaxa"
printf '#if DEBUG\nlet a = 1\n' > "$TMP/ng8/GilKaxa/A.swift"
printf 'let s = LoopbackServer()\n' > "$TMP/ng8/GilKaxa/B.swift"
expect "ファイルごとに #if の状態を初期化して失敗" 1 "$(run "$TMP/ng8")"
# 自動入力拡張(AutoFill)のソースも同じ検査を受ける(T104)
mkdir -p "$TMP/ng11/GilKaxa" "$TMP/ng11/AutoFill"
printf 'let a = 1\n' > "$TMP/ng11/GilKaxa/A.swift"
printf 'let s = LoopbackServer()\n' > "$TMP/ng11/AutoFill/B.swift"
expect "拡張のソースの #if DEBUG の外の参照も失敗" 1 "$(run "$TMP/ng11")"
mkdir -p "$TMP/ng12/GilKaxa" "$TMP/ng12/AutoFill"
printf 'let a = 1\n' > "$TMP/ng12/GilKaxa/A.swift"
printf 'let c = Color(red: 1, green: 0, blue: 0)\n' > "$TMP/ng12/AutoFill/B.swift"
expect "拡張のソースのハードコード色も失敗" 1 "$(run "$TMP/ng12")"
mkdir -p "$TMP/ng13/GilKaxa" "$TMP/ng13/Shared"
printf 'let a = 1\n' > "$TMP/ng13/GilKaxa/A.swift"
printf 'let s = LoopbackServer()\n' > "$TMP/ng13/Shared/B.swift"
expect "共有のソースの #if DEBUG の外の参照も失敗" 1 "$(run "$TMP/ng13")"
# awk が動かないときは OK にしない(フェイルクローズ)
mkdir -p "$TMP/bin"; printf '#!/bin/sh\nexit 2\n' > "$TMP/bin/awk"; chmod +x "$TMP/bin/awk"
expect "awk が失敗したら検査も失敗" 1 "$(PATH="$TMP/bin:$PATH" run "$(case_dir ok7 'let a = 1\n')")"
# 4. pbxproj の Team ID(T101)
pbx_dir() { mkdir -p "$TMP/$1/GilKaxa" "$TMP/$1/App.xcodeproj"; printf '%b' "$2" > "$TMP/$1/App.xcodeproj/project.pbxproj"; echo "$TMP/$1"; }
expect "pbxproj に Team ID があれば失敗" 1 \
  "$(run "$(pbx_dir ng9 '\t\t\t\tDEVELOPMENT_TEAM = AB12CD34EF;\n')")"
expect "引用符付きの Team ID でも失敗" 1 \
  "$(run "$(pbx_dir ng10 '\t\t\t\tDEVELOPMENT_TEAM = "AB12CD34EF";\n')")"
expect "空の Team ID は成功" 0 \
  "$(run "$(pbx_dir ok8 '\t\t\t\tDEVELOPMENT_TEAM = "";\nCODE_SIGN_STYLE = Automatic;\n')")"
expect "実際の apps/ios は成功" 0 "$(run "$(cd "$(dirname "$SCRIPT")/.." && pwd)")"

exit "$fail"

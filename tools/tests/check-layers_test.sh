#!/usr/bin/env bash
# tools/check-layers.sh のテスト。一時ディレクトリで正例・負例を作り、終了時に必ず削除する。
set -u
SCRIPT="$(cd "$(dirname "$0")/.." && pwd)/check-layers.sh"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
fail=0

expect() { # 名前 期待終了コード 実終了コード
  if [ "$2" -eq "$3" ]; then echo "PASS: $1"; else echo "FAIL: $1 (期待 $2, 実際 $3)"; fail=1; fi
}

run() { "$SCRIPT" "$1" >/dev/null 2>&1; echo $?; }

# 正例1: apps/ が無い空のリポジトリ
mkdir -p "$TMP/empty"
expect "空のリポジトリで成功" 0 "$(run "$TMP/empty")"

# 正例2: 違反のない apps/
mkdir -p "$TMP/ok/apps/ios"
printf 'import SwiftUI\nimport GilKaxaApp\n' > "$TMP/ok/apps/ios/View.swift"
expect "違反のない apps で成功" 0 "$(run "$TMP/ok")"

# 負例1: Swift の sodium import
mkdir -p "$TMP/ng1/apps/ios"
printf 'import Clibsodium\n' > "$TMP/ng1/apps/ios/Tmp.swift"
expect "Swift の sodium import で失敗" 1 "$(run "$TMP/ng1")"

# 負例2: Kotlin の shared.crypto import
mkdir -p "$TMP/ng2/apps/android"
printf 'package x\nimport com.gilkaxa.shared.crypto.Aead\n' > "$TMP/ng2/apps/android/Tmp.kt"
expect "Kotlin の shared.crypto import で失敗" 1 "$(run "$TMP/ng2")"

# 負例3: @testable import
mkdir -p "$TMP/ng3/apps/ios"
printf '@testable import sodium\n' > "$TMP/ng3/apps/ios/T.swift"
expect "@testable import sodium で失敗" 1 "$(run "$TMP/ng3")"

exit "$fail"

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

# 負例2b: 実際のパッケージ名 gkx.crypto(shared/crypto の package)
mkdir -p "$TMP/ng2b/apps/android"
printf 'package x\nimport gkx.crypto.Aead\n' > "$TMP/ng2b/apps/android/Tmp.kt"
expect "Kotlin の gkx.crypto import で失敗" 1 "$(run "$TMP/ng2b")"

# 正例3: gkx.crypto を import 以外(コメント・文字列)で含んでも失敗しない
mkdir -p "$TMP/ok2/apps/android"
printf 'package x\n// gkx.crypto には触らない\nimport gkx.app.Facade\n' > "$TMP/ok2/apps/android/Ok.kt"
expect "gkx.app の import は成功" 0 "$(run "$TMP/ok2")"

# 負例3: @testable import
mkdir -p "$TMP/ng3/apps/ios"
printf '@testable import sodium\n' > "$TMP/ng3/apps/ios/T.swift"
expect "@testable import sodium で失敗" 1 "$(run "$TMP/ng3")"

# Go 依存方向(Docker が無ければ飛ばす)。server/ を一時ディレクトリへ複製し、service から ops を import させる。
REPO="$(cd "$(dirname "$SCRIPT")/.." && pwd)"
if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1 && [ -f "$REPO/server/go.mod" ]; then
  mkdir -p "$TMP/go/server"
  cp -R "$REPO/server/." "$TMP/go/server/"
  expect "Go: 違反のない server で成功" 0 "$(run "$TMP/go")"
  printf 'package service\n\nimport _ "gilkaxa/server/internal/ops"\n' > "$TMP/go/server/internal/service/zz_neg.go"
  expect "Go: service -> ops で失敗" 1 "$(run "$TMP/go")"
else
  echo "SKIP: Go 依存方向のテスト(Docker なし)"
fi

# Docker が使えないとき: 通常は警告で成功、CI=true なら失敗(黙って緑にしない)。
# docker を含まない最小の PATH(dirname と grep だけ)を作って実行する。
mkdir -p "$TMP/nodocker/server" "$TMP/minbin"
: > "$TMP/nodocker/server/go.mod"
for c in dirname grep; do ln -s "$(command -v "$c")" "$TMP/minbin/$c"; done
BASH_BIN="$(command -v bash)"
expect "Docker なし: 通常は警告で成功" 0 "$(env -i PATH="$TMP/minbin" CI= "$BASH_BIN" "$SCRIPT" "$TMP/nodocker" >/dev/null 2>&1; echo $?)"
expect "Docker なし: CI=true なら失敗" 1 "$(env -i PATH="$TMP/minbin" CI=true "$BASH_BIN" "$SCRIPT" "$TMP/nodocker" >/dev/null 2>&1; echo $?)"

exit "$fail"

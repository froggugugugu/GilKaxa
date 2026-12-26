#!/usr/bin/env bash
# tools/check-keychain.sh のテスト。一時ディレクトリで正例・負例を作り、終了時に必ず削除する。
set -u
SCRIPT="$(cd "$(dirname "$0")/.." && pwd)/check-keychain.sh"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
fail=0

expect() { # 名前 期待終了コード 実終了コード
  if [ "$2" -eq "$3" ]; then echo "PASS: $1"; else echo "FAIL: $1 (期待 $2, 実際 $3)"; fail=1; fi
}

run() { "$SCRIPT" "$1" >/dev/null 2>&1; echo $?; }

case_file() { # ケース名 相対パス 中身
  mkdir -p "$TMP/$1/$(dirname "$2")"; printf '%b' "$3" > "$TMP/$1/$2"; echo "$TMP/$1"
}

expect "指定のある Swift は成功" 0 \
  "$(run "$(case_file ok1 apps/ios/Shared/K.swift 'let q = [kSecUseDataProtectionKeychain as String: true]\nSecItemAdd(q as CFDictionary, nil)\n')")"
expect "指定のある Kotlin は成功" 0 \
  "$(run "$(case_file ok2 shared/app/src/appleMain/kotlin/K.kt 'CFDictionaryAddValue(q, kSecUseDataProtectionKeychain, kCFBooleanTrue)\nSecItemCopyMatching(q, null)\n')")"
expect "SecItem を呼ばないファイルは成功" 0 \
  "$(run "$(case_file ok3 apps/ios/GilKaxa/A.swift 'import Security\nlet k = SecKeyCreateRandomKey(a, nil)\n')")"
expect "コメントの中の言及だけなら成功" 0 \
  "$(run "$(case_file ok4 apps/ios/GilKaxa/A.swift '// SecItemCopyMatching(q, nil) を直接呼ぶのと同じ\nlet a = 1\n')")"
expect "build の下は対象外" 0 \
  "$(run "$(case_file ok5 shared/app/build/gen/K.kt 'SecItemDelete(q)\n')")"
expect "指定の無い Swift で失敗" 1 \
  "$(run "$(case_file ng1 apps/ios/Shared/K.swift 'SecItemAdd(q as CFDictionary, nil)\n')")"
expect "指定の無い Kotlin で失敗" 1 \
  "$(run "$(case_file ng2 shared/app/src/appleMain/kotlin/K.kt 'val s = SecItemCopyMatching(q, null)\n')")"
expect "SecItemDelete だけでも失敗" 1 \
  "$(run "$(case_file ng3 apps/ios/Mac/K.swift 'SecItemDelete(q as CFDictionary)\n')")"
expect "SecItemUpdate だけでも失敗" 1 \
  "$(run "$(case_file ng4 apps/ios/Mac/K.swift 'SecItemUpdate(q as CFDictionary, a as CFDictionary)\n')")"
expect "指定がコメントの中だけなら失敗" 1 \
  "$(run "$(case_file ng5 apps/ios/Shared/K.swift '// kSecUseDataProtectionKeychain を付けること\nSecItemAdd(q as CFDictionary, nil)\n')")"
expect "テストのソースも対象(失敗)" 1 \
  "$(run "$(case_file ng6 apps/ios/Tests/T.swift 'XCTAssertEqual(SecItemCopyMatching(q as CFDictionary, &out), errSecSuccess)\n')")"
expect "検査対象のディレクトリが無ければ失敗" 1 "$(mkdir -p "$TMP/empty"; run "$TMP/empty")"

exit "$fail"

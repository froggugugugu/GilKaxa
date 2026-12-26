#!/usr/bin/env bash
# Keychain の検査(ADR-022 (a))。SecItem の API(SecItemAdd / SecItemCopyMatching / SecItemUpdate / SecItemDelete)を呼ぶ
# ファイルは、data protection keychain の指定(kSecUseDataProtectionKeychain)を持つこと。
# macOS は指定が無いと利用者のログイン Keychain(file-based keychain)を使う。iOS はこの指定を無視する。
# 判定はファイル単位(問い合わせの辞書は関数をまたいで組み立てられるので、呼び出しごとには追わない)。行コメントの中の言及は数えない。
# bash + grep + find のみ(macOS の BSD と Ubuntu の GNU の両方で動く)。
# 使い方: tools/check-keychain.sh [リポジトリのルート(省略時はこのスクリプトの 1 つ上)]
set -u
ROOT="${1:-$(cd "$(dirname "$0")/.." && pwd)}"
status=0
count=0
DIRS=()
for d in "$ROOT/apps" "$ROOT/shared"; do [ -d "$d" ] && DIRS+=("$d"); done
[ "${#DIRS[@]}" -gt 0 ] || { echo "check-keychain: NG — 検査対象(apps/ shared/)が無い: $ROOT" >&2; exit 1; }

while IFS= read -r f; do
  code=$(grep -vE '^[[:space:]]*(//|\*|/\*)' "$f" || true)
  printf '%s\n' "$code" | grep -qE 'SecItem(Add|CopyMatching|Update|Delete)[[:space:]]*\(' || continue
  count=$((count + 1))
  if ! printf '%s\n' "$code" | grep -q 'kSecUseDataProtectionKeychain'; then
    echo "check-keychain: NG — SecItem を呼ぶのに kSecUseDataProtectionKeychain の指定が無い(ADR-022): ${f#"$ROOT"/}" >&2
    status=1
  fi
done < <(find "${DIRS[@]}" \( -name build -o -name .build -o -name DerivedData -o -name native \) -prune -o \
  -type f \( -name '*.swift' -o -name '*.kt' -o -name '*.m' -o -name '*.mm' \) -print | sort)

[ "$status" -eq 0 ] && echo "check-keychain: OK ($count files)"
exit "$status"

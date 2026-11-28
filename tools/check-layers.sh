#!/usr/bin/env bash
# 依存方向の静的検査(ARCH §3.2 / §3.3)。導入不要(bash + grep のみ。macOS の BSD grep で動く)。
# 現在の検査:
#   1. apps/** のソースに sodium / shared.crypto を含む import がないこと(UI から暗号へ直接依存しない)
# 未実装(別タスクで追加): Gradle checkLayers、Go の go list / depguard、サーバーの暗号依存検査。
# 使い方: tools/check-layers.sh [リポジトリルート]   (省略時はこのスクリプトの親の親)
set -u

ROOT="${1:-$(cd "$(dirname "$0")/.." && pwd)}"
APPS="$ROOT/apps"
status=0

if [ -d "$APPS" ]; then
  # import / @testable import / use / require を含む行で、sodium または shared.crypto(shared/crypto)を参照するもの
  hits=$(grep -RniE --include='*.kt' --include='*.kts' --include='*.java' --include='*.swift' \
    --include='*.m' --include='*.mm' --include='*.h' --include='*.ts' --include='*.tsx' \
    --include='*.js' --include='*.jsx' \
    -e '^[[:space:]]*(@testable[[:space:]]+)?(import|use|require)\b.*(sodium|shared[./]crypto)' \
    "$APPS" 2>/dev/null || true)
  if [ -n "$hits" ]; then
    echo "check-layers: NG — apps/** から暗号コアへの直接 import があります(L4 を経由すること。ARCH §3.2):" >&2
    echo "$hits" >&2
    status=1
  fi
fi

if [ "$status" -eq 0 ]; then
  echo "check-layers: OK"
fi
exit "$status"

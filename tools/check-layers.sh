#!/usr/bin/env bash
# 依存方向の静的検査(ARCH §3.2 / §3.3)。導入不要(bash + grep のみ。macOS の BSD grep で動く)。
# 現在の検査:
#   1. apps/** のソースに sodium / shared.crypto / gkx.crypto を含む import がないこと(UI から暗号へ直接依存しない)
#   2. server/ の Go 依存方向(ARCH §3.1 の表)。Docker の golang イメージで go list -deps を実行する。
#        store   は api / service / ops / auth を import しない
#        service は api / ops / auth を import しない
#        auth    は api / service / ops を import しない
#        ops     は api / service / auth を import しない
#        api     は ops を import しない
#      対象外: api → store は「型(構造体・定数・エラーの判定)の参照に限り可、クエリ呼び出しは不可」(ARCH §3.2)。
#      型の参照とクエリ呼び出しは import 文からは区別できないため、この検査では見ない(レビューで確認する)。
#      Docker が無い環境では警告を出して 2 を飛ばす。ただし CI=true のときは失敗にする(黙って緑にしない)。
# 未実装(別タスクで追加): サーバーの暗号依存検査。Kotlin(shared/)側のモジュール依存はルートの build.gradle.kts の Gradle タスク checkLayers が受け持つ(このスクリプトの対象外)。
# 使い方: tools/check-layers.sh [リポジトリルート]   (省略時はこのスクリプトの親の親)
set -u

ROOT="${1:-$(cd "$(dirname "$0")/.." && pwd)}"
APPS="$ROOT/apps"
status=0

if [ -d "$APPS" ]; then
  # import / @testable import / use / require を含む行で、sodium / shared.crypto(shared/crypto)/ gkx.crypto(Kotlin の実パッケージ名)を参照するもの
  hits=$(grep -RniE --include='*.kt' --include='*.kts' --include='*.java' --include='*.swift' \
    --include='*.m' --include='*.mm' --include='*.h' --include='*.ts' --include='*.tsx' \
    --include='*.js' --include='*.jsx' \
    -e '^[[:space:]]*(@testable[[:space:]]+)?(import|use|require)\b.*(sodium|shared[./]crypto|gkx\.crypto)' \
    "$APPS" 2>/dev/null || true)
  if [ -n "$hits" ]; then
    echo "check-layers: NG — apps/** から暗号コアへの直接 import があります(L4 を経由すること。ARCH §3.2):" >&2
    echo "$hits" >&2
    status=1
  fi
fi

# --- 2. server/ の Go 依存方向 ---
GO_IMAGE="${GO_IMAGE:-golang:1.26.11-bookworm}"
SERVER="$ROOT/server"
if [ -f "$SERVER/go.mod" ]; then
  if ! command -v docker >/dev/null 2>&1 || ! docker info >/dev/null 2>&1; then
    if [ "${CI:-}" = "true" ]; then
      echo "check-layers: NG — CI=true で Docker が使えないため server/ の Go 依存方向を検査できません" >&2
      status=1
    else
      echo "check-layers: 警告 — Docker が使えないため server/ の Go 依存方向の検査を飛ばしました" >&2
    fi
  else
    # 各パッケージの「パス|直接の import 一覧」(テストファイルは含まない)。モジュールキャッシュは名前付きボリュームで再利用する。
    deps=$(docker run --rm -v "$SERVER":/src:ro -v gilkaxa-gomod:/go/pkg/mod -e GOCACHE=/tmp/gocache -e GOFLAGS=-mod=mod -w /src \
      "$GO_IMAGE" go list -deps -f '{{.ImportPath}}|{{join .Imports " "}}' ./... 2>/dev/null)
    if [ -z "$deps" ]; then
      echo "check-layers: NG — go list -deps が結果を返しませんでした(server/ がビルドできるか確認してください)" >&2
      status=1
    else
      violations=$(printf '%s\n' "$deps" | awk -F'|' '
        BEGIN {
          forbid["store"]   = " api service ops auth "
          forbid["service"] = " api ops auth "
          forbid["auth"]    = " api service ops "
          forbid["ops"]     = " api service auth "
          forbid["api"]     = " ops "
        }
        {
          n = split($1, a, "/")
          if ($1 !~ /\/internal\// ) next
          from = a[n]
          if (!(from in forbid)) next
          m = split($2, imps, " ")
          for (i = 1; i <= m; i++) {
            if (imps[i] !~ /\/internal\//) continue
            k = split(imps[i], b, "/")
            to = b[k]
            if (index(forbid[from], " " to " ") > 0) printf "  %s -> %s\n", $1, imps[i]
          }
        }')
      if [ -n "$violations" ]; then
        echo "check-layers: NG — server/ の依存方向違反(ARCH §3.1 の表):" >&2
        echo "$violations" >&2
        status=1
      fi
    fi
  fi
fi

if [ "$status" -eq 0 ]; then
  echo "check-layers: OK"
fi
exit "$status"

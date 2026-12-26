#!/usr/bin/env bash
# 依存の既知の脆弱性を osv-scanner で調べる(Gradle のロックファイルと server/go.mod)。Docker で動かす。
# 到達しない・配布物に入らない既知の指摘は osv-scanner.toml に理由と期限を付けて除外する。
# 使い方: tools/deps-scan.sh(検出があれば exit 1)
set -eu
REPO="$(cd "$(dirname "$0")/.." && pwd)"
# 版タグ + index digest(2026-11-29 に docker pull で確認)。更新するときは両方を変える。
IMAGE="${OSV_IMAGE:-ghcr.io/google/osv-scanner:v2.2.2@sha256:fd62daecbaaed24442031574540e8af6dbaf0ab0a3e28c626bec0dd235a28346}"

# Go の到達解析は make server-vet の govulncheck が担う(このイメージの Go は古く、go.mod の版を満たさない)
args=(scan source --config=/repo/osv-scanner.toml --no-call-analysis=go)
cd "$REPO"
for f in settings-gradle.lockfile shared/*/gradle.lockfile server/go.mod; do
  case "$f" in *gradle.lockfile) t=gradle.lockfile ;; *) t=go.mod ;; esac
  [ -f "$f" ] && args+=("--lockfile=$t:/repo/$f")
done
exec docker run --rm -v "$REPO":/repo:ro "$IMAGE" "${args[@]}"

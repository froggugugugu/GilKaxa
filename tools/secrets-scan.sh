#!/usr/bin/env bash
# Git の履歴にシークレットが入っていないかを gitleaks で調べる(.gitleaks.toml)。Docker で動かす。値は伏せて表示する。
# 使い方: tools/secrets-scan.sh(検出があれば exit 1)
set -eu
REPO="$(cd "$(dirname "$0")/.." && pwd)"
# 版タグ + index digest(2026-11-29 に docker pull で確認)。更新するときは両方を変える。
IMAGE="${GITLEAKS_IMAGE:-zricethezav/gitleaks:v8.21.2@sha256:0e99e8821643ea5b235718642b93bb32486af9c8162c8b8731f7cbdc951a7f46}"

exec docker run --rm -v "$REPO":/repo:ro -e GIT_CONFIG_COUNT=1 -e GIT_CONFIG_KEY_0=safe.directory -e GIT_CONFIG_VALUE_0=/repo \
  "$IMAGE" git /repo --config=/repo/.gitleaks.toml --redact --no-banner

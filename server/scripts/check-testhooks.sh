#!/bin/sh
# テスト用ビルドだけに入る「時計を進める口」(cmd/gilkaxad/testhooks_gkxtest.go)が、配布するバイナリに入っていないことを確かめる(T130)。
# 使い方(server/ を作業ディレクトリにした Go の環境で): sh scripts/check-testhooks.sh
#  1. タグなしでビルドしたバイナリに、口のパスが 1 つも無い(無ければ OK)
#  2. タグ gkxtest でビルドしたバイナリには、口のパスがある(検査そのものが効いていることの確認)
#  3. タグ gkxtest のテスト(口の動き)が通る
set -eu
marker='/v1/test/advance-clock'
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT

# Dockerfile と同じ指定(-trimpath・-s -w)でビルドする
CGO_ENABLED=0 go build -trimpath -ldflags='-s -w' -o "$out/prod" ./cmd/gilkaxad
CGO_ENABLED=0 go build -trimpath -ldflags='-s -w' -tags gkxtest -o "$out/test" ./cmd/gilkaxad

if grep -a -q -- "$marker" "$out/prod"; then
  echo "check-testhooks: NG 配布するバイナリに時計を進める口が入っている($marker)" >&2
  exit 1
fi
if ! grep -a -q -- "$marker" "$out/test"; then
  echo "check-testhooks: NG テスト用ビルドに口が見つからない(検査が効いていない)" >&2
  exit 1
fi
go test -tags gkxtest ./cmd/gilkaxad -run 'TestTestClockHook' -count=1
echo "check-testhooks: OK(配布するバイナリに口なし・テスト用ビルドに口あり)"

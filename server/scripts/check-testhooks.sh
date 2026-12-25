#!/bin/sh
# テスト用ビルドだけに入る「時計を進める口」(cmd/gilkaxad/testhooks_gkxtest.go)が、配布するバイナリに入っていないことを確かめる(T130)。
# 使い方(server/ を作業ディレクトリにした Go の環境で): sh scripts/check-testhooks.sh
#  1. タグなしでビルドしたバイナリに、口のパスが 1 つも無い(無ければ OK)
#  2. タグ gkxtest でビルドしたバイナリには、口のパスがある(検査そのものが効いていることの確認)
#  3. タグ gkxtest のテスト(口の動き。入口 run からの起動を含む)が通る
#  4. 2 つのバイナリを GILKAXA_TEST_CLOCK=1 で実際に起動する(配布する方は拒む・テスト用は口が応える)
set -eu
marker='/v1/test/advance-clock'
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT

# Dockerfile と同じ指定(-trimpath・-s -w)でビルドする。
# -buildvcs=false: go build は main パッケージに Git の情報を埋めようとして git status を呼ぶ。コンテナの利用者とチェックアウトの
# 所有者が違うと(CI のランナー)、git が「所有者が違う」と断って exit 128 になり、ビルドが落ちる。Dockerfile のビルドは .git が
# 文脈に無いので、もともと埋めていない(同じ形にそろえる)。go test / go vet は埋めないので影響を受けない
CGO_ENABLED=0 go build -buildvcs=false -trimpath -ldflags='-s -w' -o "$out/prod" ./cmd/gilkaxad
CGO_ENABLED=0 go build -buildvcs=false -trimpath -ldflags='-s -w' -tags gkxtest -o "$out/test" ./cmd/gilkaxad

if grep -a -q -- "$marker" "$out/prod"; then
  echo "check-testhooks: NG 配布するバイナリに時計を進める口が入っている($marker)" >&2
  exit 1
fi
if ! grep -a -q -- "$marker" "$out/test"; then
  echo "check-testhooks: NG テスト用ビルドに口が見つからない(検査が効いていない)" >&2
  exit 1
fi
go test -tags gkxtest ./cmd/gilkaxad -run 'TestTestClockHook' -count=1

# 4. 作ったバイナリを実際に起動する: 配布するバイナリは GILKAXA_TEST_CLOCK=1 で起動を拒み、
#    テスト用ビルドは起動して口が応える(curl が無い環境では 4 を飛ばさず失敗にする)
command -v curl >/dev/null || { echo "check-testhooks: NG curl が無い" >&2; exit 1; }
run_env() { env GILKAXA_PUBLIC_HOST=h.example GILKAXA_DATA_DIR="$1" GILKAXA_LISTEN_ADDR=127.0.0.1:18443 GILKAXA_TEST_CLOCK=1 "$2"; }
mkdir "$out/d1" "$out/d2"
if run_env "$out/d1" "$out/prod" >"$out/prod.log" 2>&1; then
  echo "check-testhooks: NG 配布するバイナリが GILKAXA_TEST_CLOCK=1 で起動した" >&2
  exit 1
fi
grep -q 'GILKAXA_TEST_CLOCK' "$out/prod.log" || { echo "check-testhooks: NG 配布するバイナリが別の理由で止まった" >&2; cat "$out/prod.log" >&2; exit 1; }
run_env "$out/d2" "$out/test" >"$out/test.log" 2>&1 &
pid=$!
trap 'kill "$pid" 2>/dev/null || true; rm -rf "$out"' EXIT
answer=''
for _ in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20; do
  answer=$(curl -sk -X POST -H 'X-GK-Proto: 2' -d '{"seconds":60}' "https://127.0.0.1:18443$marker" 2>/dev/null) && [ -n "$answer" ] && break
  sleep 0.5
done
case "$answer" in
  *'"offset_seconds":60'*) ;;
  *) echo "check-testhooks: NG テスト用ビルドを起動したが口が応えない: $answer" >&2; cat "$out/test.log" >&2; exit 1 ;;
esac
kill "$pid"; wait "$pid" 2>/dev/null || true
echo "check-testhooks: OK(配布するバイナリに口なし・起動も拒む / テスト用ビルドに口あり・起動して応える)"

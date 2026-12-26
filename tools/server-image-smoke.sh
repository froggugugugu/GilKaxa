#!/usr/bin/env bash
# サーバーのイメージの起動の煙テスト(G3。make server-image-smoke が呼ぶ)。tailscale のサイドカーは使わない。
#   1. Docker が無ければ Skip(exit 0)。CI=true のときは失敗にする
#   2. イメージのアーキテクチャが ARCH と一致することを確かめる(GKX_SMOKE_REQUIRE_NATIVE=1 ならホストとも一致を要求)
#   3. 一時ボリュームと一時ポート(127.0.0.1 の空きポートを Docker が選ぶ)で gilkaxad を起動する。
#      compose.yaml と同じ堅牢化(read_only・tmpfs・cap_drop ALL・no-new-privileges)を付ける
#   4. 起動ログの SPKI 指紋を取り、/v1/hello に HTTPS で到達できること(curl --insecure)と、
#      サーバーが実際に出す証明書から openssl で計算した指紋がログの値と一致することを確かめる
#   5. コンテナとボリュームを消し、残っていないことを確かめる
# 鍵・証明書・サーバーの秘密は gilkaxad が一時ボリュームの中で作り、ボリュームごと捨てる(ホストには出さない)。
# 起動ログには初代管理者の招待(QR)が出るが、捨てるサーバーのものなので意味を持たない。失敗時も QR の行は表示しない。
# 使い方: server-image-smoke.sh <ARCH: amd64|arm64> <イメージ>
set -euo pipefail
ARCH="${1:?ARCH(amd64|arm64)を指定してください}"
IMAGE="${2:?イメージを指定してください}"
NAME="gkx-smoke-$(od -An -N4 -tx1 /dev/urandom | tr -d ' \n')"

if ! command -v docker >/dev/null 2>&1 || ! docker info >/dev/null 2>&1; then
  if [ "${CI:-}" = "true" ]; then echo "server-image-smoke: CI なのに Docker が使えない" >&2; exit 1; fi
  echo "server-image-smoke: Docker が使えないので Skip"
  exit 0
fi

host_arch=$(docker info --format '{{.Architecture}}')
case "$host_arch" in x86_64) host_arch=amd64 ;; aarch64) host_arch=arm64 ;; esac
img_arch=$(docker image inspect --format '{{.Architecture}}' "$IMAGE")
echo "== 1/4 イメージ $IMAGE(アーキ: $img_arch / ホスト: $host_arch)"
if [ "$img_arch" != "$ARCH" ]; then echo "server-image-smoke: イメージのアーキが $ARCH ではない($img_arch)" >&2; exit 1; fi
if [ "$img_arch" != "$host_arch" ]; then
  if [ "${GKX_SMOKE_REQUIRE_NATIVE:-}" = "1" ]; then
    echo "server-image-smoke: ネイティブ実行を要求されたが、ホストが $host_arch" >&2; exit 1
  fi
  echo "   注意: ホストと異なるアーキなのでエミュレーションで動く(結果はネイティブの証拠にならない)"
fi

cleanup() {
  docker rm -f "$NAME" >/dev/null 2>&1 || true
  docker volume rm -f "$NAME" >/dev/null 2>&1 || true
}
trap cleanup EXIT

# 失敗時のログ表示。招待 QR の区画(=== から ===== まで)と gkx:// を含む行は出さない
show_logs() {
  echo "--- gilkaxad のログ(QR の区画は省略) ---" >&2
  docker logs "$NAME" 2>&1 | sed '/初回接続 QR/,/^=====/d' | grep -v 'gkx://' | tail -40 >&2 || true
}
fail() { echo "server-image-smoke: $*" >&2; show_logs; exit 1; }

echo "== 2/4 一時ボリュームと一時ポートで起動($NAME)"
docker volume create "$NAME" >/dev/null
docker run -d --platform "linux/${ARCH}" --name "$NAME" -p 127.0.0.1::8443 \
  -e GILKAXA_LISTEN_ADDR=:8443 -e GILKAXA_PUBLIC_HOST=127.0.0.1 -e GILKAXA_DATA_DIR=/data \
  -v "$NAME:/data" --read-only --tmpfs /tmp:size=64m,mode=1777 \
  --cap-drop ALL --security-opt no-new-privileges:true "$IMAGE" >/dev/null
PORT=$(docker port "$NAME" 8443/tcp | head -1 | sed 's/.*://')
[ -n "$PORT" ] || fail "公開ポートが取れない"

ready=""
for _ in $(seq 1 120); do
  if [ "$(docker inspect -f '{{.State.Running}}' "$NAME" 2>/dev/null)" != "true" ]; then fail "コンテナが停止した"; fi
  if docker logs "$NAME" 2>&1 | grep -q '待受を開始しました'; then ready=1; break; fi
  sleep 0.5
done
[ -n "$ready" ] || fail "60 秒以内に待受を開始しない"
LOG_FP=$(docker logs "$NAME" 2>&1 | sed -n 's/^SPKI 指紋 *: *\([^ ]*\)$/\1/p' | head -1)
[ -n "$LOG_FP" ] || fail "起動ログに SPKI 指紋が無い"
LOG_SID=$(docker logs "$NAME" 2>&1 | sed -n 's/^サーバー ID *: *\([0-9a-f]\{32\}\)$/\1/p' | head -1)
[ -n "$LOG_SID" ] || fail "起動ログにサーバー ID が無い"
echo "   ポート 127.0.0.1:$PORT / ログの指紋 $LOG_FP / サーバー ID $LOG_SID"

echo "== 3/4 HTTPS で /v1/hello に到達し、指紋を照合"
body=$(curl --silent --show-error --insecure --max-time 10 --fail "https://127.0.0.1:$PORT/v1/hello") \
  || fail "/v1/hello に到達できない"
echo "   /v1/hello: $body"
echo "$body" | grep -q '"proto":[0-9]' || fail "/v1/hello の応答に proto が無い"
echo "$body" | grep -q "\"server_id\":\"$LOG_SID\"" || fail "/v1/hello の server_id がログと一致しない"
TLS_FP=$(openssl s_client -connect "127.0.0.1:$PORT" -servername 127.0.0.1 </dev/null 2>/dev/null \
  | openssl x509 -pubkey -noout | openssl pkey -pubin -outform der | openssl dgst -sha256 -binary | base64)
echo "   openssl で計算した指紋 $TLS_FP"
[ "$TLS_FP" = "$LOG_FP" ] || fail "指紋が一致しない(ログ $LOG_FP / 実際 $TLS_FP)"

# 配布するイメージには、テスト用の「時計を進める口」が入っていない(T130)。
#  (a) 口のパスは 404(テスト用のビルドで口を有効にしていれば 200 か 400 を返す)
#  (b) 口を有効にする環境変数 GILKAXA_TEST_CLOCK=1 を付けると、配布するバイナリは未知の環境変数として起動を拒む
#      (テスト用のビルドだけがこの変数を知っている。付けたまま配備しても、口が開くことはない)
code=$(curl --silent --insecure --max-time 10 --output /dev/null --write-out '%{http_code}' \
  -X POST -H 'Content-Type: application/json' -d '{"seconds":1}' "https://127.0.0.1:$PORT/v1/test/advance-clock") \
  || fail "/v1/test/advance-clock に到達できない"
[ "$code" = "404" ] || fail "配布するイメージに時計を進める口がある(/v1/test/advance-clock が $code。404 のはず)"
echo "   /v1/test/advance-clock: 404"
if out=$(docker run --rm --platform "linux/${ARCH}" -e GILKAXA_TEST_CLOCK=1 \
  -e GILKAXA_LISTEN_ADDR=:8443 -e GILKAXA_PUBLIC_HOST=127.0.0.1 -e GILKAXA_DATA_DIR=/data \
  --read-only --tmpfs /data:size=16m,mode=1777 --tmpfs /tmp:size=64m,mode=1777 \
  --cap-drop ALL --security-opt no-new-privileges:true "$IMAGE" 2>&1); then
  fail "GILKAXA_TEST_CLOCK=1 を付けても起動した(配布するイメージは、この変数を知らないはず)"
fi
echo "$out" | grep -q 'GILKAXA_TEST_CLOCK' || fail "GILKAXA_TEST_CLOCK=1 での起動の失敗が、未知の環境変数によるものではない: $out"
echo "   GILKAXA_TEST_CLOCK=1: 起動を拒む(未知の環境変数)"

echo "== 4/4 後片付けの確認"
cleanup
trap - EXIT
left=$(docker ps -aq --filter "name=$NAME" | wc -l | tr -d ' ')
vols=$(docker volume ls -q --filter "name=$NAME" | wc -l | tr -d ' ')
if [ "$left" != "0" ] || [ "$vols" != "0" ]; then echo "server-image-smoke: コンテナ $left 個・ボリューム $vols 個が残った" >&2; exit 1; fi
echo "server-image-smoke: OK (${ARCH}。ホスト ${host_arch})"

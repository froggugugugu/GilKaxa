#!/usr/bin/env bash
# 実サーバー(Docker の gilkaxad)に対する XCUITest(T55。make ios-uitest-server が呼ぶ)。tailscale は使わない。
#   1. Docker が無ければ理由を出して Skip(exit 0)
#   2. サーバーのイメージを作る(make interop-test と同じ gilkaxa-server:interop)
#   3. ホストに操作口(uitest-server-control.py)を立てる。テストはここに「新しいサーバー」「停止」「起動」を頼む
#   4. xcodebuild で RealServerUITests だけを流す(操作口の URL は TEST_RUNNER_GKX_UITEST_CONTROL で渡す)
#   5. 操作口を止め、作ったコンテナ・ボリュームが残っていないことを確かめる
# 使い方: uitest-server.sh <xcodebuild の -destination> <DerivedData のパス>
#   GKX_UITEST_ONLY で流すテストを絞れる(既定 GilKaxaUITests/RealServerUITests。例 GilKaxaUITests/RealServerUITests/testOnboardingAgainstRealServer)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../../.." && pwd)"
DEST="${1:-platform=iOS Simulator,name=iPhone 17}"
DD="${2:-$ROOT/apps/ios/build/DerivedData}"
IMAGE="${GKX_INTEROP_IMAGE:-gilkaxa-server:interop}"
PY_IMAGE="python:3.13.1-slim-bookworm"

if ! command -v docker >/dev/null 2>&1 || ! docker info >/dev/null 2>&1; then
  echo "ios-uitest-server: Docker が使えないので Skip(実サーバーの XCUITest は Docker の gilkaxad が要る)"
  exit 0
fi

echo "== 1/3 サーバーのイメージを作る($IMAGE)"
docker buildx build --load -q -t "$IMAGE" "$ROOT/server" >/dev/null
docker image inspect "$PY_IMAGE" >/dev/null 2>&1 || docker pull -q "$PY_IMAGE" >/dev/null

PORT=$(python3 -c 'import socket;s=socket.socket();s.bind(("127.0.0.1",0));print(s.getsockname()[1])')
python3 "$ROOT/apps/ios/scripts/uitest-server-control.py" "$PORT" "$IMAGE" &
CTL=$!
cleanup() {
  kill "$CTL" 2>/dev/null || true
  wait "$CTL" 2>/dev/null || true
}
trap cleanup EXIT
for _ in $(seq 1 50); do nc -z 127.0.0.1 "$PORT" 2>/dev/null && break; sleep 0.2; done

echo "== 2/3 XCUITest(RealServerUITests。操作口 127.0.0.1:$PORT)"
LOG="$ROOT/apps/ios/build/ios-uitest-server.log"
mkdir -p "$(dirname "$LOG")"
set +e
TEST_RUNNER_GKX_UITEST_CONTROL="http://127.0.0.1:$PORT" xcodebuild -project "$ROOT/apps/ios/GilKaxa.xcodeproj" -scheme GilKaxa \
  -destination "$DEST" -derivedDataPath "$DD" test -only-testing:"${GKX_UITEST_ONLY:-GilKaxaUITests/RealServerUITests}" 2>&1 | tee "$LOG" \
  | grep -E "^Test Case|error:|\*\* TEST"
status=${PIPESTATUS[0]}
set -e
cleanup
trap - EXIT

echo "== 3/3 後片付けの確認"
left=$(docker ps -aq --filter name=gkx-uitest | wc -l | tr -d ' ')
vols=$(docker volume ls -q --filter name=gkx-uitest | wc -l | tr -d ' ')
if [ "$left" != "0" ] || [ "$vols" != "0" ]; then echo "ios-uitest-server: コンテナ $left 個・ボリューム $vols 個が残った"; exit 1; fi
if [ "$status" -ne 0 ]; then echo "ios-uitest-server: 失敗(ログ: $LOG)"; exit "$status"; fi
if grep -q "^Test Case.*skipped" "$LOG"; then echo "ios-uitest-server: テストが Skip された(操作口に届いていない)"; exit 1; fi
echo "ios-uitest-server: OK ($(grep -c "^Test Case.*passed" "$LOG") 件)"

#!/bin/bash
# Xcode の Run Script フェーズから呼ばれる。shared/app の XCFramework(GkxApp)を Gradle で作り、
# 今のビルド(iOS のシミュレータ / 実機 / macOS)に合うスライスを Xcode の中間ディレクトリへ置く(FRAMEWORK_SEARCH_PATHS が指す)。
# 単体でも実行できる: scripts/build-gkx-framework.sh [Debug|Release](Gradle だけ回して XCFramework を作る)。
set -euo pipefail

REPO="$(cd "$(dirname "$0")/../../.." && pwd)"
CONFIG="${CONFIGURATION:-${1:-Debug}}"
case "$CONFIG" in Release) VARIANT=Release; LOWER=release ;; *) VARIANT=Debug; LOWER=debug ;; esac

# Xcode のビルド環境変数(SDKROOT など)が Kotlin/Native の呼び出しを乱さないよう外す。
unset SDKROOT IPHONEOS_DEPLOYMENT_TARGET MACOSX_DEPLOYMENT_TARGET ARCHS
if [ -z "${JAVA_HOME:-}" ]; then
  JAVA_HOME="$(/usr/libexec/java_home -v 21 2>/dev/null || true)"; export JAVA_HOME
fi

XCF="$REPO/shared/app/build/XCFrameworks/$LOWER/GkxApp.xcframework"
# GKX_SKIP_GRADLE=1(xcodebuild のビルド設定として渡す。make は XCODE_ARGS=GKX_SKIP_GRADLE=1): すでにある XCFramework をそのまま使う。
# 共通部(shared/)をほかの人が編集している途中に、Swift だけの変更を確かめるための口。XCFramework が無ければ通常どおり作る。
if [ "${GKX_SKIP_GRADLE:-}" = "1" ] && [ -d "$XCF" ]; then
  echo "warning: GKX_SKIP_GRADLE=1 — 既存の XCFramework を使う(共通部の今の変更は入らない): $XCF"
else
  "$REPO/gradlew" -p "$REPO" -q ":shared:app:assembleGkxApp${VARIANT}XCFramework"
fi

# Xcode 以外から呼ばれたとき(PLATFORM_NAME なし)は XCFramework を作るだけ。
[ -n "${PLATFORM_NAME:-}" ] || { echo "XCFramework: $XCF"; exit 0; }

case "$PLATFORM_NAME" in
  iphonesimulator) SLICE=ios-arm64-simulator ;;
  iphoneos) SLICE=ios-arm64 ;;
  macosx) SLICE=macos-arm64 ;;
  *) echo "error: 未対応の PLATFORM_NAME: $PLATFORM_NAME" >&2; exit 1 ;;
esac
DEST="${PROJECT_TEMP_ROOT:?}/GkxAppSlice/${CONFIGURATION}-${PLATFORM_NAME}"
mkdir -p "$DEST"
rsync -a --delete "$XCF/$SLICE/GkxApp.framework/" "$DEST/GkxApp.framework/"

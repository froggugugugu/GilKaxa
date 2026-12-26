#!/usr/bin/env bash
# T5(S-1b から移設): libsodium 公式 tarball を取得 -> sha256 と minisign 署名を検証 -> ターゲット別にビルドする。
# 使い方: shared/crypto/native/build-libsodium.sh [ios-sim-arm64] [ios-arm64] [macos-arm64] [macos-arm64-static] [linux]   (引数なし = 先頭 4 つ)
# macos-arm64 は JVM のテストが JNA で読む dylib、macos-arm64-static は Kotlin/Native(macosArm64)が cinterop で取り込む .a(ADR-021)。
# 成果物: shared/crypto/native/out/<target>/{include,lib}。ダウンロード物は native/downloads、作業ツリーは native/work(いずれも .gitignore)。
# システム全体は変更しない(brew install なし)。minisign が無ければ Docker(DEBIAN_IMAGE)で一時的に実行する。
set -euo pipefail

VERSION=1.0.22
TARBALL="libsodium-${VERSION}.tar.gz"
BASE_URL="https://download.libsodium.org/libsodium/releases"
# tarball の sha256(2026-11-28 に取得し、minisign 検証済みのものを固定)
SHA256="adbdd8f16149e81ac6078a03aca6fc03b592b89ef7b5ed83841c086191be3349"
# libsodium 公式の minisign 公開鍵(https://doc.libsodium.org/installation に掲載)
MINISIGN_PUBKEY="RWQf6LRCGA9i53mlYecO4IzT51TGPpvWucNSCh1CBM0QTaLn73Y7GFO3"
# iOS 最小 OS: ARCH §2 の iOS 17 以降(Q-07)に合わせる。cinterop 側(Kotlin/Native の minos)とそろえること
IOS_MIN="${IOS_MIN:-17.0}"
# macOS の静的ライブラリ(Mac アプリ用)の最小 OS: ADR-021 の macOS 14 以降
MACOS_MIN="${MACOS_MIN:-14.0}"
# 署名検証と Linux ビルドに使うイメージ。タグは動くので digest で固定する(マルチアーキテクチャの index の digest。
# 2026-11-28 に `docker buildx imagetools inspect debian:stable-slim` で取得)。更新するときは digest ごと差し替える。
DEBIAN_IMAGE="debian:stable-slim@sha256:a64d9dbf633e2a2503afac76be521dc25d9b5765150b30d31a3914d4ae969cab"

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DL="$HERE/downloads"; WORK="$HERE/work"; OUT="$HERE/out"
mkdir -p "$DL" "$WORK" "$OUT"

# 再現性: ビルド時刻を固定し、パスをマップする
export SOURCE_DATE_EPOCH=1700000000
export ZERO_AR_DATE=1
JOBS="$(sysctl -n hw.ncpu 2>/dev/null || nproc)"

fetch_and_verify() {
  [ -f "$DL/$TARBALL" ] || curl -fsSL -o "$DL/$TARBALL" "$BASE_URL/$TARBALL"
  [ -f "$DL/$TARBALL.minisig" ] || curl -fsSL -o "$DL/$TARBALL.minisig" "$BASE_URL/$TARBALL.minisig"
  local got; got="$(shasum -a 256 "$DL/$TARBALL" | cut -d' ' -f1)"
  [ "$got" = "$SHA256" ] || { echo "sha256 不一致: $got (期待 $SHA256)" >&2; exit 1; }
  if command -v minisign >/dev/null 2>&1; then
    minisign -Vm "$DL/$TARBALL" -P "$MINISIGN_PUBKEY"
  else
    docker run --rm -v "$DL:/d:ro" "$DEBIAN_IMAGE" sh -c \
      "apt-get update -qq >/dev/null && apt-get install -y -qq minisign >/dev/null && minisign -Vm /d/$TARBALL -P $MINISIGN_PUBKEY"
  fi
  echo "[verify] sha256 と minisign 署名: OK"
}

extract() { # $1=ディレクトリ名
  rm -rf "$WORK/$1"; mkdir -p "$WORK/$1"
  tar -xzf "$DL/$TARBALL" -C "$WORK/$1" --strip-components=1
}

build_ios() { # $1=名前 $2=sdk $3=clang の -arch $4=最小 OS フラグ
  local name=$1 sdk=$2 arch=$3 minflag=$4
  extract "$name"; rm -rf "$OUT/$name"
  local sysroot; sysroot="$(xcrun --sdk "$sdk" --show-sdk-path)"
  local cc; cc="$(xcrun --sdk "$sdk" --find clang)"
  ( cd "$WORK/$name"
    ./configure --host=aarch64-apple-darwin --prefix="$OUT/$name" \
      --disable-shared --enable-static --disable-pie --disable-dependency-tracking \
      CC="$cc" CFLAGS="-O2 -arch $arch -isysroot $sysroot $minflag -fPIC -g0 -ffile-prefix-map=$WORK=." \
      LDFLAGS="-arch $arch -isysroot $sysroot $minflag" >/dev/null
    make -j"$JOBS" >/dev/null
    make install >/dev/null )
  echo "[build] $name: $(lipo -info "$OUT/$name/lib/libsodium.a" 2>&1 | tail -1)"
}

build_macos() {
  local name=macos-arm64
  extract "$name"; rm -rf "$OUT/$name"
  ( cd "$WORK/$name"
    # --disable-soname-versions: libsodium.dylib(版番号なし)を出し、JNA から固定名で読む
    ./configure --prefix="$OUT/$name" --enable-shared --disable-static --disable-soname-versions \
      --disable-dependency-tracking \
      CFLAGS="-O2 -arch arm64 -mmacosx-version-min=12.0 -g0 -ffile-prefix-map=$WORK=." \
      LDFLAGS="-arch arm64 -mmacosx-version-min=12.0" >/dev/null
    make -j"$JOBS" >/dev/null
    make install >/dev/null )
  # JAR 同梱 / 任意の場所からの読み込みに備え install_name を @rpath 相対にする
  install_name_tool -id "@rpath/libsodium.dylib" "$OUT/$name/lib/libsodium.dylib"
  echo "[build] $name: $(file "$OUT/$name/lib/libsodium.dylib" | cut -d: -f2)"
}

build_macos_static() { # Mac アプリ用の .a(ホストの clang。SDK は macosx)
  local name=macos-arm64-static
  extract "$name"; rm -rf "$OUT/$name"
  local sysroot; sysroot="$(xcrun --sdk macosx --show-sdk-path)"
  local cc; cc="$(xcrun --sdk macosx --find clang)"
  local minflag="-mmacosx-version-min=$MACOS_MIN"
  ( cd "$WORK/$name"
    ./configure --prefix="$OUT/$name" \
      --disable-shared --enable-static --disable-pie --disable-dependency-tracking \
      CC="$cc" CFLAGS="-O2 -arch arm64 -isysroot $sysroot $minflag -fPIC -g0 -ffile-prefix-map=$WORK=." \
      LDFLAGS="-arch arm64 -isysroot $sysroot $minflag" >/dev/null
    make -j"$JOBS" >/dev/null
    make install >/dev/null )
  echo "[build] $name: $(lipo -info "$OUT/$name/lib/libsodium.a" 2>&1 | tail -1)"
}

build_linux() { # CI(Linux)用 .so。Docker 上でビルドする(ホストのアーキテクチャのまま)
  local name=linux; rm -rf "$OUT/$name"; mkdir -p "$OUT/$name"
  docker run --rm -v "$DL:/d:ro" -v "$OUT/$name:/out" -e SOURCE_DATE_EPOCH "$DEBIAN_IMAGE" sh -c '
    set -e
    apt-get update -qq >/dev/null && apt-get install -y -qq build-essential >/dev/null
    mkdir /w && tar -xzf /d/'"$TARBALL"' -C /w --strip-components=1 && cd /w
    ./configure --prefix=/out --enable-shared --disable-static --disable-soname-versions --disable-dependency-tracking CFLAGS="-O2 -g0" >/dev/null
    make -j"$(nproc)" >/dev/null && make install >/dev/null'
  echo "[build] $name: $(file "$OUT/$name/lib/libsodium.so" | cut -d: -f2)"
}

fetch_and_verify
TARGETS=("$@"); [ ${#TARGETS[@]} -gt 0 ] || TARGETS=(ios-sim-arm64 ios-arm64 macos-arm64 macos-arm64-static)
for t in "${TARGETS[@]}"; do
  case "$t" in
    ios-sim-arm64) build_ios ios-sim-arm64 iphonesimulator arm64 "-mios-simulator-version-min=$IOS_MIN" ;;
    ios-arm64)     build_ios ios-arm64 iphoneos arm64 "-miphoneos-version-min=$IOS_MIN" ;;
    macos-arm64)   build_macos ;;
    macos-arm64-static) build_macos_static ;;
    linux)         build_linux ;;
    *) echo "未知のターゲット: $t" >&2; exit 2 ;;
  esac
done

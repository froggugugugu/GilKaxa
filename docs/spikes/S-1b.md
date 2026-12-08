# S-1b スパイク結果: libsodium 公式 tarball の自前ビルド + JNA(JVM)/ cinterop(iOS)(ADR-002 新方針の検証)

- 実施日: 2026-11-28 / 担当: PJM チーム開発者
- 前提: S-1(`S-1.md`、ionspin 採用案)は書き換えない。人間が「保守者が実質 1 人なので ionspin は採用しない」と決めたため、新方針(公式 tarball を minisign 検証 → 自前ビルド → JVM は JNA、iOS は cinterop 静的リンク)で同じベクタが通るかを確認した。
- 結論: **通った**。6 API + memzero / pad / scalarmult が JVM(JNA)と iOS シミュレータ(cinterop)の両方で、S-1 と同じ値になった。加えて S-1 では投入できなかった `pwhash_argon2id.c` の tv / tv2(raw バイト列のパスワード)も両方で一致した。iosArm64(実機向け)は klib のコンパイルとテスト実行ファイルのリンクまで成功(実行は未確認)。
- コード: `spikes/s1b-libsodium-direct/`(使い捨て、独立 Gradle プロジェクト。`native/build-libsodium.sh`、`src/commonMain`(expect)、`src/jvmMain`(JNA)、`src/iosMain`(cinterop)、`src/commonTest`(ベクタ))。

## 1. 合否表(6 API × {JVM(JNA), iOS シミュレータ(cinterop)})

実行: `native/build-libsodium.sh` の後 `./gradlew jvmTest iosSimulatorArm64Test iosArm64Binaries linkDebugTestIosArm64`。**各ターゲット 16 テスト、skipped 0 / failures 0 / errors 0**(`build/test-results/*/TEST-gkx.crypto.SodiumVectorTest.xml` の集計)。S-1(ionspin)は各 14 テスト。今回は tv / tv2 とパスワードのゼロ化の 2 テストが増えた。期待値は S-1 と同一で、同じ値になった。

| API | テスト(ベクタ) | 出典 | JVM(JNA) | iOS Sim(cinterop) | S-1 と同値 |
| --- | --- | --- | --- | --- | --- |
| `crypto_pwhash`(Argon2id) | `argon2id_strVerifyVectors`(`$argon2id$` 3 件 + 負例) | libsodium `test/default/pwhash_argon2id.c` tv3 の [2][4][5] | pass | pass | 同じ |
| 同上(raw バイト列のパスワード) | `argon2id_libsodiumRawVectors_tvAndTv2`(tv 8 件 + tv2 2 件 = 10 件。tv[3] は outlen=5 で失敗が期待値) | 同 `pwhash_argon2id.c` の tv / tv2 と `pwhash_argon2id.exp`(1.0.22-RELEASE)。**S-1 では String の制約で未実施** | pass | pass | 新規 |
| 同上(raw 出力) | `argon2id_rawPwhash_matchesReference`(ops2 / 64 MiB)/ `argon2id_a2Params_matchesReferenceAndTiming`(ops3 / 256 MiB) | libsodium 1.0.18 C 参照実装の値(S-1 と同じ) | pass | pass | 同じ |
| `crypto_kdf_derive_from_key` | `kdf_libsodiumVectors`(4 件)/ `kdf_gkxContexts_matchReference`(A.2 の ctx) | libsodium `kdf.c` / `kdf.exp`、C 参照実装 | pass | pass | 同じ |
| `crypto_generichash`(BLAKE2b) | RFC 7693 付録 A / BLAKE2 公式 KAT 先頭行(鍵付き・空入力)/ A.2 の形(256 ビット、鍵あり・なし) | RFC 7693、`blake2b-kat.txt`、C 参照実装 + hashlib | pass | pass | 同じ |
| `crypto_aead_xchacha20poly1305_ietf` | `xchacha_draftA31`(完全一致、復号、改ざん / AAD 違いは null、空メッセージ・空 AAD) | draft-irtf-cfrg-xchacha-03 付録 A.3.1 | pass | pass | 同じ(空入力は新規) |
| X25519(`crypto_scalarmult` / `_base`) | `x25519_rfc7748` | RFC 7748 §5.2 / §6.1 | pass | pass | 同じ |
| `crypto_box_seal` | `boxSeal_roundTrip`、`boxSeal_opensExternalEnvelope`(C 参照実装が作った封筒を `seed_keypair(00..1f)` の鍵で開く) | 往復、libsodium 1.0.18 C 参照実装 | pass | pass | 同じ |
| `crypto_sign`(Ed25519) | `ed25519_rfc8032`(TEST 1 / 2。`sign` / `open` / `detached` / `verify_detached`、改ざんで失敗) | RFC 8032 §7.1 | pass | pass | 同じ |
| 周辺 | `memzeroAndPad`(`sodium_memzero` / `sodium_pad` / `sodium_unpad`、ちょうどブロック長・不正パディングの境界)/ `passwordByteArrayCanBeZeroedAfterUse` | — | pass | pass | 同じ(境界は新規) |

- Argon2id の A.2 パラメータ(ops 3 / 256 MiB)の所要時間(参考値、M 系 Mac のホスト CPU。**iPhone 実機の値ではない**。実機は S-3):JVM(JNA)323 / 295 / 293 ms、iOS シミュレータ 338 / 330 / 327 ms。ionspin(S-1)の 334 / 311 / 311 ms、334 / 306 / 295 ms と同水準。
- 照合の弱い点は S-1 と同じ(RFC 9106 は secret / AD を含むため `crypto_pwhash` では再現不可。GKX 用途の鍵付き BLAKE2b・kdf の値は C 参照実装と hashlib の値)。tv / tv2 が通ったので、S-1 で「未実施」だった libsodium 本体のテストベクタ(raw バイト列のパスワード)は埋まった。

## 2. libsodium の版・署名検証・ビルド

| 項目 | 値 |
| --- | --- |
| libsodium の版 | **1.0.22**(GitHub の最新リリース `1.0.22-RELEASE`、prerelease でない)。ARCH §2 の「1.0.18 以降」を満たす |
| 取得元 | `https://download.libsodium.org/libsodium/releases/libsodium-1.0.22.tar.gz` と `.minisig`(`-stable` 付きの tarball は stable ブランチのスナップショットなので使わない。番号付きの正式リリース tarball を使う) |
| tarball の sha256 | `adbdd8f16149e81ac6078a03aca6fc03b592b89ef7b5ed83841c086191be3349`(minisign 検証が通ったファイルから算出して `build-libsodium.sh` に固定。以降は sha256 不一致で停止) |
| minisign 公開鍵(公式) | `RWQf6LRCGA9i53mlYecO4IzT51TGPpvWucNSCh1CBM0QTaLn73Y7GFO3`(`https://doc.libsodium.org/installation` に掲載の値。取得したページ内で一致を確認) |
| minisign の用意 | ホストに無い(`which minisign` が見つからない)ので Docker(`debian:stable-slim` の `apt-get install minisign`、`--rm` の使い捨てコンテナ。minisign 0.12)で実行。ホストに入っていればそれを使う。`brew install` はしていない |

検証コマンドと結果:

```
docker run --rm -v "$PWD/downloads:/d:ro" debian:stable-slim sh -c \
  "apt-get update -qq && apt-get install -y -qq minisign && \
   minisign -Vm /d/libsodium-1.0.22.tar.gz -P RWQf6LRCGA9i53mlYecO4IzT51TGPpvWucNSCh1CBM0QTaLn73Y7GFO3"
-> Signature and comment signature verified
   Trusted comment: timestamp:1775774745 file:libsodium-1.0.22.tar.gz hashed      (終了コード 0)
```

`native/build-libsodium.sh` が毎回 sha256 → minisign の順に検証し、失敗したら停止する(`[verify] sha256 と minisign 署名: OK`)。

ビルドフラグ(`native/build-libsodium.sh`、引数なしで `ios-sim-arm64 ios-arm64 macos-arm64`、`linux` は引数で指定):

| ターゲット | 主なフラグ | 成果物 |
| --- | --- | --- |
| iOS シミュレータ(arm64) | `./configure --host=aarch64-apple-darwin --disable-shared --enable-static --disable-pie --disable-dependency-tracking`、`CC=$(xcrun --sdk iphonesimulator --find clang)`、`CFLAGS="-O2 -arch arm64 -isysroot <iPhoneSimulator SDK> -mios-simulator-version-min=15.0 -fPIC -g0 -ffile-prefix-map=..."` | `native/out/ios-sim-arm64/lib/libsodium.a` + `include/` |
| iOS 実機(arm64) | 同上で `iphoneos` / `-miphoneos-version-min=15.0` | `native/out/ios-arm64/lib/libsodium.a`(`vtool` で platform IOS / minos 15.0 を確認) |
| JVM(macOS arm64) | `--enable-shared --disable-static --disable-soname-versions`、`-arch arm64 -mmacosx-version-min=12.0`、ビルド後に `install_name_tool -id @rpath/libsodium.dylib` | `native/out/macos-arm64/lib/libsodium.dylib`(版番号なしの固定名) |
| JVM(Linux、CI 用) | Docker `debian:stable-slim` + `build-essential` 上で `--enable-shared --disable-static --disable-soname-versions` | `native/out/linux/lib/libsodium.so`(ホストと同じアーキテクチャ。Apple Silicon では aarch64 の ELF を確認。x86_64 は CI で `docker run --platform linux/amd64` にする) |

- iOS の最小 OS は `IOS_MIN` 環境変数で変える(既定 15.0。**【仮定】** 値は未確定。ARCH / PRD の対応 OS に合わせて T5 で決める)。
- **再現性**: `SOURCE_DATE_EPOCH` と `ZERO_AR_DATE` を固定し、同じ手順を 2 回実行して 3 成果物の sha256 が一致した。`ios-sim-arm64/libsodium.a` = `adddd387...296f70`、`ios-arm64/libsodium.a` = `03b85311...269710e`、`macos-arm64/libsodium.dylib` = `5287b75a...c4d4a3`(同一マシン・同一 Xcode 26.6 での再実行。別のマシン・別の Xcode での一致は未確認)。Linux の `.so` は 1 回だけビルド(`cfe18119...12732`)で再実行は未確認。
- 所要時間: iOS 2 ターゲット + macOS で約 77 秒(`ios-sim-arm64` + `ios-arm64` + `macos-arm64`)。
- ダウンロード物と成果物は `.gitignore` で除外(`native/downloads/` `native/work/` `native/out/`)。

## 3. 実装の構成(薄い API と actual)

- `commonMain`: `expect object Sodium`(`init` / `pwhashArgon2id` / `pwhashStrVerify` / `kdfDeriveFromKey` / `genericHash` / `xchachaEncrypt`・`Decrypt` / `boxKeypair`・`boxSeedKeypair`・`boxSeal`・`boxSealOpen` / `scalarmult`・`scalarmultBase` / `signSeedKeypair`・`signDetached`・`signVerifyDetached`・`sign`・`signOpen` / `memzero` / `pad` / `unpad`)。入出力は `ByteArray` のみ。復号・検証の失敗は `null` / `false`。パスワードは `ByteArray` で受け、`memzero` で使用後にゼロ化できる(テスト済み)。
- `jvmMain`(約 150 行): `interface LibSodium : Library` を `Native.load(path, ...)` して呼ぶだけ。`ByteArray` をそのまま JNA に渡せる。
- `iosMain`(約 230 行): cinterop の生成関数を呼ぶ。`usePinned` で固定したポインタを渡す(ゼロコピー)。
- 暗号処理は libsodium の呼び出しのみ。自前実装なし。

## 4. T5 / T30 に反映する値

| 項目 | 値 | 備考 |
| --- | --- | --- |
| Kotlin / Gradle / JDK | 2.4.21 / 8.14.3(wrapper を S-1 からコピー) / 21(Temurin 21.0.13) | |
| Xcode | 26.6(SDK iPhoneOS 26.5 / iPhoneSimulator 26.5) | Kotlin/Native 2.4.21 のツールチェーンは `~/.konan` に取得される |
| JNA | `net.java.dev.jna:jna:5.19.1`(Maven Central の最新安定版、`maven-metadata.xml` の release、2026-11-28 時点)。`jvmMain.dependencies` の `implementation` に固定 | S-1 の ionspin が推移で引いていたのは 5.18.1 |
| libsodium | 1.0.22、sha256 と minisign 公開鍵は §2 | 版を上げるときは `VERSION` / `SHA256` を更新し、署名検証を通してから固定する |
| cinterop 設定の要点 | ターゲットごとに `compilations["main"].cinterops.create("sodium") { defFile(...); includeDirs(<out>/<target>/include); extraOpts("-libraryPath", "<out>/<target>/lib") }`。def: `headers = sodium.h` / `headerFilter = sodium.h sodium/**` / `package = libsodium` / `staticLibraries = libsodium.a` | `libsodium.a` が klib に取り込まれ、最終バイナリへ静的リンクされる(`otool -L` に libsodium の dylib は出ない。`nm` で `_crypto_*` が 64 件)。実装は `iosMain`(iosArm64 と iosSimulatorArm64 の共有)に置け、commonizer も問題なし |
| iOS ターゲット | `iosSimulatorArm64()` + `iosArm64()`(`iosX64()` は Apple Silicon 前提なので作らない) | iosArm64 は `compileKotlinIosArm64` と `linkDebugTestIosArm64` まで成功(実行は実機が必要) |
| ネイティブライブラリの置き場(JVM) | ビルド成果物は `native/out/<target>/lib/`。**本実装は JAR のリソース(例 `native/macos-arm64/libsodium.dylib`、`native/linux-x86_64/libsodium.so`)に同梱し、起動時に一時ディレクトリへ展開した絶対パスを `Native.load` に渡す**案 | 本スパイクの JVM テストは `build.gradle.kts` が絶対パスを `-Dgkx.sodium.path=...` で渡して読んでいる(同梱・展開は未検証)。サーバー(`server/`)は Linux 配置になるため、CI / コンテナ側で `.so` の入手元(ビルドスクリプトの `linux`)を決める |
| 読み込み方法(JVM) | `Native.load(<絶対パス>, LibSodium::class.java)` → `sodium_init()`。パスは システムプロパティ `gkx.sodium.path` > 環境変数 `GKX_SODIUM_LIB` > 名前 `sodium` の順 | `.dylib` の install_name は `@rpath/libsodium.dylib`。絶対パス指定なので JNA で問題なく読めた |
| 型の対応 | `unsigned long long` / `size_t` は JNA で Kotlin `Long`(64 ビット)、cinterop で `ULong`。cinterop 側は `@OptIn(UnsafeNumber::class)` と `.convert()` で ULong / Long の差を吸収 | Windows の `size_t` は対象外(本プロジェクトの JVM は macOS / Linux) |

## 5. 規模の見直し(T30)

- **T30 は XL のまま**(縮まらない)。ただし内訳が変わる。API の薄いラッパ(`expect` + 2 つの `actual` + ベクタテスト)は今回のスパイクの実測で約 3〜4 時間規模(S-1 の ionspin 依存より行数が増える程度)で、L 相当。残りがコスト:
  1. ビルドパイプラインの本番化(Linux x86_64 / aarch64 の `.so`、macOS の `.dylib`、iOS の `.a`、成果物の置き場と CI のキャッシュ)
  2. JVM の JAR 同梱と一時ディレクトリへの展開、サーバー(Docker)側の配置
  3. libsodium の版更新手順(CVE 追従、`VERSION` / `SHA256` / 署名の更新)の運用化
  4. iOS 実機の確認(S-3)
- ionspin 案に比べて増える工数: ネイティブビルドの保守(Xcode / SDK の更新追従、CI での検証)。減るもの: 単一メンテナ依存、libsodium 版の固定を自分で握れること(1.0.22 を使える。ionspin 同梱版は未確認だった)。

## 6. 落とし穴(再発防止のため記録)

1. **`crypto_pwhash_str_verify` を cinterop から呼ぶとき `String` を直接渡すとオーバーロードが曖昧**(`String?` 版と `CValuesRef<ByteVar>?` 版が両方生成され、1 引数目に `String`、2 引数目に `CPointer` を渡すとコンパイルエラー)。`hash.cstr.getPointer(memScope)` で C 文字列のポインタにして渡す。
2. **空の `ByteArray` を `addressOf(0)` に渡さない**(範囲外)。iosMain の `ByteArray.ptr {}` は空のとき 1 バイトのダミー領域を渡す。AEAD の空メッセージ・空 AAD、`generichash` の空入力で必要。
3. **`-libraryPath` と `staticLibraries` はセットで必要**。def の `staticLibraries = libsodium.a` だけでは `.a` を見つけられない。Gradle の `extraOpts("-libraryPath", ...)` でターゲット別のディレクトリを渡す。
4. **iOS の最小 OS を cinterop のクライアント側(Kotlin/Native のターゲットの minos)と揃える必要がある**。今回は 15.0 で警告なくリンクできた。上げ下げするときは `IOS_MIN` を変えて再ビルド。
5. **JVM の `memzero` は best-effort**: JNA に渡した `ByteArray` は呼び出し中に固定されるか一時コピーされるかが JNA 内部の実装次第で、GC が移動・複製した旧領域は消せない。iOS 側(`usePinned`)は元の配列そのものをゼロ化する。パスワードの完全なゼロ化を保証するのは JVM ではなく iOS 側の方針とし、JVM は「配列をゼロにする」までを保証範囲にする。
6. `ar` のタイムスタンプ(`ZERO_AR_DATE=1`)と `SOURCE_DATE_EPOCH` を固定しないと `libsodium.a` の sha256 が毎回変わる。
7. Kotlin 2.4.21 で `expect object` に Beta 警告が出る(`-Xexpect-actual-classes` で抑制可。動作には影響しない)。`SwiftPM` 関連のタスクが大量に表示されるが SKIPPED で無害。
8. `-stable` 付き tarball と番号付き tarball の混同に注意(上記 §2)。
9. libsodium の `.exp` は tv[3] の失敗(outlen=5)を期待値に含む。テストは「null が返ること」を期待値にしている。

## 7. 未解決点 / 次の一手

- **iOS 実機の確認**(`libsodium.a` の実機実行、Argon2id 256 MiB のメモリと時間、拡張機能のメモリ上限)は S-3 と一緒に行う。今回は iosArm64 のコンパイルとリンクまで。
- **Linux の `.so` の実行確認が未了**(ビルドと ELF 確認のみ。JVM の Linux 実行テストは CI で行う)。x86_64 の `.so` は Apple Silicon の Docker では `--platform linux/amd64` で作る必要がある(未実施)。
- JAR 同梱 + 一時ディレクトリ展開 + 署名 / ハッシュの実行時検証の仕組みは未実装(T30 で扱う)。
- iOS 最小 OS の値(15.0 は【仮定】)、Android は対象外のまま(必要になったら NDK 向けビルドを `build-libsodium.sh` に足す)。
- 別のマシン・別の Xcode での再現性(sha256 の一致)は未確認。CI で sha256 を記録して比較することを推奨。
- ADR-002 は人間の決定(ionspin を採用しない)に従い、本スパイクを根拠として「公式 tarball + minisign 検証 + 自前ビルド + JNA / cinterop」に書き換える(ADR の更新は PJM / 別担当)。

# ADR-021: Mac アプリは macOS ネイティブのターゲットにし、Swift のソースと共通部の appleMain を iOS と共有する

## ステータス

Accepted(人間の決定。2026-12-25。Q-M3-1 / Q-M3-2 / Q-M3-6)。`appleMain` が `macosArm64` を含むことと、XCFramework に macOS のスライスを足せることは、T202 のビルドで確かめた(2026-12-25。全モジュールの `macosArm64Test` が成功し、`GkxApp.xcframework` に `macos-arm64` が入る)

## コンテキスト

M3 で Mac のアプリを作る(FR-032)。Mac では、生体での解錠・アイテムの管理・Safari とアプリへの自動入力(パスワード・ワンタイムコード・パスキー)・Chrome への入力(FR-035)・3 ペインの画面(FR-036)が要る。

いまあるのは iOS のアプリ(`apps/ios`。SwiftUI)と、共通部(`shared/`。Kotlin Multiplatform。ターゲットは JVM と iOS)。共通部の iOS 向けの実装(`iosMain`)が import しているのは Foundation / Security / CoreFoundation / CommonCrypto / libsodium / Ktor の Darwin エンジン / SQLDelight のネイティブドライバだけで、どれも macOS にある。

Mac のアプリの作り方は 3 つある。

| | (a) macOS ネイティブ | (b) Mac Catalyst | (c) Designed for iPhone(iOS のアプリをそのまま Mac で動かす) |
| -- | -- | -- | -- |
| 資格情報プロバイダ拡張(自動入力) | 使える | 使えない。`ASCredentialProviderViewController` は Catalyst の呼び出しを無視する(Apple の文書) | 【仮定】Mac での拡張の動作は未確認 |
| 共通部 | `macosArm64` | Catalyst 向けの Kotlin/Native のターゲットは対応表に無い【仮定】 | iOS のスライスを流用 |
| Chrome が起動するヘルパーの同梱 | できる | 別に macOS のバイナリが要る | できない【仮定】 |
| 3 ペイン | Mac らしく作れる | iPad 相当 | iPhone の画面のまま |
| 追加の手間 | UIKit に依存する箇所の置き換え | 小さいが、上の 2 点で成り立たない | 最小だが要件を満たさない |

Kotlin の対応表では `macosArm64` は Tier 1。`macosX64` は Kotlin 2.3.20 で非推奨になり、2.5.0 からは Intel の Mac をビルドのホストにも使えない。

## 判断

### (a) macOS ネイティブのターゲットを、いまの Xcode プロジェクトに足す

- `apps/ios/GilKaxa.xcodeproj` に `GilKaxaMac`(アプリ)・`GilKaxaMacTests`(単体テスト)を足す。後のタスクで `GilKaxaMacAutoFill`(資格情報プロバイダ拡張)と `GilKaxaNativeHost`(Chrome が起動する中継ヘルパー。ADR-023)を足す
- Swift のソース(`GilKaxa/`・`Shared/`・`AutoFill/`)は iOS と共有する。Mac だけのものは `apps/ios/Mac/` などの新しいフォルダに置く。別のプロジェクト(`apps/macos/`)にはしない。`apps/ios` という名前は変えない
- OS で違うコードは、ファイル単位の `#if os(iOS)` / `#if os(macOS)` で分ける。pbxproj の除外指定は使わない
- 依存の向きは iOS と同じ(画面 → `*Gateway` → `shared/app`)。照合・暗号・ワンタイムコードの計算を Swift で書かない
- 行・詳細・編集・ViewModel は iOS と共有し、画面の入れ物(Container)だけを Mac 用に分ける(3 ペイン)。iPad は今回の対象にしない

### (b) 共通部は macosArm64 を足し、iosMain を appleMain へ移す

- `shared/*` に `macosArm64` を足す。`iosMain` / `iosTest` のソースは `appleMain` / `appleTest` へ移し、iOS と macOS で同じ実装を使う。移すだけで、振る舞いは変えない
- サーバー・契約(`protocol/`)・暗号は変えない
- libsodium は macOS(arm64)の**静的**ライブラリを足す(ADR-002 と同じ手順で自前ビルド)。JVM のテストが読む動的ライブラリ(`macos-arm64`)はそのまま残し、出力先を分ける
- XCFramework `GkxApp` に macOS のスライスを足す

### (c) 対象の Mac(人間の決定)

- **Apple silicon(arm64)だけ**。Intel の Mac は対象にしない。家族の Mac はすべて Apple silicon・macOS 14 以降・Touch ID あり(Q-M3-1 / Q-M3-2)
- **最小は macOS 14**。ワンタイムコードの自動入力は macOS 15 以降(OS の入口が 15 から)
- Touch ID の無い Mac は、自動入力と Chrome への入力の対象外にする。アプリ本体はパスワードで使える。画面で理由を案内する

### (d) Bundle ID は iOS と同じ(人間の決定)

- Mac のアプリの Bundle ID は iOS と同じ `app.gilkaxa.ios`(Q-M3-6)。1 つの購入で両方を使えるようにする【仮定: 同じ ID で universal purchase になる。Apple Developer の設定(人間の作業)で確かめる】
- 公開した後は変えられない

## 検討した代替案

### 代替案: Mac Catalyst

- **メリット**: iOS の画面がほぼそのまま動く
- **デメリット**: 資格情報プロバイダ拡張が Catalyst では動かない。Catalyst 向けの Kotlin/Native のターゲットが無い【仮定】
- **不採用理由**: Safari とアプリの自動入力(FR-032)が作れない

### 代替案: Designed for iPhone

- **メリット**: 追加の作業がほぼ無い
- **デメリット**: 画面が iPhone のまま(FR-036 を満たさない)。Chrome のヘルパーを同梱できない【仮定】
- **不採用理由**: FR-035 と FR-036 を満たせない

### 代替案: Intel の Mac も対象にする(`macosX64`)

- **デメリット**: Kotlin で非推奨のターゲット。長く保てない
- **不採用理由**: 家族に該当の Mac が無い(人間の決定)

### 代替案: Mac を別の Xcode プロジェクト(`apps/macos/`)にする

- **デメリット**: 同じ Swift のソースを 2 つのプロジェクトから参照することになり、設定が二重になる
- **不採用理由**: ソースを共有するので、1 つのプロジェクトのターゲットにするほうが単純

## 影響

### ポジティブな影響

- 暗号・同期・照合の実装が iOS と 1 つで済む
- 自動入力拡張・Chrome のヘルパー・3 ペインを Mac の標準の形で作れる

### ネガティブな影響・リスク

- iOS のビルドにも macOS の静的 libsodium が要る(XCFramework が両方のスライスを持つため)。`shared/crypto/native/build-libsodium.sh` の既定の対象に入れる
- SQLDelight のネイティブドライバ(SQLiter)は、macOS の SDK の libsqlite3 に無い関数(`sqlite3_load_extension` など)への参照を持つ。使わない参照なので、Mac のターゲットは未使用コードの除去(`DEAD_CODE_STRIPPING`)を有効にしてリンクする
- `iosMain` の移動で iOS が壊れるおそれがある。移動の前後で iOS のテストの件数を比べる
- iOS の画面のうち UIKit に依存する箇所は、Mac 用に書き分けが要る
- Touch ID の無い Mac が家族に増えたら、自動入力の口を別に決める必要がある(新しい ADR)

### 関連

- ADR-002 libsodium は公式 tarball を自前ビルドして使う
- ADR-018 自動入力拡張は本体と保管場所を共有し、読み取り専用・生体だけで動く
- ADR-022 Mac の保存・鍵・ロック
- ADR-023 Chrome 拡張 / ADR-025 配布

出典: Kotlin の [target support](https://kotlinlang.org/docs/native-target-support.html)・[階層](https://kotlinlang.org/docs/multiplatform/multiplatform-hierarchy.html)、Apple の [ASCredentialProviderViewController](https://developer.apple.com/documentation/authenticationservices/ascredentialproviderviewcontroller)。設計の検討は `output/design/ARCH_GilKaxa_M3_mac.md`(リポジトリ外)

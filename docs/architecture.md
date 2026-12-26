# アーキテクチャ

## エントリーポイント

- **サーバー**: `server/cmd/gilkaxad/main.go`。起動順序は `docs/design/ARCH_GilKaxa.md` §11.1 に従う。
  1. 設定を読む(`server/internal/config`)
  2. SQLite を開き、マイグレーションを適用する(`server/internal/store`)。`server_id` を用意する
  3. TLS 証明書を読み込むか初回生成する(`server/internal/ops`)
  4. 管理者が居ず未使用の admin 招待も無いとき、初回の接続 QR を標準出力に 1 回だけ出す
  5. 各モジュールを `server/internal/api` のルーターに配線する。ルーターは HTTP の入口
  6. 削除ジョブ(1 時間ごと)と日次バックアップを起動する
  7. TLS 1.3 以上で待受する。SIGINT / SIGTERM で停止する
- `gilkaxad restore` でバックアップからのリストアを行う(`server/cmd/gilkaxad/restore.go`)。バックアップは DB のスナップショット・`cert.pem`・`key.pem`・`server_secret` を tar にして age で暗号化した 1 ファイル(`gilkaxa-<UTC>.tar.age`)で、復元で指紋が変わらない。復元先に既存の DB があれば拒否し、既存の証明書・鍵・秘密は `--force-keys` が無い限り拒否する。
- `gilkaxad mark-restored --data-dir <DB>` は、`restore` を使わずスナップショットなどで DB を戻したときに、同じ系統の `restore_id` 更新だけを行う。
- ログは `ops.NewLogger`(JSON)で出す。許可リスト(`server/internal/ops/logging.go` の `logAllowedKeys`)に無い属性は値を `[REDACTED]` に伏せる。新しい属性は許可リストに足す。
- **共通部**: 組み立ての入口は `shared/app/.../gkx/app/wiring`。`AppFactory` が起動(libsodium → ローカル DB → 導入済みの判定。失敗は `LaunchException`)を行い `AppRuntime` を返す。`AppRuntime` は `AppState`(`NotEnrolled` / `Locked` / `Unlocked` / `Closed`)を持ち、解錠すると `UnlockedVault`(アイテム・同期・管理系のユースケースの束)になる。Swift にはここだけを公開する。
- **iOS**: `apps/ios/GilKaxa/App/GilKaxaApp.swift` から `DI/AppContainer.swift` が `AppFactory` を呼ぶ。
- **Mac**(作りかけ): ターゲット `GilKaxaMac`(`apps/ios/GilKaxa.xcodeproj`。ADR-021)。共通部は同じ `GkxApp` を macOS(arm64)向けに取り込む。入口は iOS と同じ `GilKaxaApp`。`GilKaxaMac` は `apps/ios/GilKaxa/` と `apps/ios/Shared/` を、`GilKaxaMacTests` は `apps/ios/Tests/` と `apps/ios/MacTests/` を取り込む。OS の差は `GilKaxa/Theme/PlatformCompat.swift` と、ファイル単位の `#if os(...)` に寄せる(pbxproj の除外で分けない)。Mac だけのソースは `apps/ios/Mac/`: 本体は 3 ペイン(`ThreePaneView`。左 = 区分、中央 = 一覧か管理、右 = 詳細。一覧・詳細・管理・同期の画面は iOS と同じものを並べるだけで、並べ方の決まりは純粋な関数 `ThreePane` に置く)、導入の QR の読み取り(`MacQRScannerView` / `QRFileReader`)、キットの印刷と PDF の保存(`MacKitExport.swift`)。ロックのきっかけは `GilKaxa/Security/MacLockMonitor.swift`(ADR-022 (d))。本体には 2 つを同梱する: 資格情報プロバイダ拡張 `GilKaxaMacAutoFill`(`Contents/PlugIns/`。ソースは iOS の拡張と同じ `AutoFill/` と `Shared/`)と、Chrome 拡張の中継ヘルパー `GilKaxaNativeHost`(`Contents/Helpers/`。ソースは `NativeHost/` と `BridgeWire/` だけで、共通部と `Shared/` をリンクしない)。Chrome 拡張の受け口は `Mac/Bridge/`(ソケットの待ち受け `BridgeListener` → 形の検査 `BridgeMessages` → 承認 `BridgeCoordinator` / `BridgeApprovalModel` → パネル。保管庫は自動入力拡張と同じ口 `AutoFillBackend` で読み取り専用に開く)、ホストの登録は `Mac/ChromeSetup*.swift`(設定の「Chrome の連携」)。
- **Chrome 拡張**: `apps/extensions/chrome/service_worker.js`(MV3)。Mac アプリとネイティブメッセージングで話し、保管庫の中身を持たない(ADR-023〜025)。経路は 拡張 → 中継ヘルパー(stdin / stdout)→ UNIX ドメインソケット → Mac アプリの受け口で、枠と上限は `protocol/native-messaging/README.md`。認可の判断は、アプリの承認パネル(生体と利用者の選択)だけに置く。

## ディレクトリ構成

```
server/
├── cmd/gilkaxad/          # 起動・設定・配線、restore サブコマンド
├── internal/
│   ├── api/               # HTTP ハンドラ、ルーター、バージョン交換
│   ├── service/           # 同期・メンバー・保管庫・復旧のルール
│   ├── auth/              # 端末署名の検証、リプレイ防止、レート制限、家族リカバリーの署名対象と断片の封(family_recovery.go / family_seal.go)
│   ├── store/             # SQLite 接続、マイグレーション、クエリ
│   ├── ops/               # バックアップ・復元、削除ジョブ、証明書、QR、初回招待、ログの許可リスト
│   └── config/            # 環境変数の読み込み
├── migrations/            # 0001_init.sql 〜 0005_retention_undo_stack.sql(前進のみ)
├── scripts/               # check-testhooks.sh(テスト用の口が配布物に無いことの確認)
├── compose.yaml           # gilkaxad と Tailscale サイドカー
└── Dockerfile
shared/
├── crypto/                # L1 暗号コア(libsodium のラッパー、純粋関数)
├── domain/                # L2 鍵階層・保管庫・アイテム・版・権限
├── storage/               # L3 ローカル DB(SQLDelight)
├── sync/                  # L3 同期エンジン、API クライアント
├── app/                   # L4。onboarding / vault / admin / importer / search(検索とタグの索引)/ recovery(家族リカバリー)がユースケース。device / common / passkey はユースケースではない共有の土台。wiring が組み立ての入口(Swift への公開面)
├── platform/              # L0 端末鍵・OS 暗号・乱数・時計・HTTP・TLS 固定
└── testvectors/           # テストベクタの読み込み
apps/ios/                  # SwiftUI アプリ。画面は機能別(Onboarding / Unlock / Items / Vaults / Recovery / Sync / Admin / Security)。Tests/ と UITests/ を持つ
├── Mac/                   # Mac だけのソース(3 ペイン・QR の読み取り・キットの印刷と PDF の保存・Chrome の連携の設定)
│   └── Bridge/            # Chrome 拡張の受け口と承認パネル
├── MacAutoFill/           # Mac の資格情報プロバイダ拡張の Info.plist とエンタイトルメント(ソースは AutoFill/ と Shared/)
├── NativeHost/            # Chrome 拡張の中継ヘルパー(main.swift だけ)
├── BridgeWire/            # ヘルパーと受け口で共用する枠・上限・ソケットのパス・相手の署名の確認(共通部と Shared/ を使わない)
├── MacTests/              # Mac 固有のテスト(ターゲット GilKaxaMacTests。Tests/ も同じターゲットに入る)
apps/extensions/chrome/    # Chrome 拡張(MV3)。test/ と scripts/package.sh
protocol/                  # openapi.yaml、vectors/(契約の一次情報)、native-messaging/(拡張と Mac アプリの電文の契約)
tools/                     # check-layers.sh、check-keychain.sh など。chrome-bridge-test/ は拡張からアプリまでの結合の運転役(node)
```

共通部の各モジュールは `src/commonMain`、`src/jvmMain`、`src/appleMain`(iOS と macOS で共用)に分かれる。`expect` / `actual` は `platform` と `crypto` にある。

## レイヤーと依存方向

### サーバー(`server/`)

依存方向は上位から下位への一方向。`cmd/gilkaxad` 以外は次の表のとおり。

| パッケージ | 依存してよい対象 |
| ---------- | ---------------- |
| `cmd/gilkaxad` | 下記すべて |
| `internal/api` | `service`、`auth`、`store`(型の参照に限る) |
| `internal/service` | `store` |
| `internal/auth` | `store` |
| `internal/ops` | `store` |
| `internal/store` | 標準ライブラリと SQLite ドライバのみ |

- `internal/*` に libsodium、利用者のデータの復号、パスワード関連の依存を入れない。サーバーは平文と利用者の鍵を扱わない(ARCH §3.2)。
- サーバーが自分で行う暗号は `internal/auth` の家族リカバリーの 2 つだけ(ADR-004 改訂): 自分の断片を `server_secret` 由来の鍵で保存する AEAD(`family_recovery.go`)と、その断片を要求の一時公開鍵宛てに封じる匿名の封(`family_seal.go`。`nacl/box` の `SealAnonymous`。開く側は書かない)。サービス層には暗号を持ち込まず、api が `internal/auth` に頼む。範囲は `internal/api` の `TestNoNaClOrLibsodiumInDeps` が検査する(ARCH §3.3)。
- 認証の中間層の例外は 1 つだけ: 無効化された本人の端末に `GET /v1/recovery/status` と `cancel` を条件つきで許す `Authenticator.RequireRecoveryWatch`。ほかの経路は `Require`。
- 循環依存は禁止(Go のコンパイラが拒否する)。
- 依存方向は `tools/check-layers.sh`(`make check-layers`)が Docker 上の `go list -deps` で検査する。`CI=true` で Docker が無ければ失敗。api → store の「型のみ」は import からは区別できず対象外(レビューで確認する)。
- 起動時に age 公開鍵の形式を検査する。HTTP は `ReadTimeout` 30 秒 / `WriteTimeout` 60 秒、blob は 512 KiB 上限(413)。履歴の削除は「上書きされた時刻から 30 日」。バックアップが失敗したら 1 時間後に再試行し、起動時に `.tmp-*` を掃除する。compose の `/tmp` は tmpfs。

### 共通部(`shared/`)

`build.gradle.kts` の `allowedProjectDeps` が正。`make shared-check-layers` が次の Gradle タスクをまとめて実行する: `checkLayers` / `checkLayersSelfTest`(依存方向とその自己テスト)、`:shared:crypto:checkNoPrimitivesOutsideCrypto` / `checkNoPrimitivesSelfTest`(暗号の置き場)、`:shared:app:checkUseCaseImports`(ユースケース間の直接 import 禁止)。

| モジュール | 依存してよい project |
| ---------- | -------------------- |
| `crypto`、`platform`、`testvectors` | なし |
| `domain` | `crypto`、`platform` |
| `storage`、`sync` | `domain`、`platform` |
| `app` | `domain`、`storage`、`sync`、`crypto`、`platform` |

- 自動入力拡張(`apps/ios/AutoFill`。ターゲット `GilKaxaAutoFill`)は本体とは別のプロセス。端末の DB を読むだけで書かず、解錠は生体だけ、通信しない(ADR-018)。本体と拡張の両方に入るソース(生体の口の Keychain、共有の置き場、拡張の画面の状態 `AutoFillViewModel`、本番の口 `KotlinAutoFillBackend`)は `apps/ios/Shared/` に置く(単体テストは本体のターゲットから行う)。拡張も `GkxApp` を静的にリンクする(拡張のターゲットにも XCFramework を作る段がある)。Info.plist と エンタイトルメントは `apps/ios/Support/`(`AutoFill-Info.plist` / `AutoFill.entitlements`)に置く(フォルダー同期のターゲットに plist を入れると二重に取り込まれるため)。
- `shared/app` の `onboarding` / `vault` / `admin` / `importer` は互いに import しない(`checkUseCaseImports`。`search` と `recovery` はまだ検査の対象外)。共有するものは `device` / `common`(ユースケースではない土台)か `shared/domain` に置く。`shared/sync` の `SignedCaller` と JSON は共通部品。
- 復元の宣言の判定は `shared/domain` の純粋関数 `RestoreAcceptance`、送り直しの計画は `shared/app` の `RestoreResyncPlanner`(同期エンジンが pull 後・push 前に呼ぶ)、管理者の宣言の作成は `RestoreAdmin`。
- UI(`apps/`)から `sodium` や `shared.crypto` を直接 import しない。`tools/check-layers.sh` が検査する。
- 暗号処理は `shared/crypto` の外に書かない。

## テスト構成

- **サーバー**: テストは対象パッケージと同じディレクトリに `*_test.go` として置く。ファジングは `*_fuzz_test.go`(`internal/auth`、`internal/api` など)。結合テストは `server/cmd/gilkaxad/integration_test.go` と `server/internal/api/*_test.go`(`httptest` と一時 SQLite)。
- **共通部**: テストは各モジュールの `src/commonTest`、`src/jvmTest`、`src/appleTest`(iOS シミュレータと macOS で走る)に置く。iOS だけのテストは `src/iosTest`(`shared/app` の `KeychainDeviceKeyVaultTest` だけ)。プロトコルのベクタ検証は `shared/crypto/src/commonTest/kotlin/gkx/crypto/ProtocolVectorsTest.kt` と `shared/sync/src/commonTest/kotlin/gkx/sync/VersionSequenceVectorTest.kt`。
- **iOS**: `apps/ios/Tests`(ViewModel と、共通部との橋渡し `*BridgeTests`)。共通部の `LoopbackServer`(DEBUG・テスト専用の模擬サーバー)で本物の `AppFactory` / `UnlockedVault` を通信なしで動かす。XCUITest(`apps/ios/UITests`)は `LoopbackUITests`(5 シナリオ。`make ios-test` にも含まれ約 8 分)と `RealServerUITests`(`make ios-uitest-server` だけで動く)。`make ios-test`。
- **Mac**: `apps/ios/Tests`(iOS と共用)と `apps/ios/MacTests`(Mac 固有。`make mac-test`。署名なし。実物の Keychain を使うテストは Skip)。**Chrome 拡張**: `apps/extensions/chrome/test`(`make ext-test`)。拡張からアプリまでの結合は `make mac-bridge-test`(`MacTests/ChromeBridgeIntegrationTests` が受け口を立て、`tools/chrome-bridge-test/run.mjs` が拡張の `service_worker.js` と実物のヘルパーを動かす。モックの生体・合成のデータ。node が無ければ `make mac-test` の中では Skip)。
- **結合**: `make interop-test` と `make restore-interop-test` は Docker 上の実 `gilkaxad` に Kotlin のクライアントを通す(`shared/sync/src/jvmTest/.../interop/`)。
- **テスト用の口**: 時計を進める口はビルドタグ `gkxtest` のファイル(`server/cmd/gilkaxad/testhooks_gkxtest.go`)にだけ書く。配布物に入らないことは `make server-check-testhooks` と `make server-image-smoke` が確かめる。
- **CI**: `.github/workflows/ci.yml` の `server` / `shared-ios`(`make ios-check` と `make mac-test` を含む)/ `lockfiles`。
- **ベクタ**: `protocol/vectors/` を Go と Kotlin の両方が読む。ベクタを変えたら両方のテストを実行する。

## ドキュメント責務

| ファイル | 責務 |
| -------- | ---- |
| `docs/project.md` | 概要、コマンド、技術スタック、API ルーティング、ストア一覧 |
| `docs/architecture.md` | エントリーポイント、ディレクトリ構成、レイヤー、テスト配置 |
| `docs/data-model.md` | サーバーとローカルのスキーマ要点、暗号の封筒と AD |
| `docs/development-patterns.md` | コード規約、落とし穴 |

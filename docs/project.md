# プロジェクト情報

## 概要

GilKaxa は家族向けのパスワード保管庫。次の 5 つで構成する(M1 = サーバー・共通部・iOS。M2 で共有の保管庫と家族リカバリーをサーバーと契約に足した。M3 の Mac アプリは作りかけ、Chrome 拡張は Mac アプリを通して入力する)。

- **サーバー** `server/`(Go 1.26、単一バイナリ `gilkaxad`)。SQLite に暗号文だけを保存する同期サーバー。Tailscale 上でだけ待ち受ける
- **共通部** `shared/`(Kotlin Multiplatform、JVM・iOS・macOS(arm64))。暗号コア・ドメイン・同期・ローカル DB。Apple 向けの実体は `appleMain` / `appleTest`(iOS と macOS で共用)

- **iOS アプリ** `apps/ios/`(SwiftUI。共通部を XCFramework `GkxApp` で呼ぶ)。自動入力拡張 `apps/ios/AutoFill/`(ターゲット `GilKaxaAutoFill`。本体に同梱。Face ID の後に候補の一覧と入力を出す。読み取り専用)。本体と拡張の両方に入るソースは `apps/ios/Shared/`。共有の保管庫の画面は `apps/ios/GilKaxa/Vaults/`(口は `VaultsGateway`。メンバーが外れた後の「パスワード変更を促す一覧」`VaultPasswordReviewView` もここ)、家族リカバリーの画面は `apps/ios/GilKaxa/Recovery/`(口は `RecoveryWatchGateway` = 見張り・停止・取り消し、`RecoverySetupGateway` = 設定と承認、`RecoveryNewDeviceBackend` = 新しい端末)で、Mac と共用する。XCUITest は `make ios-uitest`(Loopback)と `make ios-uitest-server`(Docker の実 gilkaxad)
- **Mac アプリ** ターゲット `GilKaxaMac`(iOS と同じ Xcode プロジェクト `apps/ios/GilKaxa.xcodeproj`。arm64・最小 macOS 14。Bundle ID は iOS と同じ。作りかけ。ADR-021〜023)。入口は iOS と同じ `GilKaxaApp` で、ソースは `apps/ios/GilKaxa/` と `apps/ios/Shared/` を iOS と共用する。Mac だけのソースは `apps/ios/Mac/`(3 ペインの画面 `ThreePaneView`、QR の読み取り、キットの印刷と PDF の保存)。テストは `apps/ios/Tests/`(iOS と共用)と `apps/ios/MacTests/`(Mac 固有)。導入の QR は画像か PDF のファイル(選ぶ・ドロップ)かカメラで読み、キットは印刷か保存のダイアログで PDF に保存する。ロックは `MacLockMonitor`(`apps/ios/GilKaxa/Security/`)が、画面のロック・スリープ・ユーザーの切り替え・無操作で行う(ウインドウが背面に回っただけではロックしない)。生体の呼び名は Touch ID(`BiometryWording`)。資格情報プロバイダ拡張はターゲット `GilKaxaMacAutoFill`(本体に同梱。ソースは iOS の拡張と同じ `apps/ios/AutoFill/` と `apps/ios/Shared/`、Info.plist とエンタイトルメントは `apps/ios/MacAutoFill/`。パスワード・パスキー・ワンタイムコード(macOS 15 以降)。保存の提案は無い。署名した版での動作は未確認 = S-8・H34)。Chrome 拡張の中継ヘルパーはターゲット `GilKaxaNativeHost`(`GilKaxa.app/Contents/Helpers/` に同梱。ソースは `apps/ios/NativeHost/` と、アプリと共用の `apps/ios/BridgeWire/`。通す拡張の ID はビルド設定 `GKX_CHROME_EXTENSION_ID` で、未定のあいだは空 = 誰も通さない)。Chrome へのホストの登録は設定(⌘,)の「Chrome の連携」(`apps/ios/Mac/ChromeSetup*.swift`。利用者が選んだ Chrome のフォルダにマニフェスト `app.gilkaxa.host.json` を書く・消す。ADR-025 (b))。アプリの受け口と承認パネルは `apps/ios/Mac/Bridge/`(署名した版での動作は未確認 = S-10・H35)
- **Chrome 拡張** `apps/extensions/chrome/`(MV3。権限は `activeTab`・`scripting`・`nativeMessaging` だけ。Mac アプリとネイティブメッセージングで話す。ADR-023〜025。利用者向けの手順は `ops/mac-chrome.md`)

契約は `protocol/`(OpenAPI と相互運用テストベクタ。拡張と Mac アプリのあいだの電文は `protocol/native-messaging/`)で結ぶ。

## コマンド

転記元は `project-config.md` §3。詳細な引数は Makefile の変数を参照する。

```bash
make check-layers        # UI から暗号への import + サーバー(Go)の依存方向(Docker の go list -deps。CI=true で Docker が無ければ失敗)
make shared-check-layers # shared/* の依存方向・暗号プリミティブの置き場・ユースケース間 import(Gradle)
make test-tools          # tools/ のテスト
make secrets-scan        # Git の履歴のシークレット検出(gitleaks。偽陽性の場所は .gitleaks.toml)
make deps-scan           # Gradle ロックファイルと server/go.mod の既知の脆弱性(osv-scanner。除外は理由と期限付きで osv-scanner.toml)
make server-test         # go test ./...(Docker)
make server-vet          # go vet + govulncheck + gosec(Docker)
make server-build        # dist/gilkaxad-linux-{amd64,arm64}
make server-image        # buildx で amd64 / arm64 のイメージを OCI tar(server/dist/)に出力
make server-image-load   # 単一アーキ(ARCH=arm64|amd64)をローカルに載せる
make server-image-smoke  # ARCH=amd64|arm64。一時ボリューム・一時ポートで起動し /v1/hello と SPKI 指紋を確認(GKX_SMOKE_REQUIRE_NATIVE=1 でエミュレーションを禁止)
make server-check-testhooks # 配布するバイナリに「時計を進める口」が無く GILKAXA_TEST_CLOCK=1 では起動を拒む・ビルドタグ gkxtest のバイナリは同じ変数で起動して口が応える・その口のテストが通る(Docker)
make server-up           # server/compose.yaml を起動(server/.env が必要)
make server-fuzz         # FUZZ_PKG / FUZZ_TARGET で指定(既定は internal/auth の FuzzParseHeaders)
make server-fuzz-all     # Makefile の FUZZ_ALL の全ターゲットを FUZZ_ALL_TIME(既定 60s)ずつ回す
make protocol-validate   # OpenAPI の検証
make vectors-gen         # テストベクタの再生成
make vectors-check       # ベクタの一致・スキーマ・別経路での再検証
make interop-test        # Go の署名を Kotlin が検証し、その逆も行う + Docker の実 gilkaxad との結合(Docker が無ければ Skip)
make restore-interop-test # 復元後の再同期の結合(復元の宣言・攻撃 4 通り・家全体の被災。Docker が無ければ Skip)
make family-recovery-interop-test # 家族リカバリーの結合(設定 → 承認 → 48 時間 → 完了 → 取り消し・停止・無効化された端末の検知・材料のすり替え・2 回の復旧の取り消し・無効化された端末からの取り消し・30 日の削除・封じ直しの元の更新者。時計はテスト用ビルド gkxtest の口で進める。Docker が無ければ Skip)
make ios-xcframework     # shared/app を XCFramework(GkxApp)に書き出す
make ios-build           # xcodebuild build(IOS_DEST 既定は iPhone 17 シミュレータ)
make ios-test            # xcodebuild test(XCODE_ARGS=GKX_SKIP_GRADLE=1 で、XCFramework を作り直さず既存のものでビルド・テストする。共通部が編集の途中のとき用。共通部の今の変更は入らない。ios-* と mac-* で共通)
make ios-check           # apps/ios(本体と自動入力拡張)のハードコード色・URL 手入力欄・#if DEBUG の外からの LoopbackServer 参照・pbxproj の Team ID の検査 + Keychain の指定の検査(tools/check-keychain.sh。apps/ と shared/。ADR-022)
make ios-uitest          # XCUITest(Loopback の 7 シナリオ)
make ios-uitest-server   # XCUITest を Docker の実 gilkaxad で 5 シナリオ(導入・CRUD・オフライン復帰・キットで新端末登録・パスワード忘却の復旧。Docker が無ければ Skip。GKX_UITEST_ONLY で絞れる)
make ios-devices         # つながっている実機の UDID
make ios-spike-s3        # 実機で KDF のベンチ(IOS_DEVICE= IOS_TEAM=)。結果は GKX-S3 の行
make ios-spike-s2        # 実機で Secure Enclave の包みと無効化(STEP=1|2|3 IOS_DEVICE= IOS_TEAM=)
make ios-spike-s4        # 実機に入っている Debug ビルドを S-4 の計測の用意で起動(IOS_DEVICE= COUNT=。手順は docs/spikes/S-4.md)
make mac-build           # Mac アプリ(GilKaxaMac)を署名なしで作る(MAC_DEST 既定は platform=macOS,arch=arm64。MAC_DD = derivedData、MAC_SIGN = 署名を切る引数)
make mac-test            # Mac アプリのテスト(XCODE_ARGS は ios-test と同じ。署名なし。エンタイトルメントが付かないので Keychain・App Group・Touch ID の実際の挙動は確かめられない)
make mac-bridge-test     # 拡張からアプリまでの結合(拡張の service_worker.js を node で動かす → 実物の中継ヘルパー → テストのホストの受け口。モックの生体・合成のデータ。node が要る。tools/chrome-bridge-test/README.md)
make ext-test            # Chrome 拡張のテスト(node --test。npm の依存なし)
make ext-package         # ウェブストアへ上げる zip を apps/extensions/chrome/dist/ に作る(入れるファイルは scripts/package.sh の一覧)
make ci-lock-gradle      # CI 用。ロックファイルの再生成(差分判定は CI の git diff)
make ci-lock-go          # CI 用。go mod tidy

shared/crypto/native/build-libsodium.sh   # libsodium 1.0.22 の取得・検証・ビルド(引数なし = ios-sim-arm64 / ios-arm64 / macos-arm64 / macos-arm64-static の 4 つ)
./gradlew allTests                         # JVM・iOS シミュレータ・macOS(arm64)のテスト
./gradlew checkLayers checkLayersSelfTest :shared:crypto:checkNoPrimitivesOutsideCrypto :shared:crypto:checkNoPrimitivesSelfTest :shared:app:checkUseCaseImports   # = make shared-check-layers
./gradlew :shared:<m>:dependencies --write-locks   # ロック更新
```

## 技術スタック

詳細とバージョンは `project-config.md` §2 を参照する。

| カテゴリ | 技術 |
| -------- | ---- |
| サーバー | Go 1.26(イメージは 1.26.12)、`net/http`、SQLite(`modernc.org/sqlite`)、age(バックアップ暗号化)、`rsc.io/qr`、`golang.org/x/crypto`(保存する断片の AEAD と、家族リカバリーの匿名の封 `nacl/box` の `SealAnonymous`。封じるだけで開く側は持たない)、異常の通知メールは標準ライブラリの `net/smtp`(設定したときだけ。環境変数の一覧は `ops/setup.md` §2) |
| 共通部 | Kotlin 2.4.21(KMP。JVM・iOS・macosArm64)、libsodium 1.0.22(JVM は JNA、iOS と macOS は cinterop)、TOTP の HMAC は OS 標準(iOS は CommonCrypto、JVM は JCA。ADR-005)、Ktor、SQLDelight、Coroutines |
| iOS | SwiftUI、最小 iOS 17.0、XCFramework `GkxApp`(`apps/ios/scripts/build-gkx-framework.sh`)。署名の Team ID は手元だけの `apps/ios/Config/Local.xcconfig`(Git 管理外。雛形は `Local.xcconfig.example`)に置き、pbxproj には書かない |
| macOS | SwiftUI、arm64、最小 macOS 14。ターゲット `GilKaxaMac`(`apps/ios/GilKaxa.xcodeproj` の中。Bundle ID は iOS と同じ `app.gilkaxa.ios`)。Keychain は data protection keychain に固定(ADR-022) |
| Chrome 拡張 | Manifest V3(`apps/extensions/chrome`)。ビルドの道具なし(node のテストと zip だけ)。電文の契約は `protocol/native-messaging/messages.schema.json` |
| CI | `.github/workflows/ci.yml`(PR・main・週 1 回)。依存の更新の PR は `.github/dependabot.yml`(Go・Gradle・GitHub Actions・サーバーのイメージの土台。週 1 回。読まれるのは main に有る設定だけ)。必須チェックは `server`(結合 3 つ `interop-test` / `restore-interop-test` / `family-recovery-interop-test` も回す)/ `shared-ios`(`make ios-check` と `make mac-test` も回す)/ `lockfiles`。イメージの起動確認は `server-image-amd64`(x86_64)と `server-image-arm64`(公開リポジトリのみ)。シークレットと依存の脆弱性は `.github/workflows/security.yml` の `security-scan`(PR・main・週 1 回。必須チェックに入れない。除外の期限 `osv-scanner.toml` の `ignoreUntil` は 2027-02-28) |
| 契約 | OpenAPI 3(`protocol/openapi.yaml`)、テストベクタ(`protocol/vectors/`) |
| 配備 | Docker(gilkaxad と Tailscale サイドカーの 2 コンテナ。`server/compose.yaml`) |

## ルーティング

サーバー API(`protocol/openapi.yaml` が正)。認証方式の列は次の意味。

- **端末署名**: `X-GK-Device` / `X-GK-Ts` / `X-GK-Nonce` / `X-GK-Sig` を要求(既定)
- **招待トークン**: パスの `token` と本文の端末署名
- **本文の署名**: ヘッダ認証ではなく本文の `signature` を検証
- **端末署名 + ○○_auth_sig**: 端末署名に加えて、account_auth 鍵(パスワードと SK から導く)の署名を本文に要求(今のパスワードを知っている証明)
- **なし**: 認証なし

全エンドポイント(`GET /v1/hello` を除く)は `X-GK-Proto` を要求する。現行版(2。共有の保管庫と家族リカバリーから)と一つ前(1)を受理し、それ以外は 426。

| メソッド | パス | 認証 | 用途 |
| -------- | ---- | ---- | ---- |
| GET | `/v1/hello` | なし | 規約バージョンの交換 |
| POST | `/v1/invites/{token}/redeem` | 招待トークン | 招待による端末登録 |
| POST | `/v1/auth/challenge` | なし | ソルトと KDF パラメータの取得(未知のメンバーにも偽値を返す) |
| POST | `/v1/auth/enroll-device` | 本文の署名 | 新端末の登録 |
| POST | `/v1/auth/recovery-challenge` | なし | 復旧用のチャレンジと `recovery_wrap` の取得 |
| POST | `/v1/auth/recover` | 本文の署名(復旧コード由来) | パスワード忘却からの復旧 |
| GET | `/v1/restore-declaration` | 端末署名 | 現在の `restore_id` に対する復元の宣言(無ければ 404。署名の検証は端末) |
| GET | `/v1/members` | 端末署名 | 名簿(管理者が署名したメンバーの一覧。署名の検証は端末。ADR-020) |
| GET | `/v1/me` | 端末署名 | 自分のメンバー情報 |
| PUT | `/v1/me/credentials` | 端末署名 + `current_auth_sig` | パスワードと復旧の資格情報の置き換え |
| GET | `/v1/sync` | 端末署名 | 変更の取得(カーソル方式) |
| POST | `/v1/vaults` | 端末署名 | 共有の保管庫の作成(作った人が持ち主) |
| PUT | `/v1/vaults/{vault_id}/members/{member_id}` | 端末署名(持ち主) | 保管庫にメンバーを足す・権限を変える |
| DELETE | `/v1/vaults/{vault_id}/members/{member_id}` | 端末署名(持ち主・本人) | 保管庫からメンバーを外す・自分から抜ける(鍵は「作り直し待ち」になる) |
| POST | `/v1/vaults/{vault_id}/rotate` | 端末署名(持ち主) | 保管庫の鍵の作り直し(世代を 1 つ進める) |
| GET | `/v1/vaults/{vault_id}/items` | 端末署名 | 保管庫の現行の版の取り直し(途中から入ったメンバー用) |
| PUT | `/v1/vaults/{vault_id}/items/{item_id}` | 端末署名 | アイテム版の作成(ベース版番号で競合を判定。その後に鍵の世代を判定) |
| DELETE | `/v1/vaults/{vault_id}/items/{item_id}` | 端末署名 | アイテムの削除(tombstone) |
| GET | `/v1/vaults/{vault_id}/items/{item_id}/versions` | 端末署名 | 版の履歴 |
| GET | `/v1/recovery/config` | 端末署名 | 家族リカバリーの自分の設定と、自分が承認者になっている相手の一覧(ADR-004 改訂) |
| PUT | `/v1/recovery/config` | 端末署名 + `current_auth_sig` | 家族リカバリーの設定・設定し直し(承認者は 1 人。本人と承認者が名簿に `active` で載っていなければ 409 `not_in_roster`) |
| DELETE | `/v1/recovery/config` | 端末署名 | 家族リカバリーの設定をやめる |
| POST | `/v1/recovery/requests` | 端末署名(承認者) | 復旧の要求を始める(48 時間の待機が始まる。名簿の条件は設定と同じ) |
| GET | `/v1/recovery/status` | 端末署名(無効化された本人の端末も条件つきで可) | 要求の状態と、その端末が取り消せる完了(`undos`。`undo` はいちばん新しい 1 件) |
| POST | `/v1/recovery/requests/{request_id}/cancel` | 端末署名(本人・承認者・管理者。無効化された本人の端末も条件つきで可) | 要求を止める |
| POST | `/v1/recovery/requests/{request_id}/collect` | なし(封は要求の一時公開鍵宛て) | 48 時間後に断片・封筒・名簿を受け取る |
| POST | `/v1/recovery/requests/{request_id}/complete` | 本文の署名(RS 由来) | 完了。新しい端末・資格情報・復旧コードを登録する |
| POST | `/v1/recovery/undo` | 端末署名(その完了の前から有った端末。完了の後に無効化された本人の端末も可)+ `old_auth_sig` | 完了の取り消し(完了ごとに 30 日以内。`request_id` で選んだ完了の前の資格情報に戻す。それより後の完了も無かったことになる) |
| POST | `/v1/admin/invites` | 端末署名(管理者) | 招待の発行 |
| POST | `/v1/admin/members/{member_id}/approve` | 端末署名(管理者) | メンバーの承認 |
| POST | `/v1/admin/members/{member_id}/disable` | 端末署名(管理者) | 家族の削除(取り消せない。管理者は対象にできない) |
| GET | `/v1/admin/ownerless-vaults` | 端末署名(管理者) | 持ち主の居ない共有の保管庫の一覧(メンバーが 1 人も残っていない保管庫は出さない) |
| PUT | `/v1/admin/vaults/{vault_id}/owner` | 端末署名(管理者) | 持ち主の居ない共有の保管庫に持ち主を指名する |
| PUT | `/v1/admin/roster` | 端末署名(管理者) | 名簿を新しい版に置き換える(署名は検証せず保存。検証は端末) |
| POST | `/v1/admin/devices/{device_id}/revoke` | 端末署名(管理者) | 端末の無効化 |
| POST | `/v1/admin/restore-declaration` | 端末署名(管理者) | 復元の宣言の登録(署名は検証せず保存。検証は端末) |
| GET | `/v1/admin/status` | 端末署名(管理者) | 運用状態(最後の復旧、最後のバックアップ、セルフチェック `self_check` の 5 項目と直し方を含む) |

## ストア一覧

| ストア | 責務 |
| ------ | ---- |
| サーバー `internal/store` | SQLite の接続管理(書き込み 1 接続、読み取りは別プール)、マイグレーション、クエリ。スキーマは `server/migrations/`(`0001_init.sql`、`0002_restore.sql`、`0003_sharing.sql`、`0004_family_recovery.sql`、`0005_retention_undo_stack.sql`) |
| 共通部 `shared/storage`(LocalDb) | 端末のローカル DB(SQLDelight)。iOS の置き場は App Group `group.app.gilkaxa` のコンテナ(自動入力拡張と共有。ADR-018)。暗号文だけを保存し、アイテム版・保管庫・同期カーソル・オフライン送信キュー・復元の受け入れ状態(`restore_state` / `restore_orphan`)を持つ。スキーマは `Storage.sq`(版 4。版 2 → 3 の移行は `2.sqm`: 保管庫の持ち主・鍵の世代・印、受け入れた包みの送り主 `wrap_acceptance`、検証済みの名簿 `roster_state` / `roster_member`、`sync_state.proto`。ADR-020。版 3 → 4 の移行は `3.sqm`: `item_version` に封じ直しの版の元の更新者・日時 `original_author_member` / `original_created_at`) |
| 共通部 `shared/app`(PasskeyInbox) | 拡張で登録したパスキーと、拡張で保存したログイン(新規と、パスワードの更新。`version` 2 以上 = 更新。FR-047)の受け渡し領域(端末のデータの置き場の `passkey-inbox/<item_id>.json`。1 件 1 ファイル。個人保管庫の鍵でアイテムと同じ暗号。ADR-018 (f))。本体が解錠の直後と前面への復帰で保管庫へ取り込み、書けてから消す |
| 共通部 `shared/app`(LocalSyncStore) | 同期中の状態。共有の判断(誰に包むか・誰の包みを開くか)には、検証できた名簿(ローカル DB に保存)を使う。同期の応答の `members`(サーバーの申告。表示の補助)はメモリのみ(再起動で消え、次の同期で取り直す) |
| 共通部 `shared/app`(始めた家族リカバリー) | 新しい端末が始めた復旧の内容(要求 ID と一時秘密鍵)。`Wiring.secretKeys` の `family-recovery-pending`(`AppRuntime.PENDING_RECOVERY_KEY`)に置く(iOS は Keychain。自動入力拡張とは共有しない)。完了・やめたときに消す |

無効化された端末は、どの口でも 401 `device_revoked`。例外は 2 種類だけ: (1) `GET /v1/recovery/status` と `cancel`(自分への要求が進行中で、無効化が要求の開始の 30 日前より後の端末)、(2) `GET /v1/recovery/status` と `POST /v1/recovery/undo`(30 日以内の取り消せる完了が有り、端末の登録が完了より前で、無効化が完了の時か後の端末)。

サーバーの SQLite は 20 テーブル(`0001` の 12 + `0002` の `restore_declaration` + `0003` の `member_roster` / `membership_removed` / `vault_rotation` + `0004` の `recovery_config` / `recovery_share` / `recovery_request` / `recovery_undo`。`0005` は表を増やさない: `item_version` に 2 列、`recovery_undo` を完了ごとに 1 行へ作り直し)。

## 制約事項

- パスエイリアス: 該当なし(Go は `gilkaxa/server` モジュール、Kotlin は `gkx.*` パッケージ)
- E2E テスト: Docker の実 gilkaxad に Kotlin を通す結合(`make interop-test` / `make restore-interop-test` / `make family-recovery-interop-test`。CI では `server` のジョブで回す)。待機の 48 時間のような時刻に依る結合は、ビルドタグ `gkxtest` のバイナリの「時計を進める口」で行う(配布物には入らない。`make server-check-testhooks`)。iOS の XCUITest は `make ios-uitest` と `make ios-uitest-server`
- Git Hooks: `project-config.md` §9 を参照

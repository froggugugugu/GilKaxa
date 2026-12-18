# プロジェクト情報

## 概要

GilKaxa は家族向けのパスワード保管庫。M1 は次の 3 つで構成する。

- **サーバー** `server/`(Go 1.26、単一バイナリ `gilkaxad`)。SQLite に暗号文だけを保存する同期サーバー。Tailscale 上でだけ待ち受ける
- **共通部** `shared/`(Kotlin Multiplatform、JVM と iOS)。暗号コア・ドメイン・同期・ローカル DB

- **iOS アプリ** `apps/ios/`(SwiftUI。共通部を XCFramework `GkxApp` で呼ぶ)。自動入力拡張 `apps/ios/AutoFill/`(ターゲット `GilKaxaAutoFill`。本体に同梱。Face ID の後に候補の一覧と入力を出す。読み取り専用)。本体と拡張の両方に入るソースは `apps/ios/Shared/`。XCUITest は `make ios-uitest`(Loopback)と `make ios-uitest-server`(Docker の実 gilkaxad)

契約は `protocol/`(OpenAPI と相互運用テストベクタ)で結ぶ。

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
make server-up           # server/compose.yaml を起動(server/.env が必要)
make server-fuzz         # FUZZ_PKG / FUZZ_TARGET で指定(既定は internal/auth の FuzzParseHeaders)
make server-fuzz-all     # Makefile の FUZZ_ALL の全ターゲットを FUZZ_ALL_TIME(既定 60s)ずつ回す
make protocol-validate   # OpenAPI の検証
make vectors-gen         # テストベクタの再生成
make vectors-check       # ベクタの一致・スキーマ・別経路での再検証
make interop-test        # Go の署名を Kotlin が検証し、その逆も行う + Docker の実 gilkaxad との結合(Docker が無ければ Skip)
make restore-interop-test # 復元後の再同期の結合(復元の宣言・攻撃 4 通り・家全体の被災。Docker が無ければ Skip)
make ios-xcframework     # shared/app を XCFramework(GkxApp)に書き出す
make ios-build           # xcodebuild build(IOS_DEST 既定は iPhone 17 シミュレータ)
make ios-test            # xcodebuild test
make ios-check           # apps/ios(本体と自動入力拡張)のハードコード色・URL 手入力欄・#if DEBUG の外からの LoopbackServer 参照・pbxproj の Team ID の検査
make ios-uitest          # XCUITest(Loopback の 7 シナリオ)
make ios-uitest-server   # XCUITest を Docker の実 gilkaxad で 5 シナリオ(導入・CRUD・オフライン復帰・キットで新端末登録・パスワード忘却の復旧。Docker が無ければ Skip。GKX_UITEST_ONLY で絞れる)
make ios-devices         # つながっている実機の UDID
make ios-spike-s3        # 実機で KDF のベンチ(IOS_DEVICE= IOS_TEAM=)。結果は GKX-S3 の行
make ios-spike-s2        # 実機で Secure Enclave の包みと無効化(STEP=1|2|3 IOS_DEVICE= IOS_TEAM=)
make ios-spike-s4        # 実機に入っている Debug ビルドを S-4 の計測の用意で起動(IOS_DEVICE= COUNT=。手順は docs/spikes/S-4.md)
make ci-lock-gradle      # CI 用。ロックファイルの再生成(差分判定は CI の git diff)
make ci-lock-go          # CI 用。go mod tidy

shared/crypto/native/build-libsodium.sh   # libsodium 1.0.22 の取得・検証・ビルド
./gradlew allTests                         # JVM と iOS シミュレータのテスト
./gradlew checkLayers checkLayersSelfTest :shared:crypto:checkNoPrimitivesOutsideCrypto :shared:crypto:checkNoPrimitivesSelfTest :shared:app:checkUseCaseImports   # = make shared-check-layers
./gradlew :shared:<m>:dependencies --write-locks   # ロック更新
```

## 技術スタック

詳細とバージョンは `project-config.md` §2 を参照する。

| カテゴリ | 技術 |
| -------- | ---- |
| サーバー | Go 1.26(イメージは 1.26.12)、`net/http`、SQLite(`modernc.org/sqlite`)、age(バックアップ暗号化)、`rsc.io/qr`、異常の通知メールは標準ライブラリの `net/smtp`(設定したときだけ。環境変数の一覧は `ops/setup.md` §2) |
| 共通部 | Kotlin 2.4.21(KMP)、libsodium 1.0.22(JVM は JNA、iOS は cinterop)、TOTP の HMAC は OS 標準(iOS は CommonCrypto、JVM は JCA。ADR-005)、Ktor、SQLDelight、Coroutines |
| iOS | SwiftUI、最小 iOS 17.0、XCFramework `GkxApp`(`apps/ios/scripts/build-gkx-framework.sh`)。署名の Team ID は手元だけの `apps/ios/Config/Local.xcconfig`(Git 管理外。雛形は `Local.xcconfig.example`)に置き、pbxproj には書かない |
| CI | `.github/workflows/ci.yml`。必須チェックは `server` / `shared-ios` / `lockfiles`。イメージの起動確認は `server-image-amd64`(x86_64)と `server-image-arm64`(公開リポジトリのみ)。シークレットと依存の脆弱性は `.github/workflows/security.yml` の `security-scan`(PR・main・週 1 回。必須チェックに入れない。除外の期限 `osv-scanner.toml` の `ignoreUntil` は 2027-02-28) |
| 契約 | OpenAPI 3(`protocol/openapi.yaml`)、テストベクタ(`protocol/vectors/`) |
| 配備 | Docker(gilkaxad と Tailscale サイドカーの 2 コンテナ。`server/compose.yaml`) |

## ルーティング

サーバー API(`protocol/openapi.yaml` が正)。認証方式の列は次の意味。

- **端末署名**: `X-GK-Device` / `X-GK-Ts` / `X-GK-Nonce` / `X-GK-Sig` を要求(既定)
- **招待トークン**: パスの `token` と本文の端末署名
- **本文の署名**: ヘッダ認証ではなく本文の `signature` を検証
- **なし**: 認証なし

全エンドポイント(`GET /v1/hello` を除く)は `X-GK-Proto` を要求する。現行版と一つ前を受理し、それ以外は 426。

| メソッド | パス | 認証 | 用途 |
| -------- | ---- | ---- | ---- |
| GET | `/v1/hello` | なし | 規約バージョンの交換 |
| POST | `/v1/invites/{token}/redeem` | 招待トークン | 招待による端末登録 |
| POST | `/v1/auth/challenge` | なし | ソルトと KDF パラメータの取得(未知のメンバーにも偽値を返す) |
| POST | `/v1/auth/enroll-device` | 本文の署名 | 新端末の登録 |
| POST | `/v1/auth/recovery-challenge` | なし | 復旧用のチャレンジと `recovery_wrap` の取得 |
| POST | `/v1/auth/recover` | 本文の署名(復旧コード由来) | パスワード忘却からの復旧 |
| GET | `/v1/restore-declaration` | 端末署名 | 現在の `restore_id` に対する復元の宣言(無ければ 404。署名の検証は端末) |
| GET | `/v1/me` | 端末署名 | 自分のメンバー情報 |
| PUT | `/v1/me/credentials` | 端末署名 + `current_auth_sig` | パスワードと復旧の資格情報の置き換え |
| GET | `/v1/sync` | 端末署名 | 変更の取得(カーソル方式) |
| PUT | `/v1/vaults/{vault_id}/items/{item_id}` | 端末署名 | アイテム版の作成(ベース版番号で競合を判定) |
| DELETE | `/v1/vaults/{vault_id}/items/{item_id}` | 端末署名 | アイテムの削除(tombstone) |
| GET | `/v1/vaults/{vault_id}/items/{item_id}/versions` | 端末署名 | 版の履歴 |
| POST | `/v1/admin/invites` | 端末署名(管理者) | 招待の発行 |
| POST | `/v1/admin/members/{member_id}/approve` | 端末署名(管理者) | メンバーの承認 |
| POST | `/v1/admin/devices/{device_id}/revoke` | 端末署名(管理者) | 端末の無効化 |
| POST | `/v1/admin/restore-declaration` | 端末署名(管理者) | 復元の宣言の登録(署名は検証せず保存。検証は端末) |
| GET | `/v1/admin/status` | 端末署名(管理者) | 運用状態(最後の復旧、最後のバックアップ、セルフチェック `self_check` の 4 項目と直し方を含む) |

## ストア一覧

| ストア | 責務 |
| ------ | ---- |
| サーバー `internal/store` | SQLite の接続管理(書き込み 1 接続、読み取りは別プール)、マイグレーション、クエリ。スキーマは `server/migrations/`(`0001_init.sql`、`0002_restore.sql`) |
| 共通部 `shared/storage`(LocalDb) | 端末のローカル DB(SQLDelight)。iOS の置き場は App Group `group.app.gilkaxa` のコンテナ(自動入力拡張と共有。ADR-018)。暗号文だけを保存し、アイテム版・保管庫・同期カーソル・オフライン送信キュー・復元の受け入れ状態(`restore_state` / `restore_orphan`)を持つ。スキーマは `Storage.sq` |
| 共通部 `shared/app`(PasskeyInbox) | 拡張で登録したパスキーの受け渡し領域(端末のデータの置き場の `passkey-inbox/<item_id>.json`。1 件 1 ファイル。個人保管庫の鍵でアイテムと同じ暗号。ADR-018 (f))。本体が解錠の直後と前面への復帰で保管庫へ取り込み、書けてから消す |
| 共通部 `shared/app`(LocalSyncStore) | 同期中の状態。`members` はメモリのみ(再起動で消える。未解決) |

サーバーの SQLite は 13 テーブル(`0001` の 12 + `0002` の `restore_declaration`)。

## 制約事項

- パスエイリアス: 該当なし(Go は `gilkaxa/server` モジュール、Kotlin は `gkx.*` パッケージ)
- E2E テスト: Docker の実 gilkaxad に Kotlin を通す結合(`make interop-test` / `make restore-interop-test`)。iOS の XCUITest は `make ios-uitest` と `make ios-uitest-server`
- Git Hooks: `project-config.md` §9 を参照

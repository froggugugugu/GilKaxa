# プロジェクト情報

## 概要

GilKaxa は家族向けのパスワード保管庫。M1 は次の 2 つで構成する。

- **サーバー** `server/`(Go 1.26、単一バイナリ `gilkaxad`)。SQLite に暗号文だけを保存する同期サーバー。Tailscale 上でだけ待ち受ける
- **共通部** `shared/`(Kotlin Multiplatform、JVM と iOS)。暗号コア・ドメイン・同期・ローカル DB

契約は `protocol/`(OpenAPI と相互運用テストベクタ)で結ぶ。iOS の UI は T50 以降で、M1 時点では未実装。

## コマンド

転記元は `project-config.md` §3。詳細な引数は Makefile の変数を参照する。

```bash
make check-layers        # UI から暗号への import + サーバー(Go)の依存方向(Docker の go list -deps。CI=true で Docker が無ければ失敗)
make shared-check-layers # shared/* の依存方向・暗号プリミティブの置き場・ユースケース間 import(Gradle)
make test-tools          # tools/ のテスト
make server-test         # go test ./...(Docker)
make server-vet          # go vet + govulncheck(Docker)
make server-build        # dist/gilkaxad-linux-{amd64,arm64}
make server-image        # buildx で amd64 / arm64 のイメージ
make server-up           # server/compose.yaml を起動(server/.env が必要)
make server-fuzz         # FUZZ_PKG / FUZZ_TARGET で指定(既定は internal/auth の FuzzParseHeaders)
make protocol-validate   # OpenAPI の検証
make vectors-gen         # テストベクタの再生成
make vectors-check       # ベクタの一致・スキーマ・別経路での再検証

shared/crypto/native/build-libsodium.sh   # libsodium 1.0.22 の取得・検証・ビルド
./gradlew allTests                         # JVM と iOS シミュレータのテスト
./gradlew checkLayers checkLayersSelfTest :shared:crypto:checkNoPrimitivesOutsideCrypto :shared:crypto:checkNoPrimitivesSelfTest :shared:app:checkUseCaseImports   # = make shared-check-layers
./gradlew :shared:<m>:dependencies --write-locks   # ロック更新
```

## 技術スタック

詳細とバージョンは `project-config.md` §2 を参照する。

| カテゴリ | 技術 |
| -------- | ---- |
| サーバー | Go 1.26、`net/http`、SQLite(`modernc.org/sqlite`)、age(バックアップ暗号化)、`rsc.io/qr` |
| 共通部 | Kotlin 2.4.21(KMP)、libsodium 1.0.22(JVM は JNA、iOS は cinterop)、Ktor、SQLDelight、Coroutines |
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
| GET | `/v1/me` | 端末署名 | 自分のメンバー情報 |
| PUT | `/v1/me/credentials` | 端末署名 + `current_auth_sig` | パスワードと復旧の資格情報の置き換え |
| GET | `/v1/sync` | 端末署名 | 変更の取得(カーソル方式) |
| PUT | `/v1/vaults/{vault_id}/items/{item_id}` | 端末署名 | アイテム版の作成(ベース版番号で競合を判定) |
| DELETE | `/v1/vaults/{vault_id}/items/{item_id}` | 端末署名 | アイテムの削除(tombstone) |
| GET | `/v1/vaults/{vault_id}/items/{item_id}/versions` | 端末署名 | 版の履歴 |
| POST | `/v1/admin/invites` | 端末署名(管理者) | 招待の発行 |
| POST | `/v1/admin/members/{member_id}/approve` | 端末署名(管理者) | メンバーの承認 |
| POST | `/v1/admin/devices/{device_id}/revoke` | 端末署名(管理者) | 端末の無効化 |
| GET | `/v1/admin/status` | 端末署名(管理者) | 運用状態(最後の復旧などを含む) |

## ストア一覧

| ストア | 責務 |
| ------ | ---- |
| サーバー `internal/store` | SQLite の接続管理(書き込み 1 接続、読み取りは別プール)、マイグレーション、クエリ。スキーマは `server/migrations/0001_init.sql` |
| 共通部 `shared/storage`(LocalDb) | 端末のローカル DB(SQLDelight)。暗号文だけを保存し、アイテム版・保管庫・同期カーソル・オフライン送信キューを持つ。スキーマは `Storage.sq` |
| 共通部 `shared/app`(LocalSyncStore) | 同期中の状態。`members` はメモリのみ(再起動で消える。未解決) |

サーバーの SQLite は 12 テーブル(`auth_challenge` を含む)。

## 制約事項

- パスエイリアス: 該当なし(Go は `gilkaxa/server` モジュール、Kotlin は `gkx.*` パッケージ)
- E2E テスト: 該当なし(M1 はサーバー + KMP。iOS UI と E2E は T50 以降)
- Git Hooks: `project-config.md` §9 を参照

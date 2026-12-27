# アーキテクチャ: GilKaxa(家庭の自宅サーバーを保管庫とする E2E 暗号化パスワードマネージャ)

> 生成元: `docs/prd/PRD_GilKaxa.md`(Approved、決定事項 Q-01〜Q-14 反映済み)、`input/GilKaxa_docs/GilKaxa_design.md`
> 生成日: 2026-11-28
> ステータス: Approved(ゲート 2 通過。A-01 決定を反映済み)
> 範囲: M1(サーバー最小版 + iPhone 最小版 + 共通部)を詳細に、M2 / M3 は拡張点として記述する。本書の「決定」は PRD の決定事項と設計書「決定事項」に基づく。それ以外の判断は【仮定】と明記し、M1 のスパイクで検証する。
> 改訂: 2026-11-28 改訂(Phase 4、FR-009 の復旧コード)。FR-009(リカバリーキットだけで復旧)を満たすため、復旧コード RC を足した(付録 A.2a / A.3 / A.4 / C / D、§8.1)。
> 注: 本書は設計であり、`docs/` と `project-config.md` は変更していない(採用後に実装タスクが反映する)。

## 1. アーキテクチャ概要

### 1.1 設計方針

- **復号は端末だけ**。サーバーと Tailscale は暗号化されたバイト列と最小限のメタデータしか見ない(PRD NFR-002)。
- **共通部(KMP)に暗号・鍵階層・同期エンジン・データモデルを閉じ込める**。UI・自動入力・端末鍵保護だけが OS ネイティブ。暗号処理は 1 か所で書き、公式テストベクタで検証する(NFR-001)。
- **サーバーは薄く保つ**(P2: 攻撃面の小ささ)。Web 画面なし、HTTP API は暗号化 blob の保存・配信・版管理・アクセス制御(メンバー / 役割)だけ。サーバーは libsodium を必要とせず、Go 標準ライブラリの署名検証だけで動く。
- **サーバーが版の順序を決める(時計に依存しない LWW)**。衝突の検出はベース版番号の比較(Q-01)。端末時計のずれで結果が変わらない(決定論、NFR-010)。
- **暗号の独自実装をしない**。libsodium(Argon2id / X25519 / XChaCha20-Poly1305 / Ed25519 / BLAKE2b)を使う。libsodium が持たない HMAC-SHA1(TOTP)と P-256 ECDSA(パスキー ES256)は OS 標準の暗号 API を使う(ADR-005)。
- **鍵の階層を 1 本にする**。個人保管庫も共有保管庫も「保管庫の鍵を各メンバーの公開鍵で包む」同じ仕組みで扱い、コード経路を増やさない。
- 過剰設計を避ける。M2 / M3 の要素は拡張点を決めるだけで、M1 には入れない。

### 1.2 システム構成図

```mermaid
flowchart LR
  subgraph Phone[iPhone]
    App[SwiftUI アプリ] --> Shared[shared KMP<br/>crypto / domain / sync / storage]
    AF[AutoFill 拡張] --> Shared
    Shared --> SE[Secure Enclave<br/>端末鍵 P-256]
    Shared --> LDB[(ローカル DB<br/>暗号文のまま)]
  end
  subgraph Home[自宅 Linux サーバー Docker compose]
    TS[tailscale コンテナ<br/>tailnet に参加]
    GK[gilkaxad Go<br/>HTTPS API + SQLite]
    TS --- GK
    GK --> DB[(SQLite WAL<br/>暗号文 + メタデータ)]
    GK --> BK[(暗号化バックアップ<br/>age 公開鍵宛て)]
  end
  Phone <-->|WireGuard tailnet + TLS 証明書指紋固定| TS
  Admin[管理者の保管<br/>age 秘密鍵 / リカバリーキット] -.サーバーに置かない.- BK
```

- ホストのポートは公開しない。`gilkaxad` は `tailscale` コンテナとネットワーク名前空間を共有し、tailnet からのみ到達できる(§12、ADR-007)。
- M3 で Mac アプリ、Android アプリ、Mac の Chrome 拡張(Mac アプリとだけ通信)が加わる。

### 1.3 主要な設計判断

| # | 判断事項 | 決定内容 | 理由 |
| - | -------- | -------- | ---- |
| 1 | 鍵導出 | マスターパスワード + シークレットキーを Argon2id と BLAKE2b で束ねたアカウント鍵(2SKD 方式)。サーバーにはパスワード検証子を置かず、アカウント認証用の Ed25519 公開鍵だけ登録する | サーバーの全データを奪われても、128 ビットのシークレットキー無しではオフライン推測できない(付録 A) |
| 2 | 端末のハードウェア保護 | Secure Enclave の P-256 鍵で端末秘密(32 バイト)を ECIES 包みにする。X25519 / Ed25519 の秘密鍵は包んだ状態で端末に置く | Secure Enclave は P-256 しか扱えないため(【仮定】公式確認は M1 スパイク。付録 A.6) |
| 3 | データ暗号 | アイテムは保管庫の鍵で XChaCha20-Poly1305(AD に保管庫 ID・アイテム ID・版を結合) | サーバーによる入れ替え・版の付け替えを検出できる |
| 4 | 共有 | 保管庫の鍵を各メンバーの X25519 公開鍵で `crypto_box_seal` | 設計書どおり。メンバー除外は鍵の世代を上げて再配布 |
| 5 | メンバーの公開鍵の信頼 | 管理者の Ed25519 署名鍵を家族の信頼の起点にし、メンバーの公開鍵を管理者が署名する(招待時に対面 QR で固定) | 悪意あるサーバーが共有時に公開鍵をすり替える攻撃を防ぐ(脅威 T-06) |
| 6 | 同期 | サーバー採番の版とカーソルによる REST。衝突はベース版番号の比較(409)。M1 は LWW(再投稿)、M2 で両方保持 | Q-01 決定。時計に依存せず決定論 |
| 7 | 家族リカバリーの 2 断片 | 2-of-2 XOR 分割。承認者の断片は承認者の公開鍵で包んでサーバーに預け、サーバーの断片は 48 時間後かつ承認 QR 後にだけ渡す | 2-of-2 は XOR が情報理論的に十分で、実装が小さい(ADR-004) |
| 8 | サーバーの実装 | Go 単一バイナリ、SQLite(純 Go ドライバ、CGO なし)、標準ライブラリ中心 | ARM64 / x86_64 の両方を簡単にビルド。攻撃面と依存の最小化 |
| 9 | サーバーのバックアップ暗号 | `age`(X25519 宛先)。サーバーは公開鍵だけ持ち、秘密鍵は管理者が別保管 | Q-09 決定。サーバー侵害でバックアップも読まれない |
| 10 | 通信規約の互換 | `X-GK-Proto` ヘッダ + `/v1/hello`。サーバーは現行と一つ前を受理 | FR-013 / NFR-009 |

## 2. 技術スタック

「決定」は PRD / 設計書で決定済み。「【仮定】」は本書の提案で、M1 のスパイク(§13.5)で検証する。

| カテゴリ | 技術 | バージョン | 選定理由 |
| -------- | ---- | ---------- | -------- |
| 共通部の言語 | Kotlin Multiplatform(決定) | Kotlin 2.x、Gradle wrapper で固定【仮定】 | 暗号・同期・データモデルを共通化(設計書決定) |
| iOS / Mac UI | SwiftUI + AutoFill 拡張(決定) | iOS 17 以降 / macOS 14 以降(Q-07) | パスキー提供 API が iOS 17 以降 |
| Android UI | Jetpack Compose(決定) | Android 14 以降 | Credential Manager の提供アプリ |
| 暗号 | libsodium(決定) | 1.0.18 以降、バージョン固定 | 独自実装なし(NFR-001) |
| libsodium の KMP バインディング | ionspin は採用しない。iOS は libsodium 1.0.22 の公式 tarball(minisign 検証、sha256 固定)を自前でビルドして cinterop で静的リンクし、JVM は同じソースの共有ライブラリを JNA 5.19.1 で呼ぶ(ADR-002、決定。2026-11-28 改訂(Phase 4 で確定)) | libsodium 1.0.22、JNA 5.19.1 | 根拠は `docs/spikes/S-1.md`、`S-1b.md` |
| HMAC-SHA1(TOTP) | OS 標準 API(iOS CommonCrypto / CryptoKit、Android `javax.crypto.Mac`)【仮定】 | OS 同梱 | libsodium は HMAC-SHA1 を持たない。自前実装を避ける(ADR-005) |
| P-256 ECDSA(パスキー ES256) | OS 標準 API(iOS CryptoKit `P256.Signing`、Android `java.security`)【仮定】 | OS 同梱 | libsodium は P-256 を持たない |
| ローカル DB | SQLDelight(SQLite)+ 暗号文のまま保存【仮定】 | 固定 | KMP で iOS / Android / Mac を共通化。DB 全体の暗号化は不要(中身は暗号文)。検索用の平文インデックスは端末内メモリで作る |
| HTTP クライアント | Ktor Client(Darwin / OkHttp エンジン)【仮定】 | 固定 | KMP 標準。証明書指紋固定はエンジン別の拡張点で実装 |
| シリアライズ | kotlinx.serialization(JSON)【仮定】 | 固定 | デバッグしやすさを優先(ADR-006) |
| サーバーの言語 | Go(決定) | Go 1.26.12(イメージ `golang:1.26.12-bookworm`。2026-11-28 改訂(Phase 4 で確定)。2026-12-19 に 1.26.11 から更新 = net/http の GO-2026-7052) | 単一バイナリ、ARM64 / x86_64 を配布(決定) |
| サーバーのストア | SQLite(WAL)、純 Go ドライバ `modernc.org/sqlite`(ADR-009、決定) | v1.63.0(SQLite 3.54.1)。2026-11-28 改訂(Phase 4 で確定) | CGO 不要でマルチアーキのビルドが簡単。バックアップは SQLite のオンラインバックアップ。根拠は `docs/spikes/S-5.md` |
| サーバーの署名検証 | Go 標準 `crypto/ed25519` | 標準 | libsodium 不要で攻撃面を小さくする |
| バックアップ暗号 | `filippo.io/age`(X25519 宛先)【仮定】 | 固定 | 公開鍵だけをサーバーに置ける |
| ネットワーク | Tailscale(決定): `tailscale/tailscale` コンテナを sidecar として compose に同梱 | イメージを digest で固定 | 公式のコンテナ手順(`TS_AUTHKEY` / `TS_STATE_DIR` / `TS_SERVE_CONFIG`)。Tailnet Lock と ACL は手順書で設定(FR-030) |
| コンテナ配布 | Docker + buildx(linux/arm64, linux/amd64)、GHCR、cosign 署名【仮定】 | 固定 | FR-040。署名手順は M3 のスパイクで確認 |
| ビルド | Gradle(KMP)、Xcode(iOS / Mac)、`make` + Docker(サーバー) | Gradle wrapper で固定 | §13 |
| テスト | Kotlin: kotlin.test(commonTest)、Swift: XCTest / XCUITest、Go: `go test`、サーバー結合: Docker compose | — | §10 |

## 3. レイヤー構成

### 3.1 レイヤー定義

共通部とアプリのレイヤー(上位 → 下位):

| レイヤー | 責務 | 依存可能な対象 |
| -------- | ---- | -------------- |
| L5 UI / 拡張(`apps/*`) | 画面、AutoFill / パスキー拡張、OS との橋渡しの呼び出し | L4 のみ |
| L4 アプリケーション(`shared/app`) | ユースケース(導入・解錠・アイテム操作・共有・取り込み・家族リカバリー)、状態(`StateFlow`)。パッケージの位置づけ(2026-11-28 改訂(レビュー指摘)): `onboarding` / `vault` / `admin` がユースケース。`device` と `common` はユースケースではない共有の土台 | L3、L2、L1、L0(`build.gradle.kts` の `allowedProjectDeps` と一致) |
| L3 同期・永続(`shared/sync`, `shared/storage`) | 同期エンジン、ローカル DB、オフラインキュー、API クライアント | L2、L1、L0 |
| L2 ドメイン(`shared/domain`) | 鍵階層、保管庫、アイテム、履歴、権限、競合ルールなど純粋なロジック | L1、L0 |
| L1 暗号コア(`shared/crypto`) | libsodium ラッパー、鍵導出、AEAD、封印ボックス、署名、コーデック。純粋関数 | L0 |
| L0 プラットフォーム抽象(`shared/platform`、`expect/actual`) | 端末鍵の保管、OS 暗号(HMAC-SHA1 / ES256)、乱数、時計、ファイル、HTTP エンジン | OS API のみ |

サーバー(`server/`)は共通部に依存しない。契約は `protocol/`(OpenAPI + テストベクタ)で結ぶ。

| レイヤー(サーバー) | 責務 | 依存可能な対象 |
| -------------------- | ---- | -------------- |
| `cmd/gilkaxad` | 起動・設定・配線 | 下記すべて |
| `internal/api` | HTTP ハンドラ、署名認証ミドルウェア、バージョン交換 | service、auth、store(型の参照のみ。2026-11-28 改訂(レビュー指摘)) |
| `internal/service` | 同期・メンバー・保管庫・リカバリーのルール(アクセス制御、版管理) | store |
| `internal/auth` | デバイス署名の検証、リプレイ防止、レート制限 | store |
| `internal/store` | SQLite スキーマ、マイグレーション、クエリ | — |
| `internal/ops` | バックアップ、セルフチェック、ログ保持、証明書管理 | store |

### 3.2 依存方向ルール(禁止事項)

- 上位 → 下位の一方向のみ。L1(暗号コア)から L2 以上へ依存しない。
- UI(L5)から libsodium・暗号コア(L1)・ストレージ(L3)を直接呼ばない。必ず L4 を経由する。
- 暗号処理を `shared/crypto` 以外に書かない。TOTP の HMAC と ES256 も `shared/crypto` のインターフェースを経由し、実体は L0 の `actual` に置く。
- 機能モジュール(`shared/app` 内のユースケース)間の直接依存を禁止し、共有する型は `shared/domain` に置く。2026-11-28 改訂(レビュー指摘): ユースケース(`onboarding` / `vault` / `admin`)間の直接 import は Gradle タスク `:shared:app:checkUseCaseImports` が禁止する。`device` と `common` は共有の土台で、ユースケースから import してよい。
- サーバーは復号に必要な鍵・平文を扱うコードを持たない(`internal/*` に libsodium・AEAD 復号・パスワード関連の依存を入れない)。
- Chrome 拡張(M3)は鍵・復号ロジックを持たない。Mac アプリとの通信プロトコルの実装だけを持つ。
- 2026-11-28 改訂(レビュー指摘): `internal/api` → `internal/store` は**型(構造体・定数・エラーの判定)の参照に限り可。クエリの呼び出し(`Queries` / `st.R` / `st.Update` など)は不可**。クエリは service を経由する。`internal/service` は `api` / `ops` / `auth` に依存しない(乱数源などは `cmd/gilkaxad` から注入する)。
- 循環依存の禁止。

### 3.3 検証方法

| 対象 | 検証 | 実行場所 |
| ---- | ---- | -------- |
| KMP のモジュール依存 | Gradle の `dependencies` と `shared/*/build.gradle.kts` の `api` / `implementation` を静的に検査するテスト(例: 禁止モジュールへの依存があれば失敗する Gradle タスク `checkLayers`)【仮定】 | Gradle(JDK 導入後) |
| UI から暗号への直接参照 | `apps/**` に `sodium` / `shared.crypto` の import がないことを `grep` で検査するスクリプト `tools/check-layers.sh` | シェル(導入不要) |
| サーバーの依存方向 | `tools/check-layers.sh` が `go list -deps` で §3.1 の表に反する import を検査する(2026-11-28 前倒し)。api → store の「型のみ」は機械的に区別しにくいので対象外 | Docker(golang イメージ) |
| サーバーに復号の手段がないこと | libsodium バインディングを依存に含めない。`golang.org/x/crypto/nacl` は `nacl/box`(とその内部の `nacl/secretbox`)だけを許し、import してよいのは `server/internal/auth/family_seal.go`(家族リカバリーのサーバーの断片を、要求の一時公開鍵宛てに匿名の封 `SealAnonymous` で封じる処理。ADR-004 の 2026-12-25 人間の決定 I-1)だけ。そのファイルは封じるだけで、開く側(`Open` 系)・鍵の生成・`secretbox` を呼ばない。テスト `TestNoNaClOrLibsodiumInDeps`(`server/internal/api/noleak_test.go`)が依存とソースの両方で検査する(2026-12-25 改訂) | Docker |
| 循環依存 | Go はコンパイラが拒否。Gradle は循環をビルドエラーにする | — |

## 4. ディレクトリ構成

monorepo。既存のハーネス(`.agents/` `.claude/` `docs/` `output/` `input/`)はそのまま残し、ソースを下記に追加する。`output/` と `input/` は手元の作業用でリポジトリでは管理しない(2026-12-01 改訂)。

```text
GilKaxa/
├── server/                      # Go 同期サーバー(単一バイナリ)
│   ├── cmd/gilkaxad/            # エントリポイント
│   ├── internal/
│   │   ├── api/                 # HTTP ハンドラ・署名認証・バージョン交換
│   │   ├── service/             # 同期・メンバー・保管庫・リカバリーのルール
│   │   ├── auth/                # デバイス署名検証・リプレイ防止・レート制限
│   │   ├── store/               # SQLite・マイグレーション(前進のみ)
│   │   └── ops/                 # バックアップ・セルフチェック・ログ保持・証明書
│   ├── migrations/              # SQL(番号付き、前進のみ)
│   ├── Dockerfile               # マルチステージ、静的リンク、nonroot
│   ├── compose.yaml             # gilkaxad + tailscale sidecar
│   ├── .env.example             # 管理者が編集する .env の雛形
│   └── scripts/                 # 初期設定(QR 表示・セルフチェック)
├── shared/                      # Kotlin Multiplatform 共通部
│   ├── crypto/                  # L1: libsodium ラッパー・鍵導出・AEAD・封印・署名
│   ├── domain/                  # L2: 鍵階層・保管庫・アイテム・履歴・権限・競合ルール
│   ├── storage/                 # L3: ローカル DB(SQLDelight)・オフラインキュー
│   ├── sync/                    # L3: 同期エンジン・API クライアント・規約バージョン
│   ├── app/                     # L4: ユースケース・状態
│   ├── platform/                # L0: expect/actual(端末鍵・OS 暗号・乱数・HTTP エンジン)
│   └── testvectors/             # 公式テストベクタ(Argon2id / X25519 / TOTP 等)と相互運用ベクタ
├── apps/
│   ├── ios/                     # SwiftUI アプリ + AutoFill / パスキー拡張(M1 は最小)
│   ├── macos/                   # M3: iOS から展開
│   ├── android/                 # M3: Jetpack Compose
│   └── extensions/chrome/       # M3: Mac の Chrome 拡張(鍵を持たない)
├── protocol/                    # サーバーとアプリの契約
│   ├── openapi.yaml             # HTTP API 定義(通信規約バージョン付き)
│   └── vectors/                 # 署名・封印・版管理の相互運用テストベクタ(Kotlin と Go が共有)
├── ops/                         # 運用手順書(Tailscale / バックアップ / 復旧 4 種)
├── tools/                       # 依存方向チェック等のスクリプト
├── Makefile                     # Docker 経由のサーバービルド・テスト等のコマンド集
├── docs/ output/ input/ .agents/ .claude/   # 既存(ハーネス)
└── LICENSE                      # MIT
```

## 5. モジュール設計

### 5.1 機能モジュール一覧

| モジュール | 責務 | 主要コンポーネント | 依存ストア / 資源 | 主な FR | MS |
| ---------- | ---- | ------------------ | ----------------- | ------- | -- |
| `shared/crypto` | 暗号プリミティブ、鍵導出(2SKD)、AEAD、封印、署名、シークレットキーの書式 | `Kdf`, `Aead`, `SealedBox`, `Signer`, `SecretKeyCodec` | libsodium | FR-003 | M1 |
| `shared/domain` | 鍵階層、保管庫、アイテム、履歴、権限、競合ルール | `KeyHierarchy`, `Vault`, `Item`, `ItemVersion`, `ConflictPolicy` | — | FR-004 / 006 / 008 | M1 |
| `shared/platform` | 端末鍵(Secure Enclave / Keystore)、OS 暗号、乱数、HTTP エンジン、時計 | `DeviceKeyStore`, `OsCrypto`, `HttpEngine` | OS | FR-005 | M1 |
| `shared/storage` | ローカル DB、オフラインキュー、カーソル | `LocalDb`, `OutboxQueue` | SQLite | FR-007 | M1 |
| `shared/sync` | 同期エンジン、署名付き API クライアント、規約バージョン交換、証明書指紋固定 | `SyncEngine`, `ApiClient`, `ProtocolNegotiator`, `PinnedTls` | `storage`, `crypto` | FR-002 / 007 / 013 | M1 |
| `shared/app/onboarding` | 招待 QR、アカウント作成、リカバリーキット、新端末登録 | `EnrollUseCase`, `RecoveryKit` | 上記 | FR-009 / 010 | M1 |
| `shared/app/vault` | アイテム CRUD、履歴、ゴミ箱、検索、タグ | `ItemRepository`, `SearchIndex` | 上記 | FR-006 / 025 / 026 | M1(CRUD)/ M2 |
| `shared/app/admin` | 家族・端末の管理、サーバー状態 | `MemberAdmin`, `DeviceAdmin` | 上記 | FR-011 / 028 | M1 / M2 |
| `shared/app/sharing` | 共有保管庫、権限、メンバー除外、鍵の世代更新 | `VaultSharing`, `KeyRotation` | 上記 | FR-020 / 021 / 022 | M2 |
| `shared/app/familyrecovery` | 家族リカバリー | `RecoverySplit`, `RecoveryRequest` | 上記 | FR-023 | M2 |
| `shared/app/importer` | CXP / CSV / 1PUX の変換、重複まとめ | `CxfMapper`, `Deduper` | 上記 | FR-027 / 037 | M2 / M3 |
| `shared/app/totp` | TOTP 生成 | `Totp` | `OsCrypto`(HMAC) | FR-016 | M2 |
| `shared/app/passkey` | パスキーの生成・署名 | `PasskeyService` | `OsCrypto`(ES256) | FR-017 / 033 | M2 / M3 |
| `server/internal/*` | §3.1 のとおり | — | SQLite | FR-001 / 002 / 012 / 013 / 028 / 029 | M1〜 |

### 5.2 モジュール間連携

- UI は L4 のユースケースだけを呼び、`StateFlow` を購読する。
- 同期エンジンは `OutboxQueue`(未送信の変更)と `sync cursor` を持ち、オンライン時に pull → 適用 → push の順で動く。
- AutoFill 拡張は同じ `shared` を別プロセスで読み込み、ローカル DB(App Group コンテナ)と端末鍵(共有キーチェーンのアクセスグループ)を参照する。拡張プロセスは Argon2id を実行しない(メモリ制限【仮定】)。パスワードからの鍵導出はメインアプリだけが行い、日常の解錠は Face ID + 端末鍵で行う。
- サーバーとの契約変更は `protocol/openapi.yaml` と `protocol/vectors/` を先に更新し、Kotlin と Go の両方のテストで検証する。

## 6. 状態管理設計

### 6.1 ストア一覧

Web 前提の「ストア」を、端末内の永続データとメモリ内の状態に読み替える。

| ストア | 責務 | 永続化 | ストレージキー / 場所 |
| ------ | ---- | ------ | --------------------- |
| LocalDb | 暗号化されたまま保管庫・メンバーシップ・アイテム・履歴を全保持 | あり | iOS: App Group コンテナの SQLite ファイル |
| DeviceSecrets | 端末鍵(Secure Enclave の P-256 鍵)と、それで包んだ端末秘密・X25519 秘密鍵・端末署名鍵 | あり | iOS: Keychain(アクセスグループ共有) |
| ServerPin | サーバー URL、証明書の SPKI 指紋、サーバー ID | あり | Keychain |
| SyncState | 同期カーソル、最終同期時刻、規約バージョン | あり | LocalDb 内テーブル |
| OutboxQueue | 未送信の変更(オフライン編集) | あり | LocalDb 内テーブル |
| UnlockedSession | 解錠後の鍵(個人秘密鍵、保管庫の鍵)と復号済みの検索インデックス | なし(メモリのみ、自動ロックで破棄) | メモリ |
| UiState | 画面ごとの状態 | なし | メモリ |

### 6.2 永続化方針

- ローカル DB にはサーバーと同じ暗号文を保存する。平文は `UnlockedSession` のメモリだけに存在し、ロック・バックグラウンド移行(設定時間後)で破棄する。
- 端末の鍵は Secure Enclave(Android は Keystore の StrongBox)を使う。包まれた秘密のブロブは Keychain に保存する。
- スキーマには `schema_version` を持たせ、変更は前進みのマイグレーションのみ(NFR-009)。実行前にローカル DB を複製する。
- 保存値と表示値を分離する(例: カード番号はフル値を保存し、マスクは表示層のみ)。
- ゴミ箱と履歴は 30 日で削除(Q-03)。サーバー側のジョブとクライアントの両方で、現行値と直前版は残す。

### 6.3 ストア間の参照ルール

- 暗号文の読み書きは `LocalDb` と `OutboxQueue` だけが行う。復号は L2 の `KeyHierarchy` が `UnlockedSession` の鍵で行う。
- `DeviceSecrets` を読めるのは `shared/platform` の `DeviceKeyStore` だけ。上位層は `unlock()` の結果(`UnlockedSession`)しか受け取らない。
- 同期エンジンは復号を行わない(暗号文と版番号だけで動く)。そのため AutoFill 拡張がロック中でも同期は維持できる。

## 7. データフロー

### 7.1 データの流れ

アイテム保存(オンライン):

```mermaid
sequenceDiagram
  participant UI as UI
  participant UC as L4 ItemRepository
  participant D as L2 KeyHierarchy
  participant DB as LocalDb / Outbox
  participant SE as SyncEngine
  participant S as gilkaxad
  UI->>UC: 保存(平文アイテム)
  UC->>D: 保管庫の鍵で暗号化(AD=保管庫ID・アイテムID・版)
  D-->>UC: 暗号文
  UC->>DB: 暗号文 + base_version を LocalDb と Outbox に保存
  SE->>S: PUT /v1/vaults/{v}/items/{i}(署名付き、base_version)
  alt base_version が最新
    S-->>SE: 200 新しい版・seq
  else 衝突
    S-->>SE: 409 最新版の暗号文
    SE->>UC: 衝突を通知(M1: 最新の上に再投稿 = LWW、M2: 両方保持して選択)
  end
```

導入(家族の端末): 招待 QR(サーバー URL・証明書指紋・招待トークン・管理者の署名公開鍵)→ 接続先を固定 → マスターパスワード決定 → シークレットキー生成 → 鍵導出 → 鍵生成・登録 → リカバリーキット保存確認 → 管理者が公開鍵の指紋を確認して署名(承認)。詳細は付録 A.4。

### 7.2 バリデーション戦略

| 層 | 検証 |
| -- | ---- |
| UI | 入力の形式(URL、必須項目)。フィードバック用のみ。信頼境界ではない |
| L4 / L2 | アイテム本文のスキーマ検証(種類別)、権限(見るだけの編集拒否)、鍵の世代の整合 |
| 同期(受信) | サーバーからの暗号文は AEAD の検証に失敗したらその版を破棄して警告する。版番号の逆行(ロールバック)を検出したら警告 |
| サーバー | リクエスト署名・タイムスタンプ・ノンス、サイズ上限、メンバー / 役割、`base_version`、規約バージョン。本文の中身は検証しない(暗号文のため) |
| 取り込み(M2) | CXF / CSV / 1PUX は信頼しない入力として扱い、サイズ・深さ・文字コードを制限して変換。ファジングを CI に入れる(FR-044) |

## 8. ルーティング設計

Web 画面を持たないため URL ルーティングは存在しない。サーバー API とアプリ内ナビゲーションの 2 種を示す。

### 8.1 サーバー API(M1)

すべて `https://<server>/v1/...`。`X-GK-Proto` ヘッダ必須(`/v1/hello` を除く)。署名認証の詳細は付録 B.1。

| メソッド パス | 認証 | 機能 |
| ------------- | ---- | ---- |
| `GET /v1/hello` | なし | 規約バージョン・最小サポート版・サーバー ID・サーバー版を返す(FR-013) |
| `POST /v1/invites/{token}/redeem` | 招待トークン | 新メンバーの登録(公開鍵・アカウント認証公開鍵・暗号化済み秘密鍵・端末公開鍵。管理者の招待では `admin_sign_wrap` も)(FR-010) |
| `POST /v1/auth/challenge` | なし | challenge・`kdf_salt`・`kdf_params` を返す(署名の前に AK を導出する必要があるため。未知のメンバーには偽ソルト)(FR-014) |
| `POST /v1/auth/enroll-device` | アカウント認証署名 | 新端末の登録(マスターパスワード + シークレットキーでの再ログイン)(FR-014) |
| `POST /v1/auth/recovery-challenge` | なし | 復旧のチャレンジと `recovery_wrap` を返す(未知のメンバーにも同形式で応答し存在を隠す)(FR-009) |
| `POST /v1/auth/recover` | 復旧署名(`K_rc_auth`) | リカバリーキットだけで復旧: 新端末の登録と新しいパスワードの資格情報への置き換えを同一トランザクションで行う(FR-009) |
| `GET /v1/me` | 端末署名 | 自分のメンバー情報、暗号化された個人秘密鍵、役割 |
| `PUT /v1/me/credentials` | 端末署名 + `current_auth_sig`(現在のパスワードの証明) | 資格情報の置き換え(通常のパスワード変更)と復旧コードの作り直し(どちらか一方でも可)。盗まれた解錠済みの端末から書き換えられないよう、現在の `account_auth` 鍵の署名を必須にする(2026-11-28 改訂、PJM 判断) |
| `GET /v1/sync?since=<cursor>` | 端末署名 | 変更の取得(保管庫、メンバーシップ、アイテム版、tombstone) |
| `PUT /v1/vaults/{v}/items/{i}` | 端末署名 | アイテムの新しい版を追加(`base_version`)。409 で衝突を返す |
| `DELETE /v1/vaults/{v}/items/{i}` | 端末署名 | tombstone 版を追加(ゴミ箱) |
| `GET /v1/vaults/{v}/items/{i}/versions` | 端末署名 | 履歴の取得 |
| `GET /v1/restore-declaration` | 端末署名 | 現在の `restore_id` に対する管理者の「復元の宣言」を取得(無ければ 404)。端末が署名を検証する(付録 B.3a) |
| `POST /v1/admin/invites` | 管理者の端末署名 | 招待トークンの発行 |
| `POST /v1/admin/members/{m}/approve` | 管理者の端末署名 | 公開鍵への管理者署名を登録(承認) |
| `POST /v1/admin/devices/{d}/revoke` | 管理者の端末署名 | 端末の無効化(FR-011) |
| `POST /v1/admin/restore-declaration` | 管理者の端末署名 | サーバーを復元したことの宣言(管理者署名鍵の署名付き)を登録。サーバーは自分の `meta` との一致だけを確かめ、署名は検証しない(付録 B.3a) |
| `GET /v1/admin/status` | 管理者の端末署名 | セルフチェック結果・バックアップ状況・直近の復旧(`last_recovery`: member_id / device_id / 時刻。2026-11-28 改訂、人間決定: 復旧に承認は要らず管理者に通知する)(M2 で拡張) |

(2026-11-28 改訂(Phase 4 で確定): `/v1/auth/challenge` は認証なし。`/v1/auth/*` と redeem はレート制限の対象。)

(2026-11-28 改訂(Phase 4、FR-009 の復旧コード): redeem は `recovery_wrap` と `recovery_auth_pk` を必須にする。`recovery-challenge` と `recover` は IP 単位とメンバー単位の両方で他より厳しくレート制限する【仮定】: IP 単位で 10 分あたり 10 回、メンバー単位で `recover` の失敗 5 回 / 1 時間。`recover` の失敗は、未知のメンバー・署名不正・チャレンジの期限切れ / 使用済みのいずれも `401` `bad_signature` の 1 種類にする。契約は `protocol/openapi.yaml` が正で、サーバーとクライアントの実装は T16 / T36 の拡張で行う。)

(2026-11-28 改訂(レビュー指摘、復元の宣言): `GET /v1/hello` と `GET /v1/sync` の応答に `restore_epoch` / `restore_id` / `restore_declared` を、`GET /v1/admin/status` に `restore`(`restore_id` / `base_restore_id` / `head_seq` / `restored_at` / `declared`)を足す。上の表の 2 行とあわせて契約は `protocol/openapi.yaml` が正で、実装は タスク T70〜T77。)

M2: `/v1/vaults`(作成・メンバー追加)、`/v1/vaults/{v}/rotate`(鍵の世代更新)、`/v1/recovery/*`(家族リカバリー)。M3: `/v1/admin/cert-rotation`(証明書更新)。

### 8.2 アプリ内ナビゲーション(M1 の iPhone)

| 画面 | 機能 | 該当 FR |
| ---- | ---- | ------- |
| `Onboarding`(QR 読み取り → パスワード → キット保存) | 導入 | FR-002 / 009 / 010 |
| `Unlock` | Face ID 解錠 | FR-005 |
| `ItemList` + 検索欄 | 一覧・検索 | FR-006 |
| `ItemDetail` / `ItemEdit` | 閲覧・編集 | FR-006 |
| `SyncStatus`(常時表示のバー) | 同期済み / オフライン | FR-007 |
| `Admin`(管理者のみ: 家族と端末 / 招待) | 管理 | FR-011 |

## 9. UI設計方針

### 9.1 コンポーネント設計

- Presentational(props のみ)と Container(L4 の `StateFlow` を購読)に分ける。Presentational から L4 を呼ばない。
- iPhone は検索を中心にした画面にし、Mac / 広い画面(M3)は 3 ペイン。Presentational コンポーネントは両方で共用し、Container だけレイアウトごとに持つ。
- 共有の誤操作防止の UI(色・アイコン・顔・確認文言、FR-021)は M2 で共通コンポーネント化する。M1 は個人保管庫のみのため不要。

### 9.2 スタイリング方針

- SwiftUI のセマンティックカラーとシステムのタイポグラフィ(HIG に従う)を使い、ハードコードした色値を使わない。
- 保管庫の色・アイコンは M2 で保管庫のメタデータ(暗号化)から決める(Q-13)。

### 9.3 ダークモード対応

- OS 設定に追従する(Q-11)。アセットは Light / Dark の両方を用意し、セマンティックカラーで自動対応する。

## 10. テスト戦略

### 10.1 テスト構成

| 種別 | ツール | 対象 | 配置 |
| ---- | ------ | ---- | ---- |
| 単体(暗号) | kotlin.test(`commonTest`)、Go の `testing` | Argon2id / X25519 / Ed25519 / XChaCha20 / HMAC の公式テストベクタ照合、TOTP(RFC 6238)、鍵階層の導出の決定論 | `shared/crypto/src/commonTest`、`shared/testvectors` |
| 単体(ドメイン・同期) | kotlin.test、Go の `testing` | 競合解決(409 → LWW)、版管理、履歴・ゴミ箱の保持、権限、状態遷移(家族リカバリーの 48 時間は時計を注入して進める) | `shared/*/src/commonTest`、`server/internal/**/_test.go` |
| 相互運用 | Go と Kotlin で `protocol/vectors/` を共有 | Kotlin が作った署名・封印を Go が検証、逆も同様 | `protocol/vectors/`、両側のテスト |
| 内部結合(サーバー) | `go test` + 一時 SQLite + `httptest` | API 全体(署名認証、版、アクセス制御、バックアップ / リストア) | `server/internal/api/*_test.go` |
| 内部結合(アプリ) | XCTest(iOS シミュレータ) | Secure Enclave / Keychain との鍵のやり取り(実機が必要な箇所は分ける)、模擬サーバーとの規約バージョン交換 | `apps/ios/Tests` |
| 外部結合 | Docker compose の実サーバー + 実機 + Tailscale | 同期、復旧シナリオ 4 種、Face ID、自動入力 | `ops/` の手順書 + 記録 |
| E2E(UI) | XCUITest | 導入ウィザード、解錠、アイテム CRUD | `apps/ios/UITests` |
| セキュリティ | `govulncheck`、`gosec` 等、Gradle の依存脆弱性チェック、ファジング(Go の `go test -fuzz`) | 依存、静的解析、入力の堅牢性 | CI |
| 依存方向 | `tools/check-layers.sh` ほか(§3.3) | レイヤー違反 | CI |

### 10.2 テストの基準

- 暗号のテストは公式ベクタを一次基準にする(Argon2id: RFC 9106 付録 / libsodium のテスト、X25519: RFC 7748、HMAC-SHA1 / TOTP: RFC 6238 付録 B)。ベクタの出典をテストファイルに記載する。
- 決定論: 同じ入力から同じ鍵・同じ結果になること。乱数・時計は注入できる設計にする。

## 11. エントリーポイントとプロバイダー構成

### 11.1 サーバー

`cmd/gilkaxad/main.go` の起動順序:

1. 設定の読み込み(環境変数 / `.env`)。
2. SQLite を開き、マイグレーションを適用(適用前にバックアップ。FR-038 の前進のみ)。
3. TLS 証明書の読み込み / 初回生成(自己署名 ECDSA、SPKI 指紋を算出)。
4. 初回のみ: 接続情報 QR を標準出力に表示(URL・SPKI 指紋・サーバー ID・管理者の初回招待トークン)。
5. 署名認証ミドルウェア → バージョン交換ミドルウェア → ルーター。
6. 定期ジョブ(バックアップ、セルフチェック、ログ・履歴・ゴミ箱の削除)を起動。

### 11.2 iOS アプリ

プロバイダー(依存の注入)順序: `Platform`(DeviceKeyStore / OsCrypto / HttpEngine)→ `Crypto`(libsodium 初期化)→ `Storage`(LocalDb)→ `Sync`(PinnedTls・ApiClient・SyncEngine)→ `App`(ユースケース)→ SwiftUI の `App`。AutoFill 拡張も同じ順序で、`Sync` は起動しない(閲覧のみ)。

## 12. セキュリティ設計

### 12.1 脅威モデル(要約。詳細は付録 D)

サーバー侵害、Tailscale 侵害、端末紛失、フィッシング、配布経路侵害、悪意ある / 侵害されたメンバー、悪意あるサーバーによる公開鍵のすり替え・ロールバック、家族リカバリーの悪用、バックアップの漏洩を想定する。

### 12.2 データ保護

- 暗号は付録 A のとおり。鍵はメモリ上でも用が済んだら `sodium_memzero` で消す。
- 端末の鍵: 解錠は Face ID で Secure Enclave を使う。生体登録が変わると鍵が無効化され、マスターパスワード + シークレットキーでのみ再解錠(Q-14、`biometryCurrentSet`【仮定】)。
- ローカル DB・サーバー DB・バックアップに平文を置かない。ログにアイテム名・ユーザー名・URL を出さない(FR-029)。
- スクリーンショットのマスク、クリップボードの自動消去、自動ロックは M1 で最小実装【仮定】(PRD にない要件の追加ではなく、解錠鍵のメモリ保持時間の設計として扱う)。

### 12.3 ネットワーク

- ポート開放なし。`gilkaxad` は tailscale コンテナの名前空間に載り、tailnet からだけ到達できる(`network_mode: service:tailscale`)。Tailnet Lock と ACL は手順書で設定する(FR-030)。
- TLS: サーバーが自己署名証明書を持ち、端末は QR で受け取った SPKI 指紋に固定する。システムの CA 信頼は使わない。WireGuard と TLS の二重で守る。
- 証明書更新(M3): 新しい公開鍵を旧鍵で署名した「ローテーション声明」を配り、端末が検証して指紋を更新する(FR-039)。

### 12.4 サーバーの認証・認可

- 端末ごとの Ed25519 署名でリクエストを認証する(パスワード検証子・セッショントークンをサーバーに置かない)。
- 役割: 管理者 / メンバー、保管庫ごとに 編集 / 見るだけ(Q-04: サーバーが書き込みを拒否する。サーバーを信頼する範囲の制御であることを明記)。
- 無効化された端末は以後の全リクエストを拒否(FR-011)。

### 12.5 配布経路の守り(FR-015 / 040)

GitHub / Apple Developer のハードウェアキー保護、main ブランチ保護、署名付きコミット・タグ、依存のロックファイルとバージョン固定、Docker イメージの digest 固定と cosign 署名、リリースの再現可能ビルドを目指す(再現性は努力目標)。

## 13. 開発環境・ツールチェーン

### 13.1 この Mac の現状(2026-11-28 時点で確認)

| 項目 | 状態 | 影響 |
| ---- | ---- | ---- |
| Docker | `docker` CLI あり(`/usr/local/bin/docker`)。デーモンの稼働は着手時に `docker info` で確認する | Go のビルド・テストと compose 起動は Docker で行う |
| Go | 未導入 | サーバーは Docker の golang イメージで回す |
| JDK / Kotlin | 未導入(`java -version` が JRE なしを返す) | KMP のビルドには JDK 17 または 21 の導入が必要 |
| Xcode | コマンドラインツールのみ(`xcodebuild` が動かない) | iOS / Mac のビルド・シミュレータ・実機には Xcode 本体が必要 |

### 13.2 サーバー(Docker のみで動く)

`Makefile` のコマンド案(実装タスクで作成。ここでは設計):

```bash
# テスト(go のホスト導入不要)。タグは M1 着手時に固定
docker run --rm -v "$PWD/server":/src -w /src golang:<固定タグ> go test ./...
make server-test        # 上記のラッパー
make server-vet         # go vet / govulncheck
make server-build       # linux/amd64 と linux/arm64 の静的バイナリ
make server-image       # docker buildx build --platform linux/amd64,linux/arm64
make server-up          # docker compose -f server/compose.yaml up -d
make server-fuzz        # go test -fuzz(取り込み側ではなく API 入力)
make check-layers       # tools/check-layers.sh
```

### 13.3 共通部と iOS(導入が前提)

- 前提の導入: Xcode 本体、JDK 17 / 21(Temurin 等)、Android Studio は M3 まで不要。Gradle は wrapper で固定する。
- コマンド案: `./gradlew :shared:crypto:allTests`(JVM / iOS シミュレータ)、`./gradlew :shared:linkDebugFrameworkIosSimulatorArm64`、`xcodebuild -scheme GilKaxa -destination 'platform=iOS Simulator,...' test`。
- Argon2id の端末内ベンチは実機で測る(シミュレータでは参考値)。

### 13.4 Git Hooks

`project-config.md` §9 に従う(Conventional Commits、`--no-verify` 禁止)。追加で `tools/check-layers.sh` と `go vet` の実行をプレコミットに入れることを提案する(人間決定領域のため提案のみ)。

### 13.5 M1 スパイク(設計の前提を先に潰す)

| # | 検証 | 合格条件 | 失敗時の代替 |
| - | ---- | -------- | ------------ |
| S-1 | KMP から libsodium の必要 API(`crypto_pwhash` Argon2id、`crypto_kdf`、`crypto_generichash`、`crypto_aead_xchacha20poly1305_ietf`、`crypto_box_seal`、`crypto_sign` Ed25519)が iOS シミュレータ / 実機と JVM で動く | 公式テストベクタ通過 | cinterop で libsodium を直接リンク(ADR-002) |
| S-2 | Secure Enclave の P-256 鍵による ECIES 包みと `biometryCurrentSet` の無効化挙動 | 生体登録の変更で復号不能になる | 通常の Keychain アクセス制御(`.biometryCurrentSet`)のみで端末秘密を保護 |
| S-3 | Argon2id のパラメータ(`MODERATE` 相当 256 MiB / ops 3)が iPhone の最低対応機種で実用的な時間か | 1〜3 秒程度 | 64 MiB / ops 3 に下げる(パラメータはサーバーの account レコードに保存し、後から上げられる) |
| S-4 | AutoFill 拡張のメモリ上限の中でローカル DB の検索・復号が動く | 上限内 | 拡張用に軽量な索引を別に持つ |
| S-5 | `modernc.org/sqlite` が arm64 / amd64 のイメージで動き、保守が継続している | テスト・バックアップ通過 | CGO ありの SQLite(`mattn/go-sqlite3`)を Dockerfile のビルドステージで使う |
| S-6 | tailscale sidecar + `network_mode: service:tailscale` で iPhone から到達できる | HTTPS で `/v1/hello` が返る | `tailscale serve` で TCP 転送 |

## 14. ドキュメント体系

| ファイル | 責務 |
| -------- | ---- |
| `input/GilKaxa_docs/*.md` | 要求メモ・設計書(人間管理。リポジトリ外) |
| `docs/prd/PRD_GilKaxa.md` | 要件(承認済み) |
| `docs/design/ARCH_GilKaxa.md` | 本書。採用後に `docs/architecture.md` / `docs/data-model.md` / `docs/project.md` に反映する |
| `protocol/openapi.yaml`、`protocol/vectors/` | サーバーとアプリの契約(一次情報) |
| `ops/*.md` | Tailscale 登録、バックアップ・リストア、復旧シナリオ 4 種、セットアップ |
| `docs/adr/` | 設計判断(§16 の ADR 候補を `/adr` で記録) |
| `docs/data-model.md` | 付録 C のスキーマを採用後に反映 |

## 15. 決定事項(旧・要確認事項)

人間判断が必要な項目は A-01 のみで、ゲート 2 で決定済み。残りは【仮定】として本文中に記載した。

| # | 項目 | 決定 | 影響範囲 |
| - | ---- | ---- | -------- |
| A-01 | 管理者(家族の信頼の起点)の人数 | 決定(2026-11-28、人間承認): 管理者は 1 家庭 1 人。複数管理者は M2 以降で再検討する。管理者端末喪失時の引き継ぎ手順は必要(付録 A.5 の「管理者の新端末登録で署名鍵を復元」を手順書化する) | 付録 A.5 のメンバー署名、FR-011 / FR-022、ADR-011。引き継ぎ手順は `ops/` と FR-014 の復旧検証に含める |

## 16. 今後の拡張点と ADR 候補

### 16.1 拡張点(M1 では実装しない)

| 項目 | 拡張点 | MS |
| ---- | ------ | -- |
| 共有・鍵の世代 | `membership.key_generation` と `vault_key_wrap` を M1 から持つ(M1 は個人保管庫のみ) | M2 |
| 衝突の両方保持 | `item.conflict_of` 列と UI(2026-12-25 注記: 列は不採用。印はアイテムの暗号文の中の任意のキー `conflict_of` に持つ。ADR-008 改訂) | M2 |
| 家族リカバリー | `recovery_*` テーブルと `/v1/recovery/*`(M1 でテーブルを作らない) | M2 |
| CXP 取り込み | `shared/app/importer`、iOS の `ASCredentialImportManager` アダプタ | M2 |
| Mac / Android / Chrome 拡張 | `apps/macos` `apps/android` `apps/extensions/chrome`、`shared/platform` の `actual` 追加 | M3 |
| 証明書ローテーション | `/v1/admin/cert-rotation` | M3 |
| Headscale | `ops/` に手順書を追加するだけ(コード変更なし) | 将来 |

2026-12-25 改訂注記: この表は M1 の時点の見通し。その後の実装は次のとおり(正は各 ADR)。共有・鍵の世代は実装済み(ADR-020。`0003_sharing.sql`。世代の正は `vault.key_generation`)。家族リカバリーはサーバーと契約まで実装済み(ADR-004 改訂。`0004_family_recovery.sql` と `/v1/recovery/*`。端末側も実装済み: 共通部 `gkx.app.recovery`、画面 `apps/ios/GilKaxa/Recovery/`。iOS と Mac で共用)。CXP 取り込みは `shared/app/importer` に実装済み。Mac アプリの置き場は `apps/macos` ではなく `apps/ios`(同じ Xcode プロジェクトのターゲット `GilKaxaMac`。ADR-021)、共通部の Apple 向けの実体は `appleMain`。Chrome 拡張は `apps/extensions/chrome`(ADR-024・025)。Android と証明書ローテーションは未着手。

### 16.2 ADR 候補

| ADR | 判断 | 結論(本書の案) |
| --- | ---- | -------------- |
| ADR-001 | 鍵導出と認証(2SKD + 署名認証。SRP は採用しない) | 2SKD(Argon2id + BLAKE2b)+ アカウント認証 Ed25519。SRP は実装が複雑で PAKE のライブラリを増やすため不採用 |
| ADR-002 | KMP から libsodium を使う方法 | **確定**: ionspin は採用しない。iOS は libsodium 1.0.22 公式 tarball(minisign 検証、sha256 固定)を自前ビルドして cinterop で静的リンク、JVM は同じソースの共有ライブラリを JNA 5.19.1 で呼ぶ(S-1 / S-1b。2026-11-28 改訂(Phase 4 で確定)) |
| ADR-003 | 端末鍵の保護パターン | Secure Enclave P-256 ECIES で端末秘密を包む |
| ADR-004 | 家族リカバリーの 2 断片化 | 2-of-2 XOR |
| ADR-005 | TOTP の HMAC-SHA1 とパスキー ES256 は OS 標準 API | libsodium に無いため。`shared/crypto` のインターフェース越しに `expect/actual` |
| ADR-006 | API の表現 | JSON + base64(デバッグ容易性)。サイズが問題になれば CBOR を `X-GK-Proto` の新版で導入 |
| ADR-007 | サーバーの公開面 | tailscale sidecar + ホストポートなし。TLS は自己署名 + SPKI 固定 |
| ADR-008 | 同期の競合 | サーバー採番の版 + ベース版比較(409)。時計に依存しない |
| ADR-009 | サーバーの DB | **確定**: SQLite(WAL)+ `modernc.org/sqlite` v1.63.0、Go 1.26.12(S-5 は 1.26.11 で実施。2026-11-28 改訂(Phase 4 で確定)) |
| ADR-010 | バックアップ暗号 | `age` 公開鍵宛て。秘密鍵は管理者が保管 |
| ADR-011 | メンバー公開鍵の信頼 | 管理者署名(信頼の起点)。管理者は 1 家庭 1 人(A-01 決定) |
| ADR-012 | パスワード忘却からの復旧 | M1 で新規。リカバリーキットに復旧コードを入れ、`recovery_wrap` と `recovery_auth_pk` で復旧する(2026-11-28 決定) |
| ADR-013 | サーバー復元の受け入れ | M1 で新規。`restore_id` が変わったら同期を止め、管理者署名の復元の宣言を端末が検証してから巻き戻す(T70〜T77) |
| ADR-014 | バックアップの中身 | M1 で新規。DB に加えて `cert.pem`・`key.pem`・`server_secret` を含め、復元後も SPKI 指紋を保つ |
| ADR-015 | 承認待ち・無効なメンバーの書き込み | M1 で新規。クライアントで保留し、承認後に送る(人間の決定) |

確定した記録は `docs/adr/`(一覧は `docs/adr/README.md`)。ADR-003 は実機確認待ちで Proposed。

---

## 付録 A. 暗号仕様(M1 の中核)

### A.1 記号・プリミティブ

| 用途 | プリミティブ(libsodium) |
| ---- | ------------------------ |
| パスワード強化 | `crypto_pwhash`(ARGON2ID13)。ソルト 16 バイト、出力 32 バイト |
| 鍵の結合・派生 | `crypto_generichash`(BLAKE2b、鍵付き)と `crypto_kdf_derive_from_key`(コンテキスト 8 バイト、サブ鍵 ID) |
| 対称暗号 | `crypto_aead_xchacha20poly1305_ietf`(鍵 32、ノンス 24 のランダム) |
| 公開鍵による包み | `crypto_box_seal` / `crypto_box_seal_open`(X25519 + XSalsa20-Poly1305)。`crypto_box_keypair` |
| 署名 | `crypto_sign`(Ed25519)。サーバーは Go 標準 `crypto/ed25519` で検証 |
| 乱数 | `randombytes_buf` |
| パディング | `sodium_pad`(ブロック 32 バイト)をアイテム本文に適用 |

### A.2 アカウント鍵の導出(2SKD 方式)

1Password の 2SKD の考え方(パスワードとローカルのシークレットキーを併用し、サーバーの保管データがオフライン推測の材料にならない)を踏襲する。出典: 1Password Security Design(参照 URL 参照)。

```text
入力: マスターパスワード P(NFC 正規化、前後空白除去)、シークレットキー SK(128 ビット乱数)、アカウント ID(UUID)、ソルト s(16B、サーバーに保存)
1. k1  = Argon2id(P, s, opslimit, memlimit)            → 32B     # メインアプリでのみ実行
2. SKx = BLAKE2b-256(msg = "GKX-SK-v1" ‖ accountId ‖ SK)  → 32B
3. AK  = BLAKE2b-256(key = SKx, msg = "GKX-AK-v1" ‖ k1)   → 32B   # アカウント鍵
4. wrapKey  = crypto_kdf_derive_from_key(AK, id=1, ctx="GKXwrap1") # 個人秘密鍵を包む鍵
   authSeed = crypto_kdf_derive_from_key(AK, id=2, ctx="GKXauth1") # アカウント認証 Ed25519 の種
```

- パラメータ: opslimit=3、memlimit=256 MiB(libsodium `MODERATE` 相当)を既定とする。iPhone 実機のベンチ(S-3。iPhone17,5 で 321 ms)を受けて 2026-12-05 に確定した(`docs/spikes/S-3.md`)。値は account レコードに保存し、後から上げられる。出典: libsodium は INTERACTIVE が 64 MiB、MODERATE が 256 MiB / 約 0.7 秒(2.8GHz Core i7)と記載(参照 URL)。ops の値は libsodium ヘッダ定義によるもの【仮定:未再確認】。
- SK の表記: 128 ビットを Crockford Base32 でグループ化し、チェックサムを付ける(読み間違いの検出)。リカバリーキットに印刷する。サーバーには存在しない(FR-009)。
- `AK` はディスクに保存しない。マスターパスワードを使うのは(1)導入、(2)新端末の登録、(3)パスワード変更・リカバリーのときだけ。

### A.2a 復旧コード RC からの鍵導出(2026-11-28 改訂(Phase 4、FR-009 の復旧コード))

FR-009 は「リカバリーキットだけで復旧し、新しいパスワードを設定できる」ことを要求する。A.2 の 2SKD は AK をパスワードとシークレットキー(SK)の両方から作るため、SK だけが載ったキットではパスワードを忘れると復旧できない。そこで **復旧コード RC** をキットに足す(人間決定: 「キットに復旧鍵を足す」)。

```text
入力: 復旧コード RC(128 ビット乱数。SK とは別の乱数)、シークレットキー SK(16B)、アカウント ID(UUID)
1. RCm         = BLAKE2b-256(key = RC(16B), msg = "GKX-RC-v1" ‖ accountId(ASCII))   → 32B
2. K_rc_wrap   = crypto_kdf_derive_from_key(RCm, id=1, ctx="GKXrcwr1")             # 中間値
3. K_rc_auth   = crypto_kdf_derive_from_key(RCm, id=2, ctx="GKXrcau1")             # 復旧認証 Ed25519 の種(RC だけに依存)
   recovery_auth_pk = Ed25519 公開鍵(K_rc_auth)
4. K_rcsk_wrap = BLAKE2b-256(key = K_rc_wrap, msg = "GKX-RCSK-v1" ‖ SK(16B))      # recovery_wrap を包む鍵(2026-11-29 改訂、ADR-016)
```

- **SK を包みの鍵に混ぜる(2026-11-29 改訂、人間の決定。ADR-016)**: 復旧の時点では、端末もサーバーも SK の正しさを確かめる手段が無かった(チェック記号は打ち間違いしか見つけない)。別のキットの SK を入れると復旧が進み、以後は正しい SK で解錠できなくなる。`recovery_wrap` を RC と SK の両方から導いた `K_rcsk_wrap` で包むと、別の SK では開けず、手順 3 で中止できる。あわせて、RC だけが漏れても個人秘密鍵は取り出せなくなる。`recovery_auth_pk` と封筒の長さは変わらない(サーバーは変更なし)。

- 表記は SK と同じ(128 ビットを Crockford Base32 でグループ化し、チェック記号を付ける)。RC は **リカバリーキットにだけ印字**し、端末にもサーバーにも保存しない。導入時にクライアントが乱数で作り、`recovery_wrap` と `recovery_auth_pk` だけをサーバーへ送る。
- **SK から導出する方式は採らない**。端末に保存した SK が盗まれると、パスワードなしで乗っ取られるため。RC は SK と無関係の乱数で、端末には置かない。
- **Argon2 を使わない理由**: RC は 128 ビットの乱数で、辞書攻撃・総当たりの余地がない(パスワードのような低エントロピー入力に必要な「遅いハッシュ」の出番がない)。Argon2 はメモリを 256 MiB 使い、キットでの復旧時間を延ばすだけで安全性は増えない。BLAKE2b の鍵付きハッシュ + `crypto_kdf` の context 分離で十分(A.2 の SKx と同じ考え方)。accountId を混ぜるのは、別アカウントの RC との取り違えと、鍵の使い回しを避けるため。
- 復旧に成功しても RC は変えない(同じキットが使い続けられる)。RC の作り直しは任意で、`PUT /v1/me/credentials` の `recovery` で行う(アプリは復旧後に新しいキットの保存を促す)。

### A.3 鍵階層

```text
AK ──wrapKey──▶ E_wrap( personal_x25519_sk )              # サーバー保管(個人の秘密鍵)
   └─authSeed─▶ account_auth_ed25519 (公開鍵のみサーバー登録)
RC+SK ──K_rcsk_wrap─▶ recovery_wrap( personal_x25519_sk [‖ 管理者署名鍵の種] )   # サーバー保管。RC はキットにだけある
   └─K_rc_auth─▶ recovery_auth_ed25519 (公開鍵のみサーバー登録)
personal_x25519_pk ◀─ 管理者署名 ─ member directory
保管庫の鍵 VK(32B ランダム)──box_seal(各メンバーの personal_pk)──▶ vault_key_wrap(member, vault, key_generation)
アイテム: AEAD(key=VK, ad = vault_id ‖ item_id ‖ version ‖ schema_ver, pt = pad(JSON))
```

- 個人の保管庫も VK を持ち、自分の公開鍵で包む(共有と同じ経路)。
- アイテムの暗号文: `nonce(24) ‖ ciphertext ‖ tag(16)`。版ごとに新しいノンスを使う。
- `schema_ver` と版を AD に入れることで、サーバーが版の古い暗号文を別の版として渡す入れ替えを検出する。

**ベクタで固定した形式**(2026-11-28 改訂(Phase 4 で確定)。正は `protocol/vectors/`。変えるときは設計とベクタを同時に更新):

| 項目 | 形式 |
| ---- | ---- |
| E_wrap | `nonce(24) ‖ XChaCha20-Poly1305(key = wrapKey, ad = "GKX-EWRAP-v1" ‖ accountId, pt = personal_sk 32B)`(72 バイト) |
| admin_sign_wrap | E_wrap と同じ封筒で AD だけが違う: `ad = "GKX-ADMINSIGN-v1" ‖ accountId`、`pt` = 管理者署名鍵の Ed25519 種 32B(`member.admin_sign_wrap`。管理者だけが持つ)。AD の取り違えは復号に失敗する(ベクタ `admin_sign_wrap`) |
| recovery_wrap | E_wrap と同じ封筒で、鍵と AD が違う(2026-11-28 改訂(Phase 4、FR-009 の復旧コード)): `nonce(24) ‖ XChaCha20-Poly1305(key = K_rcsk_wrap(A.2a の 4), ad = "GKX-RECOVERY-v1" ‖ accountId, pt = personal_sk 32B [‖ 管理者署名鍵の Ed25519 種 32B])`。member は 72 バイト、admin は 104 バイト(`member.recovery_wrap`)。AD は E_wrap・admin_sign_wrap のどちらとも分け、取り違えは復号に失敗する(ベクタ `recovery_wrap`) |
| recover の署名対象 | `"GKX-RECOVER-v1\n" ‖ member_id ‖ "\n" ‖ challenge_b64 ‖ "\n" ‖ device_id ‖ "\n" ‖ device_sign_pk_b64 ‖ "\n" ‖ sha256hex(credentials の canonical)`。canonical は `kdf_salt_b64`・`alg:opslimit:memlimit`・`account_auth_pk_b64`・`e_wrap_b64`・`admin_sign_wrap_b64`(無ければ空)を LF で連結した文字列。新しい資格情報を署名に束縛する(ベクタ `recover_signature`) |
| credentials_change の署名対象 | `"GKX-CREDCHANGE-v1\n" ‖ member_id ‖ "\n" ‖ device_id ‖ "\n" ‖ sha256hex(credentials の canonical) ‖ "\n" ‖ sha256hex(recovery の canonical)`(2026-11-28 改訂、PJM 判断)。credentials の canonical は recover と同じ。recovery の canonical は `recovery_wrap_b64 ‖ "\n" ‖ recovery_auth_pk_b64`。どちらかが無いときは空文字列として SHA-256 を取る。署名鍵は **現在の** `account_auth`(旧 AK の authSeed)。`PUT /v1/me/credentials` の `current_auth_sig`(ベクタ `credentials_change`) |
| アイテム AD の連結 | `vault_id(16B) ‖ item_id(16B) ‖ version(u64 ビッグエンディアン) ‖ schema_ver(u32 ビッグエンディアン)`(44 バイト、固定幅) |
| UUID のバイト表現 | AD では 16 バイトの生値。`SKx` と E_wrap / admin_sign_wrap の AD の `accountId` は小文字ハイフン区切り 36 文字の ASCII |
| SK の表現 | 鍵導出への入力は生の 16 バイト(表記用の Base32 とチェックサムは含めない) |
| パスワードの正規化 | Unicode NFC → 前後の空白(SPACE / TAB / LF / CR)除去 → UTF-8。その後 `crypto_pwhash`(Argon2id13) |
| 偽ソルト | `BLAKE2b-128(key = サーバーの秘密, msg = "GKX-FAKESALT-v1" ‖ member_id の ASCII)`(A.4。ベクタ `auth_challenge`) |
| 偽 recovery_wrap | 長さ = `SHA-256(member_id の ASCII)` の最終バイトの最下位ビットが 1 なら 104、0 なら 72。本体 = `BLAKE2b-512(key = サーバーの秘密, "GKX-FAKERECOVERY-v1" ‖ member_id ‖ 0x00) ‖ BLAKE2b-512(同 ‖ 0x01)` の先頭(長さ)バイト(A.4。ベクタ `auth_challenge`)。サーバーの秘密は初回起動で作り `DATA_DIR/server_secret`(0600)に置く |

### A.4 導入・新端末登録

導入(招待 QR → 新メンバー):

0. **初代管理者**(2026-11-28 改訂(Phase 4 で確定)): 管理者が居ないときに限り、サーバーが初回起動で `role=admin` の招待を 1 件だけ発行し、初回 QR として表示する(T14)。以降の手順は同じで、redeem は招待の `role` でメンバーを作る。管理者の redeem は `admin_sign_wrap`(管理者署名鍵の AK 包み)を必ず付け、状態は最初から `active`(自己承認は不要)。管理者は 1 家庭 1 人(A-01)で、スキーマ(`member` の role=admin を 1 行に制限する部分 UNIQUE インデックス)とサービスの両方で強制する。2 人目以降の招待は管理者が `/v1/admin/invites` で発行する `role=member` のみ。
1. 管理者の端末が招待トークン(使い切り、期限付き、`role=member`)を `/v1/admin/invites` で発行し、QR(`gkx://invite?...`)に URL・SPKI 指紋・サーバー ID・招待トークン・管理者の署名公開鍵を入れる。
2. 新端末が QR を読み、サーバー URL と指紋を `ServerPin` に保存し、TLS を固定して `/v1/hello` で規約を確認する。
3. マスターパスワード P を決め、SK を生成し、A.2 で AK を導出する。
4. 個人の X25519 鍵ペア、アカウント認証 Ed25519、端末署名 Ed25519 を生成し、`E_wrap(personal_sk)` を作る。あわせて復旧コード RC(128 ビット乱数)を生成し、A.2a で `K_rcsk_wrap`(RC と SK から)/ `K_rc_auth` を導いて `recovery_wrap`(管理者は管理者署名鍵の種も包む)と `recovery_auth_pk` を作る(2026-11-28 改訂(Phase 4、FR-009 の復旧コード))。
5. `POST /v1/invites/{token}/redeem`(公開鍵 3 つ、`E_wrap`、`recovery_wrap`、`recovery_auth_pk`、ソルト、KDF パラメータ、端末情報。管理者の招待は `admin_sign_wrap` も)を端末署名付きで送る。
6. リカバリーキット(SK、**復旧コード RC**、アカウント ID、サーバー接続 QR)を生成する。2026-11-28 改訂(レビュー指摘): キットと接続 QR(`gkx://connect?v=1&u&fp&sid&m&ak`)には**管理者署名公開鍵 `ak`** を含める(新端末登録・復旧での信頼の起点。`ak` の無い古い形式は拒否)。生成後、保存確認が完了するまで先へ進めない(FR-009)。保存確認は SK と RC の再入力で行う。印刷・PDF で保存した場合は、アプリが選んだ 5 文字の区切りを 1 つずつ(キットが手元にあることの確認)、書き写した場合は全文(写し間違いの検出)を入力する(2026-12-05 人間の決定。`KitSaveFlow` の `KitCheck`)。RC はこのキットにだけ印字し、端末には保存しない。
7. 管理者端末が新メンバーの公開鍵の指紋(短い単語列)を対面で確認し、署名(承認)する。承認前のメンバーは共有保管庫に追加できない。

新端末の登録(端末紛失・故障、FR-014):

1. 新端末でリカバリーキットの QR を読み(サーバー接続情報を固定)、P と SK を入力。
2. **順序**(2026-11-28 改訂(Phase 4 で確定)): (a) 署名なしの `POST /v1/auth/challenge`(`member_id`)が challenge・`kdf_salt`・`kdf_params` を返す → (b) 入力の P と SK、返ったソルトで A.2 の AK と `authSeed` を導出 → (c) `account_auth` の署名で `POST /v1/auth/enroll-device`。ソルトはサーバーにしかないため、challenge の取得が導出より先になる。未知の `member_id` には、メンバー ID とサーバーの秘密から決定論的に作る偽ソルト(A.3 の表)と既定の `kdf_params` を同じ形で返し(列挙対策)、失敗は enroll-device の 401 になる。
3. サーバーは署名を検証して端末を登録(新しい端末署名鍵の公開鍵を保存)。`E_wrap(personal_sk)`(管理者には `admin_sign_wrap` も。`GET /v1/me` も同様)を返し、端末が復号する。
4. 紛失端末は管理者が無効化する。新端末登録は管理者の端末の「家族と端末」にも表示される(プッシュ通知なし)。
5. オンライン推測への対策: 失敗回数のレート制限(アカウント単位)。ただし推測にはシークレットキーが必須。

マスターパスワードの忘却からの復旧(リカバリーキットだけ、FR-009 / FR-014。2026-11-28 改訂(Phase 4、FR-009 の復旧コード)):

1. 新端末でキットの QR を読み(サーバー接続情報を固定)、キットの RC と SK を入力する。パスワードは要らない。
2. 署名なしの `POST /v1/auth/recovery-challenge`(`member_id`)が `challenge` と `recovery_wrap` を返す。**未知の `member_id` にも同じ形式で応答し**、メンバーの存在を隠す(チャレンジは保存せず、`recovery_wrap` はサーバーの秘密とメンバー ID から決定論的に作る偽の乱数。偽ソルトと同じ考え方)。失敗は手順 5 の `401`。
3. 新端末が RC と SK から `K_rcsk_wrap`、RC から `K_rc_auth` を導き(A.2a)、`recovery_wrap` を開いて個人秘密鍵(管理者は署名鍵の種も)を取り出す。開けなければ RC か SK の誤り(別のキットの値を含む)として、ここで中止する(サーバーに何も送らない)。
4. 新しいマスターパスワードを決め、新しいソルトで A.2 の AK(既存の SK を使う)を導出し、`account_auth` の鍵と新しい `E_wrap`(管理者は `admin_sign_wrap` も)を作る。
5. `K_rc_auth` で署名して `POST /v1/auth/recover` を送る(署名対象は A.3 の表。新しい資格情報のハッシュを含むので差し替えられない)。サーバーは `member.recovery_auth_pk` で検証し、**同じトランザクションで** (a) 端末を登録、(b) `kdf_salt` / `kdf_params` / `account_auth_pk` / `E_wrap`(管理者は `admin_sign_wrap` も)を新しい値に置き換え、(c) チャレンジを消費する。失敗は理由によらず `401` の 1 種類。
6. 復旧後、アプリは新しいキットの保存を促す(任意)。作り直すときは新しい RC で `recovery_wrap` / `recovery_auth_pk` を作り、`PUT /v1/me/credentials` の `recovery` で置き換える。古いキットは使えなくなる。

- **PJM 指定からの変更**(未解決点として報告): 指定では `recover` の応答で `recovery_wrap` を返すことになっていたが、新しい `E_wrap` は個人秘密鍵を新しい AK で包んだものなので、`recover` の要求を作る時点で個人秘密鍵が必要になり、循環する。そこで `recovery_wrap` は `recovery-challenge` の応答で返す。署名前に暗号文が見えるが、RC(128 ビット)なしでは開けない。応答の長さで役割(72 / 104 バイト)が分かるが、未知のメンバーにも偽の値を同じ規則で返すので存在は分からない。
- `recover` は `recovery_wrap` / `recovery_auth_pk` を変えない(同じキットが復旧後も有効)。他の端末は自動では無効化しない【仮定】(紛失端末は管理者が無効化する。復旧した端末は管理者の「家族と端末」に表示される)。
- 通常のパスワード変更(旧パスワードを知っている場合)は `PUT /v1/me/credentials`(端末署名)で `kdf_salt` / `kdf_params` / `account_auth_pk` / `E_wrap`(管理者は `admin_sign_wrap` も)を 1 トランザクションで置き換える。個人秘密鍵と保管庫の鍵は変わらない。
- **現在のパスワードの証明**(2026-11-28 改訂、PJM 判断): `PUT /v1/me/credentials` は端末署名に加えて `current_auth_sig`(A.3 の表の `credentials_change`)を必須にする。署名鍵は現在の `account_auth`(旧 AK から導く)。理由: 解錠したまま盗まれた端末からパスワードや復旧コードを書き換えられ、持ち主が締め出されるのを防ぐため(端末の解錠だけでは旧パスワードを知らないので書き換えられない)。サーバーは `member.account_auth_pk` で検証し、失敗は `403 current_auth_invalid`(メンバー単位で失敗 5 回 / 1 時間の制限)。
- **復旧の通知**(2026-11-28 改訂、人間決定): 復旧に管理者の承認は要らない。代わりに `recover` の成功を `ops_event`(`member_recovered`。detail は member_id と device_id だけで秘密を含まない)に記録し、`GET /v1/admin/status` の `last_recovery` に出す。管理者自身も復旧できる。
- レート制限(【仮定】): `recovery-challenge` と `recover` は IP 単位(10 分あたり 10 回)とメンバー単位(`recovery-challenge` は 1 時間あたり 10 回、`recover` は失敗 5 回 / 1 時間)の両方で、他の `/v1/auth/*` より厳しく制限する。メンバー単位の制限は、他人による復旧の妨害(一時的な締め出し)になりうるが、通常の端末署名による利用には影響しない。RC は 128 ビットで推測不能なので、制限の目的は負荷と通知の抑制である。


### A.5 メンバー公開鍵の信頼

- 家族の信頼の起点は管理者の署名公開鍵(招待 QR で固定)。管理者がメンバーの `personal_pk` に署名したものを `member directory` として配る。
- 端末は共有時に署名を検証し、検証できない公開鍵には保管庫の鍵を包まない。
- A-01(管理者 1 人)で決定済み。管理者が端末を失った場合は管理者の新端末登録(A.4)で署名鍵を復元する。署名鍵は `member.admin_sign_wrap`(E_wrap と同じ封筒で AD だけが違う。A.3 の表)に AK で包んで保管し、`/v1/me` と enroll-device の応答で返す(2026-11-28 改訂(Phase 4 で確定))。この引き継ぎ手順は必須で、手順書化して FR-014 の復旧検証に含める。

### A.6 端末の鍵保護

| 項目 | iOS / macOS | Android(M3) |
| ---- | ----------- | ------------ |
| 端末鍵 | Secure Enclave の P-256 鍵。`.privateKeyUsage` + `.biometryCurrentSet`。`SecKeyCreateEciesEncryptedData` で包む【仮定:公式確認は S-2】 | Android Keystore(StrongBox が使えれば StrongBox)+ BiometricPrompt、`setInvalidatedByBiometricEnrollment(true)`【仮定】 |
| 包むもの | 端末秘密 `DS`(32B): `DS` から `crypto_kdf` で (a) personal_sk 用の包み鍵、(b) 端末署名鍵の包み鍵を派生 | 同様 |
| 生体登録変更 | 鍵が無効化され復号不能 → マスターパスワード + シークレットキーで再登録(Q-14) | 同様 |
| 拡張との共有 | App Group `group.app.gilkaxa` のコンテナに端末の DB と接続情報を置く。Keychain で共有するのは生体の口だけ(アクセスグループ = App Group の名前)。SK と端末の署名鍵は共有しない。拡張は読み取り専用・生体だけ・通信なし(ADR-018) | — |
| シークレットキー SK | 端末の Keychain に置く(`kSecAttrAccessibleWhenUnlockedThisDeviceOnly`、生体の制御なし。`KeychainSecretKeyStore`)。置くのは確かめ済みの SK だけ(導入・キットでの新端末登録・復旧の完了時、SK を入力したパスワードでの解錠の成功時)。パスワードでの解錠はマスターパスワードだけを入力する。SK だけでは鍵を開けない(T-04)。RC は置かない(A.2a)(2026-12-05 人間の決定) | 同様【仮定】 |
| 導入直後の生体 | 導入・キットでの新端末登録・復旧の完了時、生体が使えれば鍵を生体の口に預ける(最初のロックから Face ID で戻れる)(2026-12-05 人間の決定) | 同様【仮定】 |

### A.7 家族リカバリー(M2 の設計。M1 ではフィールドだけ予約)

```text
RS(32B 乱数) = 復旧用の鍵
blob  = AEAD(key=RS, pt=AK)             # サーバー保管。AK が変わるたびに作り直す
share_srv  = 乱数32B                     # サーバーが保持(承認と 48 時間後に渡す)
share_appr = RS XOR share_srv           # 承認者の personal_pk で box_seal して サーバーに預ける
```

1. 新端末が一時 X25519 鍵ペアを作り、復旧要求(要求 ID・一時公開鍵・時刻)をサーバーに登録 → 本人の既存端末がアプリ起動時 / バックグラウンド更新で検知して通知(プッシュなし)。
2. 承認者の端末と新端末を対面で QR 照合し、承認者が `share_appr` を復号して一時公開鍵宛てに `box_seal` し、QR で渡す。
3. サーバーは要求開始から 48 時間経過し、本人が停止していなければ `share_srv` を一時公開鍵宛てに渡す(サーバー時計を使う。テストでは注入)。
4. 新端末が `RS = share_appr XOR share_srv` を得て `AK` を取り戻し、新しいマスターパスワードと SK を設定し(AK を再導出)、blob と断片を再生成する。
5. 設定時、承認者とサーバー管理者が同一人物なら警告(Q-08)。

## 付録 B. 同期プロトコル

### B.1 リクエスト認証

```text
ヘッダ: X-GK-Proto: <整数>, X-GK-Device: <device_id>, X-GK-Ts: <unix秒>, X-GK-Nonce: <16B base64>,
        X-GK-Sig: base64( Ed25519(device_sk, canonical) )
canonical = method ‖ "\n" ‖ path+query ‖ "\n" ‖ sha256(body) hex ‖ "\n" ‖ ts ‖ "\n" ‖ nonce ‖ "\n" ‖ proto
```

- サーバー: 接続元 IP 単位の緩いレート制限 → 端末の存在確認 → ±300 秒の時刻窓 → 署名検証 → 端末が有効か確認 → ノンスの再利用拒否(窓の間だけ保持。2026-11-28 改訂: 署名が通った要求だけがノンスの表に載るため、未認証の要求にノンスの表を埋めさせない)。
  - 2026-11-29 改訂(セキュリティスキャン L-1): 無効化(`device_revoked`)は署名が正しい要求にだけ返す。署名前の IP 単位の制限は署名が不正な要求も数える(既定 1200 回 / 分)。
- 同じ canonical 形式を `protocol/vectors/` のテストベクタにする(Kotlin と Go で相互検証)。

### B.2 規約バージョン(FR-013)

- `GET /v1/hello` → `{"proto":N,"min_proto":N-1,"server_id":"...","server_version":"..."}`。
- クライアントは自分の版が `[min_proto, proto]` に入るか確認。外れたら同期せず「サーバーの更新が必要」(クライアントが新しすぎる)/「アプリの更新が必要」(古すぎる)を表示。
- サーバーは `X-GK-Proto` が現行と一つ前なら受理、それ以外は `426` + `min_proto`。M1 は現行(1)のみだが、受理ロジックとテストは実装する。

### B.3 同期と版管理

- サーバーは変更ごとに `seq`(単調増加)を採番。`GET /v1/sync?since=seq` は、呼び出し元がメンバーである保管庫の変更を `seq` 順に返す(ページング、最大件数)。
- アイテムの書き込み: `PUT` に `base_version`(クライアントが最後に見た版)を付ける。
  - 最新版と一致 → 新しい版を追加(`version = head + 1`)、`seq` 採番、200。
  - 不一致 → 409 + 最新版の暗号文(クライアントがマージ / 選択)。
- M1 のクライアント方針: 409 のとき最新版を履歴として取り込み、自分の版を `base_version = 最新` で再投稿(LWW)。上書きされた版は履歴に残る(FR-008)。
- M2 の方針(FR-024): 409 のとき、自分の版を `conflict_of = item_id` の別アイテムとして保存し、UI で選択させる。選ばれなかった版は履歴に残る。
- tombstone: 削除は `deleted=true` の版を追加。30 日後にサーバーとクライアントが現行値・直前版を除き物理削除(Q-03)。
  - サーバーの履歴削除の基準は「上書きされた時刻(次の版の `created_at`)から 30 日」。古い値を最近上書きしても元の値はすぐ消えない(2026-11-28 改訂(レビュー指摘))。
- 2026-11-28 改訂(レビュー指摘、人間の決定): 承認待ち・無効のメンバーの書き込みは、クライアントが保留し、承認後に送る(サーバーに拒否させて捨てない)。
- 見るだけ権限: サーバーが `role=viewer` の `PUT` / `DELETE` を 403 で拒否(Q-04)。
- ロールバック検出: クライアントは受信したアイテムの `version` が既知の値より小さい、または `seq` が逆行した場合に警告して適用しない。

### B.3a サーバー復元後の再同期(2026-11-28 改訂(レビュー指摘、復元の宣言))

**問題**: B.3 のロールバック検出は、正当な復旧(FR-012 / FR-014。`gilkaxad restore`)でも働き、復元点より後に同期していた端末が `RollbackSuspected` のまま戻れない。**方針**(人間決定): 管理者が復元を宣言する。端末は、管理者署名鍵(A.5 の信頼の起点)で署名された宣言を検証できたときだけ巻き戻す。侵害されたサーバーによる巻き戻し(T-02)は署名を作れないので、これまでどおり止まる。

#### 系統の識別子(サーバー)

| `meta` の列 | 内容 |
| ----------- | ---- |
| `restore_id` | 系統の識別子(16 バイト乱数の小文字 16 進 32 文字)。DB の初期化時と `gilkaxad restore` のたびに `crypto/rand` で作る。**端末の判定はこれだけを使う**(同じバックアップを 2 回復元しても別の値になる) |
| `restore_epoch` | 復元の回数(初期 0、復元でバックアップの中の値 + 1)。表示とログ用。同じバックアップを 2 回復元すると同じ値になるので判定には使わない |
| `restore_base_id` | 復元に使ったバックアップが取られた時点の `restore_id`(そのバックアップの系統)。復元していなければ NULL |
| `restore_head_seq` | 復元直後の最大 `seq`(バックアップに入っていた最後の変更)。復元していなければ NULL |
| `restored_at` | 復元した時刻(サーバーの時計)。復元していなければ NULL |

- `gilkaxad restore` は、DB を配置 → マイグレーション → 上の 5 列を 1 トランザクションで更新し、`restore_epoch` / `restore_id` / `head_seq` / **確認コード**を標準出力に出す。`gilkaxad restore` を使わずにファイルを戻した場合(スナップショットからの復元など)のために、既存の DB に同じ更新だけを行う `gilkaxad mark-restored` を用意する。
- `GET /v1/hello` と `GET /v1/sync` は `restore_epoch` / `restore_id` / `restore_declared` を返す。

#### 復元の宣言(管理者署名)

```text
署名対象 = "GKX-RESTORE-v1\n" ‖ server_id ‖ "\n" ‖ restore_id ‖ "\n" ‖ base_restore_id ‖ "\n" ‖ head_seq ‖ "\n" ‖ declared_at
           (UTF-8。ID は 16 進 32 文字の文字列のまま、head_seq と declared_at(Unix 秒)は 10 進整数の文字列、末尾改行なし)
sig      = Ed25519(管理者署名鍵, 署名対象)
確認コード = Crockford Base32( SHA-256("GKX-RESTORE-CODE-v1\n" ‖ server_id ‖ "\n" ‖ restore_id ‖ "\n" ‖ base_restore_id ‖ "\n" ‖ head_seq) の先頭 10 バイト )
           (大文字 16 文字を 4 文字ごとにハイフンで区切る。例: ANDB-B1MD-50M1-4AYP)
```

| 束縛する値 | 防ぐもの |
| ---------- | -------- |
| `server_id` | 別のサーバー(別の家庭・作り直したサーバー)への宣言の持ち込み |
| `restore_id` | 過去の正当な宣言を別の巻き戻しに使い回すこと(復元のたびに乱数で変わる) |
| `base_restore_id` | 端末に誤った切り戻し点を選ばせること。端末は「自分が居た系統のバックアップか」をこれで判断する |
| `head_seq` | 宣言した復元点より古い状態を見せること(端末は `head_seq` が宣言より小さいサーバーを受け入れない) |
| `declared_at` | 古い宣言の再利用。端末は受け入れ済みの宣言より大きい値だけを受け入れる |

- 宣言が保証するのは「管理者がこの `restore_id` の復元を行った」ことだけで、**復元された中身の正しさは保証しない**(管理者は他人の保管庫を読めないため、内容の要約には署名できない)。中身は従来どおり、アイテムの AEAD(AD に ID と版)と版の検査で守る。
- **管理者の端末の手順**: 同期で `restore_id` の変化を検出 → 「サーバーが復元されました。あなたが復元しましたか」を表示 → `GET /v1/admin/status` の `restore` から確認コードを計算して表示 → 管理者が `gilkaxad restore` の出力と見比べて承認(T14 の指紋の照合と同じ考え方。自分が行っていない復元や、復元後に差し替えられた DB を見分ける)→ `declared_at = max(端末の時計, 受け入れ済みの宣言時刻 + 1)` で署名 → `POST /v1/admin/restore-declaration` → 自分も下の受け入れ条件を通して巻き戻す。画面には、失われる範囲(自分のカーソルと `head_seq` の差)と「復元で巻き戻る管理操作」(下記)の確認項目を出す。
- サーバーは宣言を `restore_declaration` テーブルに保存し(付録 C)、`GET /v1/restore-declaration` で返す。サーバーは署名を検証しない(承認署名と同じ。A.5)。

#### 端末の受け入れ条件

端末は `restore_id`・`restore_head_seq`(受け入れた宣言の `head_seq`。初期 0)・`declared_at_floor`(受け入れた宣言時刻。初期値は導入時刻 − 1 日【仮定】)を保存する。導入・新端末登録・復旧の直後は、サーバーの `restore_id` をそのまま採用する(保存データが無く、巻き戻すものが無い)。判定は次の順(正は `protocol/vectors/restore_acceptance.json`)。

| 順 | 条件 | 端末の動作 |
| -- | ---- | ---------- |
| 0 | `restore_id` が保存値と同じ | `head_seq` がカーソルと `restore_head_seq` 以上なら通常の同期。小さければ `RollbackSuspected`(従来どおり。宣言が添えられていても巻き戻さない) |
| 1 | `restore_id` が違い、宣言が無い(404) | `RestorePending`(「サーバーが復元された可能性があります。管理者の確認待ち」)。pull も push もしない。ローカルの閲覧・編集は続けられ、変更は Outbox に溜まる |
| 2 | 宣言の `server_id` が固定値と違う / `restore_id` がサーバーの提示と違う | `RollbackSuspected`(別の復元の宣言の使い回し)。同期しない |
| 3 | 署名が固定済みの管理者署名公開鍵で検証できない | `RollbackSuspected`(偽の宣言)。同期しない |
| 4 | `declared_at <= declared_at_floor` | `RollbackSuspected`(過去の宣言の再利用)。同期しない |
| 5 | `declared_at >` 端末の時計 + 1 日 | `RollbackSuspected`(時計の異常。受け入れると以後の正当な宣言を拒否してしまう)。同期しない |
| 6 | サーバーの `head_seq <` 宣言の `head_seq` | `RollbackSuspected`(宣言より古い状態)。同期しない |
| 7 | すべて通過 | 受け入れて巻き戻す(下記) |

- 2〜6 は警告として表示し(理由を区別する)、自動では再試行で解消しない。管理者が正しい宣言を登録し直せば(同じ `restore_id` は置き換え)次の同期で通る。
- 受け入れ済みの `restore_id` を一覧で持つ必要はない。`declared_at` が必ず増えるので、同じ宣言・古い宣言は 4 で落ちる。
- `restore_id` が同じで `restore_declared` が true、かつ端末がその宣言をまだ記録していないとき(復元の直後・宣言の前に登録した端末)は、宣言を取得して検証し、`declared_at_floor` と `restore_head_seq` だけを引き上げる(巻き戻しはしない)。

#### 巻き戻しと送り直し

1. **受け入れ**(1 トランザクション): 切り戻し点 `cut` を決める。`base_restore_id` が自分の `restore_id` と同じ(自分が居た系統のバックアップ)なら `cut = head_seq`、違えば `cut = 0`(別の系統に戻された。共通部分を seq で判断できないので全部取り直す)。`cursor = min(cursor, cut)`。`seq > cut` のローカル確定版を「復元前の版」(`restore_orphan`)へ退避する(暗号文・版番号・作成者・作成時刻を保持。AD は元の版番号のままなので復号できる)。`restore_id` / `restore_head_seq` / `declared_at_floor` を更新する。未送信の変更(Outbox)は消さない。
2. **pull**: 通常どおり末尾まで取得する。受信した版が退避した版と同じ版番号・同じ暗号文なら、退避を取り消す(同じ版だった)。
3. **送り直しの計画**(pull の完了後。復号が要るので app 層、`PayloadRebaser` と同じ経路): 退避が残っているアイテムごとに、
   - 未送信の変更がある → その変更を、サーバーの最新版を土台にして作り直す(退避した版より新しい自分の編集なので、これだけを送る)。
   - 未送信が無く、サーバーの最新版が共通の土台(退避より前の最後の確定版。無ければ「アイテムなし」)のままで、退避のうち最も新しい版の作成者が自分 → その内容を `土台 + 1` の版として再暗号化して Outbox に入れる(削除の版なら DELETE)。途中の版は送らない。
   - サーバーの最新版が土台より進んでいる(復元後に誰かが書いた)→ 送り直さない。サーバーの版を現行値とし、退避した版は「復元前の版」として履歴に残してアイテムに印を付ける(古い内容で新しい編集を上書きしないため。利用者は履歴から選んで戻せる)。
   - 最も新しい版の作成者が他人 → M1 では送り直さない(退避と印だけ)。M1 は個人の保管庫だけなので、作成者は常に自分(別の端末で書いた版を含む)であり、この分岐には入らない。共有の保管庫(M2)では「編集者なら送り直す(作成者の表示は送り直した人に変わる)」を推奨するが、M2 の設計で決める。
4. **push**: 通常どおり。競合は既存の LWW(409 → 最新を取り込み再投稿)。同じメンバーの複数の端末が同じ版を送り直すと、同じ内容の版が重なることがある(害はない。M1 では許容)。
5. 1〜3 は 1 回の同期の中で行い、途中で止まったら次の同期で続きから行う(段階を保存する)。**データは消さない**: 退避した版は、送り直しがサーバーに受理されたものは通常の履歴と同じ 30 日、印が付いたものは利用者が解決するまで保持する【仮定】。

#### 復元点より後の管理操作(復元で巻き戻るもの)

バックアップより後に行った次の操作は、復元で無かったことになる。宣言の画面と `ops/recovery-server.md` に確認項目として載せる(M1 は自動で再実行しない)。

- **端末の無効化**: 無効化した端末が有効に戻る(T-18)。管理者は宣言の前後に「家族と端末」を確認し、無効化し直す。
- **パスワードの変更・復旧コードの作り直し**: サーバー上は古い資格情報・古い復旧コードに戻る。登録済みの端末はそのまま使えるが、新しい端末の登録には古いパスワードが要る。本人が変更し直す。
- **メンバーの参加・端末の登録・承認**: 復元点より後に登録した端末は `401 unknown_device` になる。同じメンバーの端末は新端末登録(A.4)をやり直す。復元点より後に参加したメンバーは招待からやり直す(新しいメンバーになるため、その端末のローカルの内容は自動では引き継がれない。M1 の制限)。

#### 管理者の署名鍵が手元に無い場合(家全体の被災)

- 復旧(`recovery-challenge` / `recover`)と新端末登録は同期を使わないので、`RollbackSuspected` / `RestorePending` の影響を受けない。新しい端末は保存データが無く、サーバーの `restore_id` をそのまま採用する。
- 順序: (1) `gilkaxad restore` → (2) 管理者がキットで復旧(管理者の `recovery_wrap` は署名鍵の種を含む。A.2a)→ (3) 管理者の端末が宣言を登録 → (4) 残っていた家族の端末が宣言を検証して巻き戻す。全員の端末が失われた場合は (3) をしなくても同期できるが、後から古い端末が見つかった場合に備えて宣言しておく。
- 管理者の端末もキットも無い場合は宣言できない(A-01 の管理者 1 人の制約。端末のローカルの内容は残るが、同期は再開できない)。

#### M1 の範囲

M1 で実装する: 系統の識別子、宣言の登録・取得・検証、受け入れ条件、巻き戻し、自分が作成者の版の送り直し、退避と印、管理者の宣言画面、手順書。M2 に送る: 印が付いたアイテムを選び直す専用の画面(M1 は履歴から戻す)、他人が作成した版の送り直し、同じ内容の重複の抑止、巻き戻った管理操作の自動再実行。

### B.4 サーバーが見るメタデータ(漏れる情報の明示)

保管庫 ID・アイテム ID・版・暗号文のサイズ・更新時刻・メンバーと役割・端末・接続時刻・IP(tailnet アドレス)。アイテムの種類・名称・タグ・本文は暗号化。サイズから種類を推測されうる(パディングで緩和)。

## 付録 C. サーバー保存スキーマ(M1、SQLite)

| テーブル | 主な列 | 備考 |
| -------- | ------ | ---- |
| `meta` | `schema_version`, `server_id`, `proto_version`, `age_recipient`(バックアップ公開鍵)、`restore_id`, `restore_epoch`, `restore_base_id`, `restore_head_seq`, `restored_at` | 前進のみのマイグレーション。`restore_*` は系統の識別子と直近の復元(付録 B.3a)。`restore_id` は NOT NULL、`restore_epoch` は既定 0、ほかは復元していなければ NULL |
| `member` | `id`, `display_name`, `role`, `personal_pk`, `account_auth_pk`, `kdf_salt`, `kdf_params`, `e_wrap_personal_sk`, `approval_sig`, `admin_sign_wrap`, `recovery_wrap`, `recovery_auth_pk`, `created_at`, `status` | `e_wrap_*` と `admin_sign_wrap` は AK 由来の鍵で暗号化。`recovery_wrap`(NOT NULL)は個人秘密鍵(管理者は署名鍵の種も)を復旧コード RC とシークレットキー SK から導いた `K_rcsk_wrap` で包んだ封筒(member 72 / admin 104 バイト、AD は `GKX-RECOVERY-v1` ‖ accountId)、`recovery_auth_pk`(NOT NULL)は復旧用 Ed25519 公開鍵。どちらも導入時に必ず作る。RC 自体はどこにも保存しない。`display_name` は承認対象の識別用。`admin_sign_wrap` は管理者だけが値を持つ(`role<>'admin'` なら NULL の CHECK)。role=admin は 1 行まで(部分 UNIQUE インデックス `member_single_admin`、A-01) |
| `device` | `id`, `member_id`, `sign_pk`, `name`, `status`(active / revoked)、`last_seen` | 無効化で同期拒否 |
| `invite` | `token_hash`, `role`(admin / member、CHECK)、`created_by`(NULL = サーバーが発行した初代管理者の招待)、`expires_at`, `used_at` | 使い切り。未使用の admin 招待は 1 件まで(部分 UNIQUE インデックス `invite_single_open_admin`) |
| `vault` | `id`, `kind`(personal / shared), `meta_blob`(暗号化)、`created_at` | `meta_blob` は保管庫の鍵で暗号化(Q-13) |
| `membership` | `vault_id`, `member_id`, `role`(editor / viewer)、`key_generation` | M2 で共有を使う |
| `vault_key_wrap` | `vault_id`, `member_id`, `key_generation`, `wrapped_vk`(box_seal) | |
| `item_version` | `vault_id`, `item_id`, `version`, `seq`, `blob`, `deleted`, `author_member`, `created_at` | 全版を保持(履歴)。主キー `(vault_id, item_id, version)` |
| `change_log` | `seq`, `vault_id`, `kind`, `ref` | 同期の取得元 |
| `request_nonce` | `device_id`, `nonce`, `ts` | リプレイ防止。短期で削除 |
| `ops_event` | `ts`, `kind`, `detail`(内容を含まない) | セルフチェック・バックアップ結果 |
| `restore_declaration` | `restore_id`(主キー)、`base_restore_id`, `head_seq`, `declared_at`, `sig`(64B)、`posted_by_device`, `posted_at` | 管理者の「復元の宣言」(付録 B.3a)。現在の `meta.restore_id` の行を返す。同じ `restore_id` は置き換え。過去の行はバックアップと一緒に残ってよい(端末が再利用を拒否する) |
| (M2) `recovery_*` | 家族リカバリー用 | M1 では作成しない |

2026-11-28 改訂(Phase 4 で確定): 上の表を `server/migrations/0001_init.sql` に合わせた(`member.display_name`、`member.admin_sign_wrap`、`invite.role` の追加と 2 つの部分 UNIQUE インデックス)。表にない制約は SQL が正で、`item_version` の主キーは変わっていない。

2026-11-28 改訂(Phase 4、FR-009 の復旧コード): `member` に `recovery_wrap` と `recovery_auth_pk`(いずれも NOT NULL)を足した(`server/migrations/0001_init.sql`。未適用のため 0001 を直接直した。列の位置は `admin_sign_wrap` の次)。

2026-11-28 改訂(レビュー指摘、復元の宣言): `meta` に `restore_*` の 5 列、`restore_declaration` テーブルを足す設計にした。**SQL は未反映**で、マイグレーションの追加は タスク T70 で行う。

## 付録 D. 脅威モデル

| ID | 脅威 | 守り | 残るリスク |
| -- | ---- | ---- | ---------- |
| T-01 | サーバー乗っ取り(読み取り) | 暗号文のみ。パスワード検証子なし。2SKD でオフライン推測にシークレットキーが必要 | メタデータ(付録 B.4)の露出 |
| T-02 | サーバー乗っ取り(書き込み・ロールバック・入れ替え) | AEAD の AD に ID・版を束縛。版逆行を検出 | 全面的な巻き戻し・差し止め(可用性)は検出が限定的 |
| T-03 | Tailscale 社の侵害 | Tailnet Lock、TLS の SPKI 固定(WireGuard の外側でも保護) | tailnet への到達性を失う(可用性) |
| T-04 | 端末紛失 | Secure Enclave + 生体、管理者による無効化 | 端末内の暗号文は消せない(重要アイテムの変更を促す) |
| T-05 | フィッシング | 接続先は QR の指紋固定、URL 手入力不可 | — |
| T-06 | 共有時の公開鍵すり替え(悪意あるサーバー) | 管理者署名のメンバー公開鍵のみに包む(A.5) | 管理者端末の侵害 |
| T-07 | 家族リカバリーの悪用 | 2 断片、対面 QR 照合、48 時間待機、本人端末の検知と停止 | アプリを長期間開かない本人は検知できない(PRD リスク) |
| T-08 | 配布経路の侵害 | §12.5 | ゼロにはならない(外部レビューで低減) |
| T-09 | 取り込みデータによる攻撃 | 入力制限とファジング | — |
| T-10 | バックアップの漏洩 | `age` 公開鍵宛て。秘密鍵はサーバーに置かない | 管理者の秘密鍵の保管ミス |
| T-11 | 侵害された家族の端末 | 管理者による無効化と鍵の世代更新(M2) | 端末が見た内容は控えられている |
| T-12 | 時計操作によるリプレイ | ノンス + 時刻窓、署名にメソッド・パス・本文ハッシュ | — |
| T-13 | リカバリーキットの盗難・紛失(2026-11-28 改訂(Phase 4、FR-009 の復旧コード)) | キットには SK と復旧コード RC の両方が載るため、**キットを手にした者はパスワードなしで復旧でき、そのメンバーとして保管庫を読める**(FR-009 の「キットだけで復旧」の裏返し。A.2 だけならキットがあってもパスワードが必要だった)。守り: (1) **キットは物理的に厳重に保管する**(金庫等。導入の保存確認で警告し、写真・クラウド保存を勧めない)。RC と SK を別の紙・別の場所に分けて保管してもよい。(2) **サーバーは tailnet 内からしか到達できない**(§12.3)ので、キットだけでは外部から復旧できず、tailnet に入れる端末も要る。(3) **レート制限**(`recovery-challenge` / `recover` は IP 単位とメンバー単位で厳しく制限。§8.1)。(4) RC は 128 ビット乱数で推測できず、サーバーの全データを奪われても `recovery_wrap` はオフラインで開けない(T-01)。(5) 復旧した端末は管理者の「家族と端末」に表示され、管理者が無効化できる。盗難に気付いたら RC を作り直す(`PUT /v1/me/credentials`)と古いキットの RC は使えなくなる | キットを物理的に盗まれ、かつ tailnet に入れる端末を持つ者に対しては技術的な守りがない(復旧は管理者の承認を要しない設計)。端末に残る SK と RC を分離したため、端末の盗難だけでは乗っ取られない(T-04)。復旧の通知はプッシュしない(管理者の画面に出るだけ) |
| T-14 | 復旧コード RC の入力ミス・推測(2026-11-28 改訂(Phase 4、FR-009 の復旧コード)) | 128 ビット乱数。`recovery_wrap` はクライアントが先に開いて検証でき(A.4)、誤りならサーバーに何も送らない。未知のメンバーにも同形式で応答し存在を隠す | — |

| T-15 | 復元の宣言の再利用(2026-11-28 改訂(レビュー指摘、復元の宣言)): 侵害されたサーバーが、過去の正当な宣言を使って別の巻き戻しを通す | 宣言は `server_id`・`restore_id`・`base_restore_id`・`head_seq`・`declared_at` を束縛する。端末は、`restore_id` がサーバーの提示と一致、`declared_at` が受け入れ済みの宣言より大きい、サーバーの `head_seq` が宣言以上、のすべてを要求する。`restore_id` が変わらない巻き戻しは従来の検出で止まる(付録 B.3a) | 過去の宣言をまだ受け入れていない端末(その復元の間ずっとオフラインだった端末)には、その宣言の時点の系統を「最新」として見せられる(更新の差し止めと同じで、T-02 の残るリスクの範囲)。新しく登録した端末の下限は導入時刻 − 1 日なので、それより古い宣言は使えない |
| T-16 | 偽の宣言(同上): サーバーや一般メンバーが宣言を作る | 管理者署名鍵(Ed25519)の署名を、端末が固定している管理者署名公開鍵で検証する。接頭辞 `GKX-RESTORE-v1` で承認署名と用途を分ける。サーバーは署名を検証しない(信頼しない) | 宣言は復元された中身の正しさを保証しない。正当な復元と同時にサーバーが侵害されていると、宣言の `head_seq` 以上の範囲で古い状態を見せられる(アイテム単位の版の検査は残る) |
| T-17 | 管理者署名鍵の侵害(同上) | 鍵は管理者の端末(A.6)と `admin_sign_wrap` / `recovery_wrap` の中だけ。宣言には人間による確認コードの照合を挟む(マルウェアによる自動署名は防げないが、誤操作は防ぐ) | 管理者署名鍵とサーバーの両方を握られると、任意の巻き戻しを正当な復元として通せる(T-06 と同じ前提。管理者の端末の侵害は家族全体に及ぶ) |
| T-18 | 正当な復元で管理操作が巻き戻る(同上): 無効化した端末が有効に戻る、古いパスワード・古い復旧コードが有効に戻る | 宣言の画面と復旧手順書に確認項目を載せ、管理者が無効化をやり直す・本人がパスワードを変え直す(付録 B.3a) | M1 は自動で再実行しない。復元から再実施までの間、無効化したはずの端末が同期できる(復元点までの内容は元々その端末が見ていた範囲) |

## 付録 E. PRD との対応(M1)

| FR | 主な設計箇所 |
| -- | ------------ |
| FR-001 | §3.1 サーバー、§11.1、§13.2、付録 C |
| FR-002 | 付録 A.4、§12.3、B.2 |
| FR-003 | 付録 A.1 / A.2 |
| FR-004 | 付録 A.3、C |
| FR-005 | 付録 A.6、§6.1 |
| FR-006 | §5.1、付録 A.3(アイテム暗号) |
| FR-007 | §6、付録 B.3 |
| FR-008 | 付録 B.3 |
| FR-009 | 付録 A.2a(復旧コード)、A.3、A.4(キットと復旧)、付録 D T-13 |
| FR-010 | 付録 A.4 |
| FR-011 | §8.1、§12.4、A.4 |
| FR-012 | ADR-010、付録 C(`age_recipient`) |
| FR-013 | 付録 B.2 |
| FR-014 | 付録 A.4(新端末登録・マスターパスワード忘却からの復旧)、ADR-010、§13.5 |
| FR-015 | §12.5 |

## 付録 F. 参照した一次情報

調査はこのセッションの WebSearch(検索結果の要約)による。本文の【仮定】は、検索で確認できなかったか、確認が要約にとどまるため、M1 のスパイク(§13.5)で一次情報に当たって確認する。

| 項目 | URL | 確認できたこと / 残った不確実性 |
| ---- | --- | ------------------------------- |
| KMP + libsodium | https://github.com/ionspin/kotlin-multiplatform-libsodium | Android / iOS ターゲットあり(旧版の一覧)。Argon2id・crypto_box の公開 API は未確認(S-1)。別プロジェクトの `multiplatform-crypto` が Argon2 を持つ |
| 同上(一覧) | https://klibs.io/project/ionspin/kotlin-multiplatform-libsodium | 最新版表記が 0.9.x(一覧間で不一致)。保守状況は要確認 |
| libsodium Argon2id | https://doc.libsodium.org/password_hashing/default_phf | INTERACTIVE 64 MiB、MODERATE 256 MiB・約 0.7 秒。ops の値と SENSITIVE の値は未再確認 |
| 1Password 2SKD | https://agilebits.github.io/security-design/ (`apsk.html`, `deepKeys.html`) | 2SKD の目的と構成要素(パスワード、128 ビット Secret Key、アカウント ID、ソルト)。パラメータ詳細は未読 |
| iOS AutoFill 資格情報プロバイダ | https://developer.apple.com/documentation/authenticationservices/ascredentialproviderviewcontroller | 拡張は `ASCredentialProviderViewController` を継承。パスキーは iOS 17 以降 |
| パスキー登録 API | https://developer.apple.com/documentation/authenticationservices/ascredentialproviderviewcontroller/prepareinterface(forpasskeyregistration:).md | 登録用 UI の準備メソッド |
| パスキー要求 | https://developer.apple.com/documentation/authenticationservices/aspasskeycredentialrequestparameters.md | iOS 17.0 以降 |
| iOS 17 の既知問題 | https://developer.apple.com/forums/thread/747286 | 一部の iOS 17 でリスト取得メソッドが呼ばれない問題が 17.4 で修正(Apple エンジニアの回答) |
| CXP(エクスポート) | https://developer.apple.com/documentation/authenticationservices/ascredentialexportmanager.md | iOS 26 / macOS 26 で OS が CXP を実装 |
| CXP(インポート) | https://developer.apple.com/documentation/authenticationservices/ascredentialimportmanager.md | `importCredentials(token:)` |
| CXP の状況 | https://fidoalliance.org/biometric-update-bitwarden-among-first-to-implement-fido-credential-exchange-standards-on-ios-26/ | 仕様は FIDO の CXP / CXF(ドラフト)。カウンター付きパスキーは移行不可 |
| CXP の注意 | https://developer.apple.com/forums/thread/819382 | 第三者アプリが Apple パスワードの書き出し先一覧に出ない事例(M2 で実機確認) |
| Tailscale コンテナ | https://tailscale.com/docs/features/containers/docker/docker-params | `TS_AUTHKEY`、`TS_STATE_DIR`、`TS_SERVE_CONFIG` |
| Tailscale compose | https://tailscale.com/kb/1453/service-collection | compose での sidecar 構成 |
| Tailscale 単体 Docker | https://tailscale.com/docs/features/containers/docker/how-to/connect-docker-standalone | 公式手順 |

未確認(検索では確認できなかった)項目: Tailnet Lock とコンテナの相互作用、Secure Enclave の ECIES 包みと `biometryCurrentSet` の公式記述、Android StrongBox、`modernc.org/sqlite` の保守状況、cosign の手順、`age` の仕様、iOS 拡張のメモリ上限。これらは S-1〜S-6 と M3 のスパイクで一次情報を確認する。

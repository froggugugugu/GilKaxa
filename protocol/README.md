# protocol/ — HTTP 契約と相互運用テストベクタ

Go のサーバー(`server/`)と Kotlin のクライアント(`shared/`)が共有する契約。ここが仕様の正で、両側はここに合わせる。

| ファイル | 内容 |
| -------- | ---- |
| `openapi.yaml` | OpenAPI 3.1。M1 の全エンドポイント、ヘッダ(`X-GK-Proto` / `X-GK-Device` / `X-GK-Ts` / `X-GK-Nonce` / `X-GK-Sig`)、共通エラー形式、409 / 426 / 403 の本文 |
| `vectors/` | 相互運用テストベクタ(JSON)、JSON Schema、生成スクリプト。詳細は `vectors/README.md` |

出典は `output/design/ARCH_GilKaxa.md`(§8.1、§12.4、付録 A・B・C)。設計に書かれていない決定は、OpenAPI の説明文とベクタの `source` に【仮定】と書いてある。

## コマンド(Docker のみ。イメージのタグは Makefile で固定)

```sh
make protocol-validate   # openapitools/openapi-generator-cli:v7.12.0 で openapi.yaml を検証
make vectors-gen         # 固定シードでベクタを再生成(PyNaCl 1.5.0 = libsodium)
make vectors-check       # 再生成の一致 + JSON Schema 検証 + 別経路の libsodium での再検証
```

## 契約の要点

- バイナリは標準 Base64(パディングあり)、ID は小文字 UUID、時刻は Unix 秒。
- エラーは常に `{"error":{"code","message"}}`(JSON)。409 は `latest`(最新版)、426 は `proto` / `min_proto`、403 は `error.code` で理由(`viewer_cannot_write` など)を返す。
- `X-GK-Proto` は `GET /v1/hello` 以外で必須。現行と一つ前を受理し、それ以外・欠落・非整数は 426。
- 認証が「端末署名」の操作は、canonical `method \n path+query \n sha256(body) hex \n ts \n nonce \n proto` を Ed25519 で署名する。

## 2026-11-28 改訂(Phase 4 で確定)

- 初代管理者: `invite.role`(admin / member)。redeem は招待の role でメンバーを作る。admin の redeem は `admin_sign_wrap` が必須で、状態は最初から `active`。すでに管理者が居れば `409` `admin_exists`。
- 管理者署名鍵: `member.admin_sign_wrap`(`AdminSignWrap`)を redeem の要求と、enroll-device / `GET /v1/me` の応答に追加(管理者以外の応答は null)。AD の違いはベクタ `admin_sign_wrap` で固定。
- `POST /v1/auth/challenge` は署名なしで challenge・`kdf_salt`・`kdf_params` を返し、未知のメンバーには決定論的な偽ソルトを返す(ベクタ `auth_challenge`)。
- 設計書(`output/design/ARCH_GilKaxa.md`)の付録 A.3 に、ベクタで固定した形式の表を足した。ベクタは 10 ファイルになった。

## 2026-11-28 改訂(Phase 4、FR-009 の復旧コード)

- 復旧コード RC(128 ビット乱数、キットにだけ印字)を足した。`redeem` に `recovery_wrap` と `recovery_auth_pk` を必須で追加(`member.recovery_wrap` / `recovery_auth_pk`)。
- 新規: `POST /v1/auth/recovery-challenge`(署名なし。challenge と `recovery_wrap`。未知のメンバーにも同形式)、`POST /v1/auth/recover`(復旧署名。端末登録と資格情報の置き換えを同一トランザクションで)、`PUT /v1/me/credentials`(通常のパスワード変更と RC の作り直し)。
- 署名検証の順序を「端末 → 窓 → 署名 → ノンス」に直した。403 の `error.code` に `last_active_device` を追加し、一覧を整理した。
- ベクタは 12 ファイルになった(`recovery_wrap`、`recover_signature` を追加。`request_signature` に PUT /v1/me/credentials の 1 件を追加)。

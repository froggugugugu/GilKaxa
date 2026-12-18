# データモデル

列の詳細は各定義を正とする。サーバーは `server/migrations/`(`0001_init.sql`、`0002_restore.sql`)、ローカル DB は `shared/storage/src/commonMain/sqldelight/gkx/storage/db/Storage.sq`。ここには表の一覧、主キー、制約の要点だけを書く。

## サーバー(SQLite、`server/migrations/`)

全テーブルは `STRICT`。時刻は Unix 秒の INTEGER、ID は小文字 UUID の TEXT、鍵・署名・暗号文は BLOB。

| テーブル | 主キー | 要点 |
| -------- | ------ | ---- |
| `meta` | `id`(常に 1) | `schema_version`、`server_id`、`proto_version`、`age_recipient`(NULL 可)。`0002` で系統の識別子 `restore_id`(乱数 16 バイトの 16 進)・`restore_epoch`(復元の回数)・直近の復元の記録(`restore_base_id` / `restore_head_seq` / `restored_at`)を追加 |
| `restore_declaration` | `restore_id` | 管理者の復元の宣言(`0002`)。署名は検証せず保存し、検証は端末が行う。再復元で `meta.restore_id` が変わると新しい ID の行は無い(= 未宣言)。過去の行は残る |
| `member` | `id` | 管理者は `role = 'admin'` の部分一意インデックス `member_single_admin` で 1 人に限る。`recovery_wrap` と `recovery_auth_pk` を持つ |
| `device` | `id` | `member_id` で索引。端末の署名公開鍵を持つ |
| `invite` | `token_hash`(SHA-256 の 32 バイト) | 平文のトークンは保存しない。`role` は admin / member。未使用の admin 招待は部分一意インデックス `invite_single_open_admin` で 1 件に限る |
| `vault` | `id` | 保管庫 |
| `membership` | `(vault_id, member_id)` | 保管庫のメンバーと権限 |
| `vault_key_wrap` | `(vault_id, member_id, key_generation)` | 世代ごとの保管庫鍵の包み |
| `item_version` | `(vault_id, item_id, version)` | 全版を保持(履歴)。`seq` は一意インデックス `item_version_seq` |
| `change_log` | `seq`(AUTOINCREMENT) | 同期の変更列。`(vault_id, seq)` で索引 |
| `request_nonce` | `(device_id, nonce)` | リプレイ防止。`ts` で索引し、古い行は削除ジョブが消す |
| `auth_challenge` | `(purpose, challenge)` | 認証チャレンジ。`expires_at` で索引 |
| `ops_event` | — | 運用イベント(`member_recovered`、`backup` / `backup_failed`、`self_check` / `self_check_failed` = detail は異常の項目の ID のカンマ区切り、など)。`ts` で索引。保持期間(`GILKAXA_OPS_EVENT_RETENTION_DAYS`。既定 90 日)を過ぎたものは消す。例外として、最後のバックアップの結果と直近の復旧は最新の 1 件ずつを残す(`/v1/admin/status` に出すため) |

- 時刻の逆行判定は `seq` を基準にする(端末の時計を使わない)。
- `restore_id` は DB の初期化時と、`gilkaxad restore` / `mark-restored` のたびに作り直す。hello と sync の応答が返し、端末は保存値と違うとき同期を止める。
- マイグレーションは前進のみ。既存 DB への適用前に `VACUUM INTO` でバックアップを作る(`server/internal/store/migrate.go`)。

### 暗号の封筒と AD

| 用途 | KDF の文脈 / AD | 定義 |
| ---- | --------------- | ---- |
| 端末鍵・アカウント鍵 | `GKX-SK-v1` / `GKX-AK-v1` | ARCH 付録 A.2 |
| 個人秘密鍵の包み(E_wrap) | `GKX-EWRAP-v1` | `member.e_wrap_personal_sk`。ARCH 付録 A.3 |
| 保管庫の鍵の包み | AD なし(`crypto_box_seal`) | `vault_key_wrap.wrapped_vk`。ARCH 付録 A.3 |
| 管理者署名鍵の包み | `GKX-ADMINSIGN-v1` | `member.admin_sign_wrap`。E_wrap と同じ封筒で AD だけ異なる |
| 復旧コードの包み | `GKX-RC-v1`、`GKX-RECOVERY-v1` | `member.recovery_wrap`。ARCH 付録 A.2a |
| 復元の宣言の署名 | `GKX-RESTORE-v1` | `POST /v1/admin/restore-declaration`。付録 B.3a |
| 復旧の署名 | `GKX-RECOVER-v1` | `POST /v1/auth/recover` |
| 資格情報の変更の署名 | `GKX-CREDCHANGE-v1` | `PUT /v1/me/credentials` |
| 偽ソルト・偽の復旧封筒(未知のメンバー用) | `GKX-FAKESALT-v1` / `GKX-FAKERECOVERY-v1` | 応答時間と応答の形で在不在を区別させない |

- アイテムの AD には版番号が入る。409 の後は暗号文を作り直す。
- 端末署名のヘッダと canonical は `protocol/openapi.yaml` の `info.description` と付録 B.1 に従う。

## ローカル DB(SQLDelight、`Storage.sq`)

| テーブル | 主キー | 要点 |
| -------- | ------ | ---- |
| `schema_version` | `id`(常に 1) | 独自のマイグレーション版(`PRAGMA user_version` は使わない) |
| `vault` | `id` | `kind` は personal / shared |
| `membership` | `(vault_id, member_id)` | `role` は editor / viewer |
| `vault_key_wrap` | `(vault_id, member_id, key_generation)` | 世代ごとの鍵の包み |
| `item_version` | `(vault_id, item_id, version)` | 全版を保持。`seq` は未送信の間 NULL |
| `sync_state` | `id`(常に 1) | `cursor` は最後に適用した `change_log.seq` |
| `outbox` | `id`(AUTOINCREMENT) | 未送信の変更。`id` 昇順が送信順。`kind` は item_put / item_delete |
| `restore_state` | `id`(常に 1) | 受け入れ済みの `restore_id`・宣言の `head_seq` と `declared_at`(下限)・再同期の `phase`(none / pulling / replan)。スキーマ版 2 で追加 |
| `restore_orphan` | `id`(AUTOINCREMENT) | 巻き戻しで退避した、復元前の確定版(暗号文のまま)。`(restore_id, vault_id, item_id, version)` が一意。`state` は pending / resent / marked。データを消さないための退避先 |

- 値はすべて暗号文のまま保存し、平文の列は持たない。
- `STRICT` は付けない(SQLDelight の既定方言の制約)。
- 1 行だけのテーブルは `id = 1` の CHECK で強制する。

## 重要なバリデーションルール

- 復元の宣言は端末が検証する(判定は `RestoreAcceptance`、ベクタは `protocol/vectors/restore_acceptance.json`)。宣言のない `restore_id` の変化は `Pending`(同期しない)。`declared_at` は受け入れ済みの下限より新しいことで再利用を拒み、未来(+1 日超)も拒む。
- 管理者は 1 人(部分一意インデックスで強制)。初代管理者の招待は初回起動で 1 件だけ発行する。
- `X-GK-Ts` は現在時刻との差が ±300 秒を超えると拒否する。`X-GK-Nonce` は窓の中で再利用できない。
- `X-GK-Proto` は現行版と一つ前だけを受理する(現行版 1)。
- 版の判定順は 権限(403)→ 存在(404)→ `base_version`(409)。

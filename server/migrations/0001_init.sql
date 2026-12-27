-- 0001_init: gilkaxad M1 のサーバースキーマ(ARCH 付録 C)。前進のみ(down は持たない)。
--
-- 実行規約(S-5):
--  - マイグレーションランナーが BEGIN IMMEDIATE → このファイル → PRAGMA user_version = 1 → COMMIT を同一接続で行う。
--    このファイルに BEGIN / COMMIT / PRAGMA user_version は書かない。
--  - 全テーブル STRICT(SQLite 3.37 以降。modernc.org/sqlite v1.63.0 は 3.54.1)。blob 列に BLOB 以外は入らない。
--  - 外部キーは接続ごとに PRAGMA foreign_keys = ON が必要(DSN の _pragma=foreign_keys(1))。
--  - 時刻はすべて Unix 秒の INTEGER。ID は小文字 UUID の TEXT、鍵・署名・暗号文は BLOB(Base64 は API 層だけ)。
--  - M2 の家族リカバリー用の recovery_* テーブルは作らない(M2 のマイグレーションで追加する)。
--    member.recovery_wrap / recovery_auth_pk は FR-009 の復旧コード(RC)用の列で、M1 から持つ(ARCH 付録 A.2a、2026-11-28 改訂)。

-- サーバー自身の情報。1 行だけ(id = 1)。行は初回起動時にアプリが INSERT する(server_id は実行時に生成)。
-- schema_version は PRAGMA user_version と同じ値をアプリが保つ(診断用)。
CREATE TABLE meta (
  id             INTEGER PRIMARY KEY CHECK (id = 1),
  schema_version INTEGER NOT NULL,
  server_id      TEXT    NOT NULL,
  proto_version  INTEGER NOT NULL,
  age_recipient  TEXT                       -- バックアップ暗号化用の age 公開鍵。未設定は NULL
) STRICT;

CREATE TABLE member (
  id                  TEXT PRIMARY KEY,
  display_name        TEXT NOT NULL,        -- 【仮定】付録 C にない列。管理者が承認対象を識別するために追加
  role                TEXT NOT NULL CHECK (role IN ('admin', 'member')),
  personal_pk         BLOB NOT NULL,        -- X25519 公開鍵 32B
  account_auth_pk     BLOB NOT NULL,        -- Ed25519 公開鍵 32B
  kdf_salt            BLOB NOT NULL,        -- Argon2id ソルト 16B
  kdf_params          TEXT NOT NULL,        -- JSON: {"alg":"argon2id13","opslimit":N,"memlimit":N}
  e_wrap_personal_sk  BLOB NOT NULL,        -- AK 由来の鍵で暗号化した個人秘密鍵(nonce ‖ ct ‖ tag)
  approval_sig        BLOB,                 -- 管理者の署名。未承認は NULL
  admin_sign_wrap     BLOB,                 -- 管理者署名鍵(Ed25519 の種)を wrapKey で包んだ封筒(nonce ‖ ct ‖ tag、AD は "GKX-ADMINSIGN-v1" ‖ accountId)。管理者だけが値を持つ
  recovery_wrap       BLOB NOT NULL,        -- 個人秘密鍵(管理者は管理者署名鍵の種も続けて)を復旧コード由来の K_rc_wrap で包んだ封筒(nonce ‖ ct ‖ tag、AD は "GKX-RECOVERY-v1" ‖ accountId。member 72B / admin 104B)。導入時に必ず作る
  recovery_auth_pk    BLOB NOT NULL,        -- 復旧用 Ed25519 公開鍵 32B(K_rc_auth の種から)。復旧コードと SK 以外から導けない
  created_at          INTEGER NOT NULL,
  status              TEXT NOT NULL CHECK (status IN ('pending', 'active', 'disabled')),
  CHECK (role = 'admin' OR admin_sign_wrap IS NULL)
) STRICT;
-- 管理者は 1 家庭 1 人(A-01)。サービスの検査に加え、DB でも 2 人目の admin を拒否する。
CREATE UNIQUE INDEX member_single_admin ON member (role) WHERE role = 'admin';

CREATE TABLE device (
  id         TEXT PRIMARY KEY,
  member_id  TEXT NOT NULL REFERENCES member (id),
  sign_pk    BLOB NOT NULL,                 -- Ed25519 公開鍵 32B
  name       TEXT NOT NULL,
  status     TEXT NOT NULL CHECK (status IN ('active', 'revoked')),
  last_seen  INTEGER
) STRICT;
CREATE INDEX device_member ON device (member_id);

CREATE TABLE invite (
  token_hash  BLOB PRIMARY KEY,             -- SHA-256(トークン) 32B。平文は保存しない
  role        TEXT NOT NULL CHECK (role IN ('admin', 'member')), -- redeem で作るメンバーの役割。admin はサーバーが初回起動で 1 件だけ発行する
  created_by  TEXT REFERENCES member (id),  -- 【仮定】NULL = サーバーが初回起動で発行した最初の管理者招待(ブートストラップ)
  expires_at  INTEGER NOT NULL,
  used_at     INTEGER                       -- 使い切り。NULL = 未使用
) STRICT;
-- 未使用の admin 招待は同時に 1 件まで(A-01。管理者が居るかの検査はサービスと member_single_admin が受け持つ)。
CREATE UNIQUE INDEX invite_single_open_admin ON invite (role) WHERE role = 'admin' AND used_at IS NULL;

CREATE TABLE vault (
  id         TEXT PRIMARY KEY,
  kind       TEXT NOT NULL CHECK (kind IN ('personal', 'shared')),
  meta_blob  BLOB NOT NULL,                 -- 保管庫の鍵で暗号化(Q-13)
  created_at INTEGER NOT NULL
) STRICT;

CREATE TABLE membership (
  vault_id       TEXT NOT NULL REFERENCES vault (id),
  member_id      TEXT NOT NULL REFERENCES member (id),
  role           TEXT NOT NULL CHECK (role IN ('editor', 'viewer')),
  key_generation INTEGER NOT NULL CHECK (key_generation >= 1),
  PRIMARY KEY (vault_id, member_id)
) STRICT;
CREATE INDEX membership_member ON membership (member_id);

CREATE TABLE vault_key_wrap (
  vault_id       TEXT NOT NULL REFERENCES vault (id),
  member_id      TEXT NOT NULL REFERENCES member (id),
  key_generation INTEGER NOT NULL CHECK (key_generation >= 1),
  wrapped_vk     BLOB NOT NULL,             -- crypto_box_seal(VK, personal_pk)
  PRIMARY KEY (vault_id, member_id, key_generation)
) STRICT;

-- 全版を保持(履歴)。tombstone は deleted = 1 かつ blob が空。
CREATE TABLE item_version (
  vault_id      TEXT    NOT NULL REFERENCES vault (id),
  item_id       TEXT    NOT NULL,
  version       INTEGER NOT NULL CHECK (version >= 1),
  seq           INTEGER NOT NULL,           -- change_log.seq と同じ値
  blob          BLOB    NOT NULL,           -- nonce(24) ‖ ct ‖ tag(16)。tombstone は空
  deleted       INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0, 1)),
  author_member TEXT    NOT NULL REFERENCES member (id),
  created_at    INTEGER NOT NULL,
  PRIMARY KEY (vault_id, item_id, version)
) STRICT;
CREATE UNIQUE INDEX item_version_seq ON item_version (seq);

-- 同期の取得元。seq は単調増加(AUTOINCREMENT で削除後も再利用しない)。
CREATE TABLE change_log (
  seq      INTEGER PRIMARY KEY AUTOINCREMENT,
  vault_id TEXT NOT NULL,
  kind     TEXT NOT NULL CHECK (kind IN ('vault', 'membership', 'key_wrap', 'item')),
  ref      TEXT NOT NULL                    -- kind=item なら "item_id:version"、それ以外は対象の主キーを連結した文字列
) STRICT;
CREATE INDEX change_log_vault_seq ON change_log (vault_id, seq);

-- リプレイ防止。時刻窓(±300 秒)を過ぎたものは定期的に削除する。
CREATE TABLE request_nonce (
  device_id TEXT    NOT NULL,
  nonce     TEXT    NOT NULL,               -- X-GK-Nonce(Base64 文字列)
  ts        INTEGER NOT NULL,
  PRIMARY KEY (device_id, nonce)
) STRICT;
CREATE INDEX request_nonce_ts ON request_nonce (ts);

-- 認証用のチャレンジ(T16)。用途別に保存し(enroll = /v1/auth/challenge、recover = /v1/auth/recovery-challenge)、
-- 有効期限 120 秒・使い捨て(消費は DELETE)。未知のメンバーのチャレンジは保存しない。
CREATE TABLE auth_challenge (
  purpose    TEXT NOT NULL CHECK (purpose IN ('enroll', 'recover')),
  challenge  BLOB NOT NULL,                 -- 32B 乱数
  member_id  TEXT NOT NULL REFERENCES member (id),
  expires_at INTEGER NOT NULL,
  PRIMARY KEY (purpose, challenge)
) STRICT;
CREATE INDEX auth_challenge_expires ON auth_challenge (expires_at);

-- セルフチェック・バックアップ結果。detail に内容(アイテム名など)を入れない。
CREATE TABLE ops_event (
  ts     INTEGER NOT NULL,
  kind   TEXT    NOT NULL,
  detail TEXT    NOT NULL DEFAULT ''
) STRICT;
CREATE INDEX ops_event_ts ON ops_event (ts);

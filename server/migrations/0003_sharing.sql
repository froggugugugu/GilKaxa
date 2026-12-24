-- 0003_sharing: 共有の保管庫・鍵の世代・名簿(ADR-020)。前進のみ。
-- 実行規約は 0001 と同じ(BEGIN / COMMIT / PRAGMA user_version は書かない)。適用前に store.migrate が VACUUM INTO でバックアップする。
-- 列と表の追加だけで、既存の行は既定値のまま意味が通る(M1 のデータは「世代 1・匿名の包み・封じ直しなし」)。

-- 保管庫の持ち主・今の世代・作り直し待ち(ADR-020 判断 2 / 4 / 6)。
--  - owner_member: 持ち主(作成者)。メンバーの追加・除外・権限の変更・鍵の作り直しは持ち主だけ。
--    NULL = 持ち主が家族から外れ、管理者がまだ指名していない。個人の保管庫は本人で埋める(M1 の個人の保管庫のメンバーは本人 1 人)。
--  - key_generation: 保管庫の鍵の今の世代の正。作り直しのたびに 1 増える。
--  - rotation_pending: メンバーが外れたあと、まだ鍵を作り直していない。
ALTER TABLE vault ADD COLUMN owner_member TEXT REFERENCES member (id);
ALTER TABLE vault ADD COLUMN key_generation INTEGER NOT NULL DEFAULT 1 CHECK (key_generation >= 1);
ALTER TABLE vault ADD COLUMN rotation_pending INTEGER NOT NULL DEFAULT 0 CHECK (rotation_pending IN (0, 1));
UPDATE vault SET owner_member = (SELECT m.member_id FROM membership m WHERE m.vault_id = vault.id ORDER BY m.member_id LIMIT 1)
  WHERE kind = 'personal';

-- アイテム版を封じた鍵の世代と、封じ直しの印(判断 4 / 5)。どちらも平文の番号で、AD には入れない。
--  - resealed = 1: 内容を変えずに新しい世代の鍵で封じ直しただけの版(編集として数えない)。
ALTER TABLE item_version ADD COLUMN key_generation INTEGER NOT NULL DEFAULT 1 CHECK (key_generation >= 1);
ALTER TABLE item_version ADD COLUMN resealed INTEGER NOT NULL DEFAULT 0 CHECK (resealed IN (0, 1));

-- 鍵の包みの送り主(判断 1)。NULL = M1 の匿名の包み(crypto_box_seal。個人の保管庫)。
-- 値があれば送り主つきの包み(nonce ‖ crypto_box。平文に保管庫 ID と世代を含む)。サーバーは中身も送り主も検証しない(検証は端末)。
ALTER TABLE vault_key_wrap ADD COLUMN wrapped_by TEXT REFERENCES member (id);

-- 管理者が署名した名簿(判断 3)。最新の 1 件だけを持つ(id = 1 を置き換える)。
--  - members: 署名した内容(member_id・personal_pk・表示名・状態の配列。JSON。member_id の昇順)。端末はここから署名対象を組み立て直して検証する。
--  - sig: 管理者署名鍵の Ed25519 署名 64 バイト。サーバーは検証しない。
CREATE TABLE member_roster (
  id               INTEGER PRIMARY KEY CHECK (id = 1),
  version          INTEGER NOT NULL CHECK (version >= 1),
  members          TEXT    NOT NULL,
  sig              BLOB    NOT NULL,
  posted_by_device TEXT    NOT NULL,
  posted_at        INTEGER NOT NULL
) STRICT;

-- 保管庫から外れた記録(判断 8)。同期で「外れた」ことを本人と残りのメンバーへ届けるために持つ。
--  - seq: 外したときに change_log へ積んだ membership の変更の seq。本人には、この 1 件だけを届ける。
--  - role / key_generation: 外れる直前の値(同期の応答の形を保つため)。
--  - 同じ人を入れ直したら行を消す。もう一度外れたら新しい seq で置き換える。
CREATE TABLE membership_removed (
  vault_id       TEXT    NOT NULL REFERENCES vault (id),
  member_id      TEXT    NOT NULL REFERENCES member (id),
  seq            INTEGER NOT NULL,
  role           TEXT    NOT NULL CHECK (role IN ('editor', 'viewer')),
  key_generation INTEGER NOT NULL CHECK (key_generation >= 1),
  removed_at     INTEGER NOT NULL,
  PRIMARY KEY (vault_id, member_id)
) STRICT;
CREATE INDEX membership_removed_member ON membership_removed (member_id, seq);

-- 鍵の作り直しの記録(判断 5。T124)。運用の確認用で、内容を含まない。
--  - key_generation: 作り直した後の世代。removed_members: 同時に外したメンバーの ID(カンマ区切り。居なければ空)。
CREATE TABLE vault_rotation (
  vault_id        TEXT    NOT NULL REFERENCES vault (id),
  key_generation  INTEGER NOT NULL CHECK (key_generation >= 2),
  rotated_by      TEXT    NOT NULL REFERENCES member (id),
  removed_members TEXT    NOT NULL DEFAULT '',
  rotated_at      INTEGER NOT NULL,
  PRIMARY KEY (vault_id, key_generation)
) STRICT;

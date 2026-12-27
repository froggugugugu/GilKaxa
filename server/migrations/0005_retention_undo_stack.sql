-- 0005: 封じ直しの版の元の更新者・日時、取り消しの退避を完了ごとに積む(2026-12-25 人間の決定)。
-- BEGIN / COMMIT / PRAGMA user_version は書かない(ランナーが行う)。

-- 封じ直しだけの版(resealed = 1)に、元の更新者と更新日時を持たせる(ADR-020 判断 5)。
-- 古い世代の版は 30 日で消すので(削除ジョブ)、消えた後も「最後に編集した人と時刻」を返せるようにする。
--  - 入れるのはサーバー(前の版から写す。前の版も封じ直しなら、その版の値を引き継ぐ)。端末は申告しない。
--  - 封じ直しでない版と、このマイグレーションより前に封じ直された版は NULL。
ALTER TABLE item_version ADD COLUMN orig_author_member TEXT;
ALTER TABLE item_version ADD COLUMN orig_created_at INTEGER;

-- 家族リカバリーの取り消しのための退避を、完了ごとに 1 行にする(0004 は 1 人に 1 行で、いちばん古い 1 件だけだった)。
-- 30 日以内に 2 回目の復旧が有っても、どちらの完了も取り消せる(ADR-004 改訂)。
--  - id: 積んだ順(同じ人の中で、大きいほど後の完了)。ある完了を取り消すと、その行とそれより後の行を消す。
--  - 各行は、その完了が置き換える直前の資格情報と復旧コード。
--  - 30 日を過ぎた行は定期の削除ジョブが消す。
CREATE TABLE recovery_undo_stack (
  id                 INTEGER PRIMARY KEY AUTOINCREMENT,
  member_id          TEXT    NOT NULL REFERENCES member (id),
  request_id         TEXT    NOT NULL,
  completed_at       INTEGER NOT NULL,
  new_device_id      TEXT    NOT NULL,
  kdf_salt           BLOB    NOT NULL,
  kdf_params         TEXT    NOT NULL,
  account_auth_pk    BLOB    NOT NULL,
  e_wrap_personal_sk BLOB    NOT NULL,
  admin_sign_wrap    BLOB,
  recovery_wrap      BLOB    NOT NULL,
  recovery_auth_pk   BLOB    NOT NULL,
  UNIQUE (member_id, request_id)
) STRICT;
INSERT INTO recovery_undo_stack (member_id, request_id, completed_at, new_device_id, kdf_salt, kdf_params, account_auth_pk,
    e_wrap_personal_sk, admin_sign_wrap, recovery_wrap, recovery_auth_pk)
  SELECT member_id, request_id, completed_at, new_device_id, kdf_salt, kdf_params, account_auth_pk,
    e_wrap_personal_sk, admin_sign_wrap, recovery_wrap, recovery_auth_pk FROM recovery_undo ORDER BY completed_at, member_id;
DROP TABLE recovery_undo;
ALTER TABLE recovery_undo_stack RENAME TO recovery_undo;

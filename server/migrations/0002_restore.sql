-- 0002_restore: 系統の識別子と直近の復元(ARCH 付録 B.3a / C)。前進のみ。
-- 実行規約は 0001 と同じ(BEGIN / COMMIT / PRAGMA user_version は書かない)。適用前に store.migrate が VACUUM INTO でバックアップする。
--
--  - restore_id: 系統の識別子(16 バイト乱数の小文字 16 進 32 文字)。DB の初期化時(EnsureMeta)と gilkaxad restore / mark-restored のたびに作る。
--    ALTER TABLE ADD COLUMN の NOT NULL には既定値が要るので、いったん '' を入れて既存の行だけ乱数で埋める(meta が無い新規 DB は EnsureMeta が入れる)。
--  - restore_epoch: 復元の回数(既定 0)。表示とログ用。
--  - restore_base_id / restore_head_seq / restored_at: 直近の復元の記録。復元していなければ NULL。
ALTER TABLE meta ADD COLUMN restore_id TEXT NOT NULL DEFAULT '';
ALTER TABLE meta ADD COLUMN restore_epoch INTEGER NOT NULL DEFAULT 0;
ALTER TABLE meta ADD COLUMN restore_base_id TEXT;
ALTER TABLE meta ADD COLUMN restore_head_seq INTEGER;
ALTER TABLE meta ADD COLUMN restored_at INTEGER;
UPDATE meta SET restore_id = lower(hex(randomblob(16))) WHERE restore_id = '';

-- restore_declaration: 管理者の「復元の宣言」(付録 B.3a / C)。T71。
--  - 主キーは restore_id。同じ restore_id の再登録は置き換える。再復元すると meta.restore_id が変わり、新しい restore_id には行が無い(= 未宣言)。
--  - サーバーは sig を検証しない(検証は端末)。sig は 64 バイトの生値。過去の行は残ってよい(端末が再利用を拒否する)。
CREATE TABLE restore_declaration (
  restore_id       TEXT PRIMARY KEY,
  base_restore_id  TEXT NOT NULL,
  head_seq         INTEGER NOT NULL,
  declared_at      INTEGER NOT NULL,
  sig              BLOB NOT NULL,
  posted_by_device TEXT NOT NULL,
  posted_at        INTEGER NOT NULL
);

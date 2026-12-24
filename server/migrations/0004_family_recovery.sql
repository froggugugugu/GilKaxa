-- 0004_family_recovery: 家族リカバリー(FR-023。ADR-004 改訂)。前進のみ。
-- 実行規約は 0001 と同じ(BEGIN / COMMIT / PRAGMA user_version は書かない)。適用前に store.migrate が VACUUM INTO でバックアップする。
-- 表の追加だけで、既存の表は変えない。サーバーは復旧の秘密 RS を持たない(持つのは 2 つの断片のうち 1 つと、開けない封筒)。

-- 本人ごとの設定(判断 1)。
--  - version: 設定の版。設定し直すたびに本人の端末が大きくする。
--  - family_wrap: RS から導いた鍵で個人秘密鍵(管理者は管理者署名鍵の種も)を包んだ封筒(72 / 104 バイト)。サーバーは開けない。
--  - family_auth_pk: RS から導いた完了の署名鍵(Ed25519)の公開鍵。完了の要求の検証に使う。
CREATE TABLE recovery_config (
  member_id      TEXT    PRIMARY KEY REFERENCES member (id),
  version        INTEGER NOT NULL CHECK (version >= 1),
  family_wrap    BLOB    NOT NULL CHECK (length(family_wrap) IN (72, 104)),
  family_auth_pk BLOB    NOT NULL CHECK (length(family_auth_pk) = 32),
  created_at     INTEGER NOT NULL
) STRICT;

-- 承認者ごとの断片(判断 2)。M2 は本人 1 人につき 1 行(サービスが制限する。表は複数の承認者に広げられる形)。
--  - share_srv_enc: サーバーの断片(32 バイト)を、server_secret から導いた鍵で AEAD したもの(nonce 24 ‖ 暗号文 48)。
--    DB のファイルだけでは断片が出ない。
--  - approver_share: 承認者宛ての断片の包み(送り主つきの crypto_box。110 バイト)。サーバーは開けない。
CREATE TABLE recovery_share (
  member_id       TEXT    NOT NULL REFERENCES recovery_config (member_id),
  approver_member TEXT    NOT NULL REFERENCES member (id),
  version         INTEGER NOT NULL CHECK (version >= 1),
  share_srv_enc   BLOB    NOT NULL CHECK (length(share_srv_enc) = 72),
  approver_share  BLOB    NOT NULL CHECK (length(approver_share) = 110),
  created_at      INTEGER NOT NULL,
  PRIMARY KEY (member_id, approver_member),
  CHECK (member_id <> approver_member)
) STRICT;
CREATE INDEX recovery_share_approver ON recovery_share (approver_member);

-- 復旧の要求(判断 4)。承認者の端末が、対面で復旧の QR を読んだ後に始める。
--  - id: 新しい端末が作り、復旧の QR に入れた乱数の UUID。
--  - ephemeral_pk: 復旧の QR の一時の X25519 公開鍵。handoff_share: 承認者がその鍵宛てに包み直した断片(117 バイト)。
--    どちらも要求が終わった(停止・完了・失効)ときに NULL にする(終わった要求の材料を残さない)。
--  - started_by_device: 要求を始めた承認者の端末。その端末が無効にされたら、進行中の要求を失効させる。
--  - collected_at: 断片を初めて渡した時刻(渡していなければ NULL)。渡った事実は、要求が終わっても残す。
--  - state: 保存する状態。waiting(待機中。48 時間後は「受け取れる」)/ collected(受け取り済み・完了前)/
--    cancelled(停止)/ completed(完了)/ expired(設定のやり直し・家族の削除・サーバーの復元で失効)。
--    時間による「受け取れる」「失効」は requested_at と時刻から決め、行は書き換えない。
--  - requested_at: 承認者が始めた時刻(サーバーの時計)。48 時間の起点。
--  - updated_by_device: 状態を変えた端末(停止した端末・完了で登録した端末)。サーバーが変えたときは NULL。
CREATE TABLE recovery_request (
  id                TEXT    PRIMARY KEY,
  member_id         TEXT    NOT NULL REFERENCES member (id),
  approver_member   TEXT    NOT NULL REFERENCES member (id),
  config_version    INTEGER NOT NULL CHECK (config_version >= 1),
  ephemeral_pk      BLOB    CHECK (ephemeral_pk IS NULL OR length(ephemeral_pk) = 32),
  handoff_share     BLOB    CHECK (handoff_share IS NULL OR length(handoff_share) = 117),
  state             TEXT    NOT NULL CHECK (state IN ('waiting', 'collected', 'cancelled', 'completed', 'expired')),
  requested_at      INTEGER NOT NULL,
  updated_at        INTEGER NOT NULL,
  updated_by_device TEXT,
  started_by_device TEXT    NOT NULL REFERENCES device (id),
  collected_at      INTEGER,
  CHECK (state NOT IN ('waiting', 'collected') OR (ephemeral_pk IS NOT NULL AND handoff_share IS NOT NULL))
) STRICT;
CREATE INDEX recovery_request_member ON recovery_request (member_id, requested_at);
CREATE INDEX recovery_request_approver ON recovery_request (approver_member, requested_at);

-- 端末の登録と無効化の時刻(2026-12-25 人間の決定 H-1 / M-3)。
--  - created_at: 登録の時刻。家族リカバリーの取り消しで「復旧の前から有った端末」と「復旧の時とその後に登録された端末」を分ける。
--    このマイグレーションより前の端末は NULL(= 前から有った端末として扱う)。
--  - revoked_at: 無効化の時刻。無効化された本人の端末に、復旧の状態の確認と停止だけを許すかの判定に使う。
--    このマイグレーションより前に無効化された端末は NULL(= 許さない)。
ALTER TABLE device ADD COLUMN created_at INTEGER;
ALTER TABLE device ADD COLUMN revoked_at INTEGER;

-- 家族リカバリーの取り消しのための退避(H-1)。完了と同じ取引で、置き換える前の資格情報と復旧コードを 30 日間だけ残す。
-- 中身は、もともと member の行に有った値(公開鍵と、鍵で包んだ暗号文)で、平文の秘密は無い。
--  - 1 人に 1 行。退避が残っているあいだに次の完了が有っても、上書きしない(いちばん古い「復旧の前」に戻せるようにする。
--    乗っ取った相手が、もう一度復旧をやり直して退避を自分の値で上書きするのを防ぐ)。
--  - completed_at: 完了の時刻。これ以後に登録された端末を、取り消しで無効にする。
--  - 取り消したとき・30 日を過ぎたとき(定期の削除ジョブ)に消す。
CREATE TABLE recovery_undo (
  member_id          TEXT    PRIMARY KEY REFERENCES member (id),
  request_id         TEXT    NOT NULL,
  completed_at       INTEGER NOT NULL,
  new_device_id      TEXT    NOT NULL,
  kdf_salt           BLOB    NOT NULL,
  kdf_params         TEXT    NOT NULL,
  account_auth_pk    BLOB    NOT NULL,
  e_wrap_personal_sk BLOB    NOT NULL,
  admin_sign_wrap    BLOB,
  recovery_wrap      BLOB    NOT NULL,
  recovery_auth_pk   BLOB    NOT NULL
) STRICT;

-- 家族リカバリーで復旧された時刻と、その復旧が取り消された時刻(レビューの指摘。どちらも無ければ NULL)。
-- 本人のほかの端末への知らせ(同期の family_recovered_at / family_recovery_undone_at)の元。
-- 要求の行(recovery_request)は 90 日で消すので、そこからは読まない。
--  - 完了で family_recovered_at を入れ、family_recovery_undone_at を NULL に戻す。取り消しで family_recovery_undone_at を入れる。
ALTER TABLE member ADD COLUMN family_recovered_at INTEGER;
ALTER TABLE member ADD COLUMN family_recovery_undone_at INTEGER;

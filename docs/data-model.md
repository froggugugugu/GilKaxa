# データモデル

列の詳細は各定義を正とする。サーバーは `server/migrations/`(`0001_init.sql`、`0002_restore.sql`、`0003_sharing.sql`、`0004_family_recovery.sql`、`0005_retention_undo_stack.sql`)、ローカル DB は `shared/storage/src/commonMain/sqldelight/gkx/storage/db/Storage.sq`。ここには表の一覧、主キー、制約の要点だけを書く。

## サーバー(SQLite、`server/migrations/`)

全テーブルは `STRICT`。時刻は Unix 秒の INTEGER、ID は小文字 UUID の TEXT、鍵・署名・暗号文は BLOB。

| テーブル | 主キー | 要点 |
| -------- | ------ | ---- |
| `meta` | `id`(常に 1) | `schema_version`、`server_id`、`proto_version`、`age_recipient`(NULL 可)。`0002` で系統の識別子 `restore_id`(乱数 16 バイトの 16 進)・`restore_epoch`(復元の回数)・直近の復元の記録(`restore_base_id` / `restore_head_seq` / `restored_at`)を追加 |
| `restore_declaration` | `restore_id` | 管理者の復元の宣言(`0002`)。署名は検証せず保存し、検証は端末が行う。再復元で `meta.restore_id` が変わると新しい ID の行は無い(= 未宣言)。過去の行は残る |
| `member` | `id` | 管理者は `role = 'admin'` の部分一意インデックス `member_single_admin` で 1 人に限る。`recovery_wrap` と `recovery_auth_pk` を持つ。`family_recovered_at` / `family_recovery_undone_at`(`0004`。NULL 可)は、最後に家族リカバリーで復旧された時刻と、その復旧が取り消された時刻(同期の同名の項目の元。要求の行は 90 日で消えるので、ここに持つ) |
| `device` | `id` | `member_id` で索引。端末の署名公開鍵を持つ。`0004` で `created_at`(登録の時刻)と `revoked_at`(無効化の時刻)を追加。どちらも NULL 可(`0004` より前の端末。`created_at` が NULL = 前から有った端末、`revoked_at` が NULL = 復旧の確認と停止の例外を許さない) |
| `invite` | `token_hash`(SHA-256 の 32 バイト) | 平文のトークンは保存しない。`role` は admin / member。未使用の admin 招待は部分一意インデックス `invite_single_open_admin` で 1 件に限る |
| `vault` | `id` | 保管庫。`0003` で `owner_member`(持ち主。NULL = 持ち主が家族から外れ、管理者がまだ指名していない)・`key_generation`(鍵の今の世代の正)・`rotation_pending`(メンバーが外れた後、まだ鍵を作り直していない)を追加 |
| `membership` | `(vault_id, member_id)` | 保管庫のメンバーと権限 |
| `vault_key_wrap` | `(vault_id, member_id, key_generation)` | 世代ごとの保管庫鍵の包み。`0003` の `wrapped_by` が NULL = M1 の匿名の包み(個人の保管庫)、値あり = 送り主つきの包み(共有。サーバーは中身も送り主も検証しない) |
| `item_version` | `(vault_id, item_id, version)` | 版の履歴。`seq` は一意インデックス `item_version_seq`。`0003` で `key_generation`(封じた鍵の世代)と `resealed`(内容を変えず新しい世代で封じ直しただけの版)を追加。どちらも平文の番号で AD には入れない。`0005` で `orig_author_member` / `orig_created_at`(封じ直しの版の元の更新者・更新日時。サーバーが前の版から写す。封じ直しでない版と `0005` より前の封じ直しの版は NULL)を追加。定期の削除ジョブが、上書きから 30 日を過ぎた版のうち、(1) 現行値でも直前版でもない版、(2) 鍵の世代が保管庫の今の世代より小さい版、(3) 現行値が tombstone のアイテムの tombstone より前の版、を消す(現行値は消さない。`change_log` の同じ `seq` の行も消す) |
| `member_roster` | `id`(常に 1) | 管理者が署名した名簿(`0003`)。最新の 1 件だけ。`members` は署名した内容の JSON(member_id の昇順。削除した人は `disabled` で残す。承認待ちの人は入れない)。署名は検証せず保存し、検証は端末 |
| `membership_removed` | `(vault_id, member_id)` | 保管庫から外れた記録(`0003`)。同期で「外れた」を本人(この 1 件だけ)と残りのメンバーへ届ける。入れ直したら消す |
| `vault_rotation` | `(vault_id, key_generation)` | 鍵の作り直しの記録(`0003`)。運用の確認用で、読む API は無い |
| `recovery_config` | `member_id` | 家族リカバリーの本人ごとの設定(`0004`)。`family_wrap`(RS 由来の鍵で個人秘密鍵を包んだ封筒。72 / 104 バイト。サーバーは開けない)と `family_auth_pk`(完了の署名の検証鍵) |
| `recovery_share` | `(member_id, approver_member)` | 承認者ごとの断片(`0004`。M2 は 1 人につき 1 行)。`share_srv_enc` はサーバーの断片を `server_secret` 由来の鍵で AEAD したもの(DB のファイルだけでは出ない。`server_secret` を失うと設定し直しになるが、保管データは壊れない)。`approver_share` は承認者宛ての包み(110 バイト) |
| `recovery_request` | `id`(新しい端末が作る UUID) | 復旧の要求(`0004`)。保存する状態は `waiting` / `collected` / `cancelled` / `completed` / `expired` の 5 つ。「受け取れる」(48 時間後)と時間による失効(7 日)は `requested_at` と時刻から決め、行は書き換えない。`ephemeral_pk` / `handoff_share` は要求が終わったら NULL にする。`started_by_device`(無効化されたら要求を失効させる)と `collected_at`(断片を渡した事実。終わっても残す)。終わった行は 90 日後に削除ジョブが消す |
| `recovery_undo` | `id`(積んだ順。`(member_id, request_id)` は一意) | 家族リカバリーの取り消しのための退避(`0004`。`0005` で 1 人 1 行から、完了ごとに 1 行へ作り直した)。完了と同じ取引で、その完了が置き換える前の資格情報と復旧コード(公開鍵と包んだ暗号文だけ)を積む。前の行は上書きしない。取り消したときは、その完了の行と、それより後に積んだ行を消す。30 日を過ぎた行は定期の削除ジョブが消す |
| `change_log` | `seq`(AUTOINCREMENT) | 同期の変更列。`(vault_id, seq)` で索引 |
| `request_nonce` | `(device_id, nonce)` | リプレイ防止。`ts` で索引し、古い行は削除ジョブが消す |
| `auth_challenge` | `(purpose, challenge)` | 認証チャレンジ。`expires_at` で索引 |
| `ops_event` | — | 運用イベント(`member_recovered`、`backup` / `backup_failed`、`self_check` / `self_check_failed` = detail は異常の項目の ID のカンマ区切り、`member_redeemed`、`member_disabled`、`restore_declared`、`roster_replaced`、`vault_member_added` / `vault_member_removed` / `vault_rotated` / `vault_owner_appointed`、`family_recovery_configured` / `family_recovery_requested` / `family_recovery_collected` / `family_recovery_cancelled`、`member_family_recovered`、`member_family_recovery_undone`)。detail は ID だけで、秘密を含めない。`ts` で索引。保持期間(`GILKAXA_OPS_EVENT_RETENTION_DAYS`。既定 90 日)を過ぎたものは消す。例外として、最後のバックアップの結果と直近の復旧(キットの復旧 `member_recovered` と家族リカバリー `member_family_recovered`)は最新の 1 件ずつを残す(`/v1/admin/status` に出すため) |

- 時刻の逆行判定は `seq` を基準にする(端末の時計を使わない)。
- `restore_id` は DB の初期化時と、`gilkaxad restore` / `mark-restored` のたびに作り直す。hello と sync の応答が返し、端末は保存値と違うとき同期を止める。
- マイグレーションは前進のみ。既存 DB への適用前に `VACUUM INTO` でバックアップを作る(`server/internal/store/migrate.go`)。

### 暗号の封筒と AD

| 用途 | KDF の文脈 / AD | 定義 |
| ---- | --------------- | ---- |
| 端末鍵・アカウント鍵 | `GKX-SK-v1` / `GKX-AK-v1` | ARCH 付録 A.2 |
| 個人秘密鍵の包み(E_wrap) | `GKX-EWRAP-v1` | `member.e_wrap_personal_sk`。ARCH 付録 A.3 |
| 保管庫の鍵の包み(個人) | AD なし(`crypto_box_seal`) | `vault_key_wrap.wrapped_vk`。ARCH 付録 A.3 |
| 保管庫の鍵の包み(共有) | `GKX-VKWRAP-v2`(平文の接頭辞。保管庫 ID と世代を平文に入れ、開いた端末が確かめる) | 送り主つきの `crypto_box`。ADR-020。ベクタ `vault_key_wrap_v2.json` |
| 名簿の署名 | `GKX-ROSTER-v1` | `PUT /v1/admin/roster`。管理者署名鍵。ADR-020 判断 3 |
| 管理者署名鍵の包み | `GKX-ADMINSIGN-v1` | `member.admin_sign_wrap`。E_wrap と同じ封筒で AD だけ異なる |
| 復旧コードの包み | `GKX-RC-v1`、`GKX-RECOVERY-v1` | `member.recovery_wrap`。ARCH 付録 A.2a |
| 復元の宣言の署名 | `GKX-RESTORE-v1` | `POST /v1/admin/restore-declaration`。付録 B.3a |
| 復旧の署名 | `GKX-RECOVER-v1` | `POST /v1/auth/recover` |
| 資格情報の変更の署名 | `GKX-CREDCHANGE-v1` | `PUT /v1/me/credentials` |
| 家族リカバリーの鍵の導出・封筒 | `GKX-FR-v1`(RS から。KDF の文脈は `GKXfrwr1` / `GKXfrau1`) | `recovery_config.family_wrap`。ADR-004 改訂。ベクタ `family_recovery_wrap.json` |
| 承認者宛ての包み / 包み直し | `GKX-FRSHARE-v1` / `GKX-FRHAND-v1`(平文の接頭辞) | 送り主つきの `crypto_box`(110 / 117 バイト)。ベクタ `family_recovery_share.json` |
| サーバーの断片の保存 / 渡すときの封 | `GKX-FRSTORE-v1`(AD)/ `GKX-FRSRV-v1`(平文の接頭辞) | 保存は `server_secret` 由来の鍵の AEAD。渡すときは一時公開鍵宛ての `crypto_box_seal`(124 バイト。文脈は端末が確かめる) |
| 家族リカバリーの署名 | `GKX-FRCOMPLETE-v1`(完了)/ `GKX-FRCONFIG-v1`(設定の `current_auth_sig`)/ `GKX-FRUNDO-v1`(取り消しの `old_auth_sig`) | ベクタ `family_recovery_complete.json` |
| 復旧の照合の文字列 | `GKX-FRVERIFY-v1` | 新しい端末と承認者の端末に同じ 10 語を出す |
| 偽ソルト・偽の復旧封筒(未知のメンバー用) | `GKX-FAKESALT-v1` / `GKX-FAKERECOVERY-v1` | 応答時間と応答の形で在不在を区別させない |

- アイテムの AD には版番号が入る。409 の後は暗号文を作り直す。
- 端末署名のヘッダと canonical は `protocol/openapi.yaml` の `info.description` と付録 B.1 に従う。

## ローカル DB(SQLDelight、`Storage.sq`)

| テーブル | 主キー | 要点 |
| -------- | ------ | ---- |
| `schema_version` | `id`(常に 1) | 独自のマイグレーション版(`PRAGMA user_version` は使わない) |
| `vault` | `id` | `kind` は personal / shared。スキーマ版 3 で `owner_member`(持ち主。居なければ NULL)・`key_generation`(鍵の今の世代)・`rotation_pending`(作り直し待ち)・`owner_changed` / `previous_owner`(持ち主が変わったことをまだ知らせていない印と、前の持ち主)・`needs_backfill`(途中から入った保管庫の現行の版の取り直しが済んでいない)を追加 |
| `membership` | `(vault_id, member_id)` | `role` は editor / viewer |
| `vault_key_wrap` | `(vault_id, member_id, key_generation)` | 世代ごとの鍵の包み。`wrapped_by`(版 3)は包んだメンバー(送り主)。個人の保管庫の匿名の包みは NULL |
| `wrap_acceptance` | `(vault_id, key_generation)` | 受け入れた包みの送り主(世代ごと。版 3)。一度受け入れた世代は、同じ送り主の包みだけを使い続ける(ADR-020) |
| `roster_state` | `id`(常に 1) | 検証できた名簿の版と署名(版 3。`version = 0` は未受領) |
| `roster_member` | `member_id` | 検証できた名簿の人(版 3)。`personal_pk`・`display_name`・`status`(active / disabled)。**表示名は平文**(サーバーも平文で持つ家族の表示名。アイテムの内容ではない) |
| `item_version` | `(vault_id, item_id, version)` | 全版を保持。`seq` は未送信の間 NULL。`key_generation`(封じた鍵の世代)と `resealed`(封じ直しの版)は版 3(`outbox` と `restore_orphan` にも同じ 2 列)。`original_author_member` / `original_created_at`(版 4。`3.sqm`)は、封じ直しの版の元の更新者・日時(サーバーの申告。表示用。申告の無い行は NULL で、手元の前の版から求める) |
| `sync_state` | `id`(常に 1) | `cursor` は最後に適用した `change_log.seq`。`proto`(版 3)は最後に同期した規約バージョン(1 で始まり、規約バージョン 2 のアプリが最初の同期で 1 度だけ最初から取り直す) |
| `outbox` | `id`(AUTOINCREMENT) | 未送信の変更。`id` 昇順が送信順。`kind` は item_put / item_delete |
| `restore_state` | `id`(常に 1) | 受け入れ済みの `restore_id`・宣言の `head_seq` と `declared_at`(下限)・再同期の `phase`(none / pulling / replan)。スキーマ版 2 で追加 |
| `restore_orphan` | `id`(AUTOINCREMENT) | 巻き戻しで退避した、復元前の確定版(暗号文のまま)。`(restore_id, vault_id, item_id, version)` が一意。`state` は pending / resent / marked。データを消さないための退避先 |

- アイテムと保管庫名は暗号文のまま保存する。平文で持つのは ID・番号・印と、名簿の公開鍵・表示名・状態だけ。
- `STRICT` は付けない(SQLDelight の既定方言の制約)。
- 1 行だけのテーブルは `id = 1` の CHECK で強制する。

## 重要なバリデーションルール

- 復元の宣言は端末が検証する(判定は `RestoreAcceptance`、ベクタは `protocol/vectors/restore_acceptance.json`)。宣言のない `restore_id` の変化は `Pending`(同期しない)。`declared_at` は受け入れ済みの下限より新しいことで再利用を拒み、未来(+1 日超)も拒む。
- 管理者は 1 人(部分一意インデックスで強制)。初代管理者の招待は初回起動で 1 件だけ発行する。
- `X-GK-Ts` は現在時刻との差が ±300 秒を超えると拒否する。`X-GK-Nonce` は窓の中で再利用できない。
- `X-GK-Proto` は現行版と一つ前だけを受理する(現行版 2、最小 1)。`meta.proto_version` は DB を作ったときの値のまま(診断用。既存 DB は 1)。
- 版の判定順は 権限(403)→ 存在(404)→ `base_version`(409 `version_conflict`)→ 鍵の世代(409 `stale_key_generation`)。
- アイテムの JSON(暗号文の中。`gkx.domain.ItemSchema`)には、どの種類にも任意のキーが 2 つ、この順で最後に付く: `tags`(階層タグ。`TagPath` の正規形・重複なし・昇順。最大 32 個。空なら出さない。FR-026)と `conflict_of`(衝突の写しの印。元のアイテムの ID。FR-024。ADR-008 改訂)。`schema_ver` は上げていない(1 のまま): 古いビルドは 2 つのキーを読み飛ばし、編集して保存するとタグと印を落とす(秘密の値は失わない。上げないことは 2026-12-25 の人間の決定)。
- 家族リカバリーの設定の変更は `current_auth_sig`、完了の取り消しは「復旧の前から有った有効な端末 + `old_auth_sig`」が要る。取り消せない理由は区別せず 404。

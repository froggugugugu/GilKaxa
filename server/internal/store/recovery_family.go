package store

import (
	"context"
	"time"
)

// 家族リカバリー(ADR-004 改訂。0004_family_recovery.sql)のクエリ。

// Now は注入時計の現在時刻(Unix 秒)。時刻で状態が決まる読み取り(家族リカバリーの待機・失効)に使う。
func (q *Queries) Now() int64 { return q.clock.Now().Unix() }

// 復旧の要求の保存する状態。
const (
	RecoveryWaiting   = "waiting"
	RecoveryCollected = "collected"
	RecoveryCancelled = "cancelled"
	RecoveryCompleted = "completed"
	RecoveryExpired   = "expired"
)

// RecoveryConfig は recovery_config 行(本人ごとの設定)。
type RecoveryConfig struct {
	MemberID     string
	Version      int64
	FamilyWrap   []byte
	FamilyAuthPK []byte
	CreatedAt    int64
}

// RecoveryShare は recovery_share 行(承認者ごとの断片)。
type RecoveryShare struct {
	MemberID       string
	ApproverMember string
	Version        int64
	ShareSrvEnc    []byte // サーバーの断片を server_secret 由来の鍵で AEAD したもの
	ApproverShare  []byte // 承認者宛ての包み(サーバーは開けない)
	CreatedAt      int64
}

// 家族リカバリーの時間の規則(ADR-004 改訂 判断 4)。サービス層と掃除(ops)の両方が使うので、ここに置く。
const (
	// RecoveryWait は要求の開始(承認)から断片を渡すまでの待機。
	RecoveryWait = 48 * time.Hour
	// RecoveryCollectWindow は待機が明けてから失効するまでの期間。
	RecoveryCollectWindow = 7 * 24 * time.Hour
	// RecoveryUndoWindow は、家族リカバリーの完了を取り消せる期間(置き換える前の資格情報を退避しておく期間)。
	RecoveryUndoWindow = 30 * 24 * time.Hour
	// RecoveryRevokedDeviceGrace は、無効化された本人の端末に復旧の状態の確認と停止を許す範囲:
	// 要求の開始の、この期間より前に無効化された端末には許さない(【仮定】30 日)。
	RecoveryRevokedDeviceGrace = 30 * 24 * time.Hour
)

// RecoveryRequest は recovery_request 行(復旧の要求)。EphemeralPK / HandoffShare は、終わった要求では nil(消してある)。
type RecoveryRequest struct {
	ID              string
	MemberID        string
	ApproverMember  string
	ConfigVersion   int64
	EphemeralPK     []byte
	HandoffShare    []byte
	State           string
	RequestedAt     int64
	UpdatedAt       int64
	UpdatedByDevice *string
	StartedByDevice string
	CollectedAt     *int64 // 断片を初めて渡した時刻(渡していなければ nil)
}

// GetRecoveryConfig は本人の設定を返す。無ければ ErrNotFound。
func (q *Queries) GetRecoveryConfig(ctx context.Context, memberID string) (RecoveryConfig, error) {
	var c RecoveryConfig
	err := q.x.QueryRowContext(ctx, `SELECT member_id, version, family_wrap, family_auth_pk, created_at FROM recovery_config WHERE member_id = ?`, memberID).
		Scan(&c.MemberID, &c.Version, &c.FamilyWrap, &c.FamilyAuthPK, &c.CreatedAt)
	return c, notFound(err)
}

// PutRecoveryConfig は本人の設定と断片を置き換える(古い断片をすべて消してから入れる)。created_at は注入時計の現在時刻。
func (q *Queries) PutRecoveryConfig(ctx context.Context, c RecoveryConfig, shares []RecoveryShare) error {
	if err := q.DeleteRecoveryConfig(ctx, c.MemberID); err != nil {
		return err
	}
	now := q.clock.Now().Unix()
	if _, err := q.x.ExecContext(ctx, `INSERT INTO recovery_config (member_id, version, family_wrap, family_auth_pk, created_at) VALUES (?,?,?,?,?)`,
		c.MemberID, c.Version, c.FamilyWrap, c.FamilyAuthPK, now); err != nil {
		return mapErr(err)
	}
	for _, s := range shares {
		if _, err := q.x.ExecContext(ctx, `INSERT INTO recovery_share (member_id, approver_member, version, share_srv_enc, approver_share, created_at)
			VALUES (?,?,?,?,?,?)`, c.MemberID, s.ApproverMember, c.Version, s.ShareSrvEnc, s.ApproverShare, now); err != nil {
			return mapErr(err)
		}
	}
	return nil
}

// DeleteRecoveryConfig は本人の設定と断片を消す(無くても成功)。要求の行は消さない(呼び出し側が失効させる)。
func (q *Queries) DeleteRecoveryConfig(ctx context.Context, memberID string) error {
	if _, err := q.x.ExecContext(ctx, `DELETE FROM recovery_share WHERE member_id = ?`, memberID); err != nil {
		return mapErr(err)
	}
	_, err := q.x.ExecContext(ctx, `DELETE FROM recovery_config WHERE member_id = ?`, memberID)
	return mapErr(err)
}

const recoveryShareCols = `member_id, approver_member, version, share_srv_enc, approver_share, created_at`

func (q *Queries) listRecoveryShares(ctx context.Context, where string, arg string) ([]RecoveryShare, error) {
	rows, err := q.x.QueryContext(ctx, `SELECT `+recoveryShareCols+` FROM recovery_share WHERE `+where+` ORDER BY member_id, approver_member`, arg)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []RecoveryShare{}
	for rows.Next() {
		var s RecoveryShare
		if err := rows.Scan(&s.MemberID, &s.ApproverMember, &s.Version, &s.ShareSrvEnc, &s.ApproverShare, &s.CreatedAt); err != nil {
			return nil, err
		}
		out = append(out, s)
	}
	return out, rows.Err()
}

// ListRecoveryShares は本人の断片(承認者ごと)を返す。
func (q *Queries) ListRecoveryShares(ctx context.Context, memberID string) ([]RecoveryShare, error) {
	return q.listRecoveryShares(ctx, `member_id = ?`, memberID)
}

// ListRecoverySharesByApprover は approver を承認者に選んだ人の断片を返す。
func (q *Queries) ListRecoverySharesByApprover(ctx context.Context, approver string) ([]RecoveryShare, error) {
	return q.listRecoveryShares(ctx, `approver_member = ?`, approver)
}

// ListAllRecoveryShares は全員の断片を返す(セルフチェックが、サーバーの断片を開けるかを確かめる)。
func (q *Queries) ListAllRecoveryShares(ctx context.Context) ([]RecoveryShare, error) {
	return q.listRecoveryShares(ctx, `member_id <> ?`, "")
}

// GetRecoveryShare は本人と承認者の組の断片を返す。無ければ ErrNotFound。
func (q *Queries) GetRecoveryShare(ctx context.Context, memberID, approver string) (RecoveryShare, error) {
	var s RecoveryShare
	err := q.x.QueryRowContext(ctx, `SELECT `+recoveryShareCols+` FROM recovery_share WHERE member_id = ? AND approver_member = ?`, memberID, approver).
		Scan(&s.MemberID, &s.ApproverMember, &s.Version, &s.ShareSrvEnc, &s.ApproverShare, &s.CreatedAt)
	return s, notFound(err)
}

const recoveryRequestCols = `id, member_id, approver_member, config_version, ephemeral_pk, handoff_share, state, requested_at, updated_at, updated_by_device, started_by_device, collected_at`

func scanRecoveryRequest(sc interface{ Scan(...any) error }) (RecoveryRequest, error) {
	var r RecoveryRequest
	err := sc.Scan(&r.ID, &r.MemberID, &r.ApproverMember, &r.ConfigVersion, &r.EphemeralPK, &r.HandoffShare, &r.State, &r.RequestedAt, &r.UpdatedAt,
		&r.UpdatedByDevice, &r.StartedByDevice, &r.CollectedAt)
	return r, err
}

// InsertRecoveryRequest は待機中の要求を作る。requested_at / updated_at は注入時計の現在時刻。ID の重複は ErrAlreadyExists。
func (q *Queries) InsertRecoveryRequest(ctx context.Context, r RecoveryRequest) error {
	now := q.clock.Now().Unix()
	_, err := q.x.ExecContext(ctx, `INSERT INTO recovery_request (`+recoveryRequestCols+`) VALUES (?,?,?,?,?,?,?,?,?,NULL,?,NULL)`,
		r.ID, r.MemberID, r.ApproverMember, r.ConfigVersion, r.EphemeralPK, r.HandoffShare, RecoveryWaiting, now, now, r.StartedByDevice)
	return mapErr(err)
}

// GetRecoveryRequest は要求を返す。無ければ ErrNotFound。
func (q *Queries) GetRecoveryRequest(ctx context.Context, id string) (RecoveryRequest, error) {
	r, err := scanRecoveryRequest(q.x.QueryRowContext(ctx, `SELECT `+recoveryRequestCols+` FROM recovery_request WHERE id = ?`, id))
	return r, notFound(err)
}

// MarkRecoveryCollected は要求を collected にし、断片を初めて渡した時刻を記録する。無ければ ErrNotFound。
func (q *Queries) MarkRecoveryCollected(ctx context.Context, id string) error {
	now := q.clock.Now().Unix()
	return q.oneRow(q.x.ExecContext(ctx, `UPDATE recovery_request SET state = 'collected', updated_at = ?, updated_by_device = NULL,
		collected_at = COALESCE(collected_at, ?) WHERE id = ?`, now, now, id))
}

// EndRecoveryRequest は要求を終わった状態(cancelled / completed / expired)にし、一時公開鍵と承認者の包みを消す。
// device は変えた端末(サーバーが変えたときは nil)。無ければ ErrNotFound。
func (q *Queries) EndRecoveryRequest(ctx context.Context, id, state string, device *string) error {
	return q.oneRow(q.x.ExecContext(ctx, `UPDATE recovery_request SET state = ?, updated_at = ?, updated_by_device = ?,
		ephemeral_pk = NULL, handoff_share = NULL WHERE id = ?`, state, q.clock.Now().Unix(), device, id))
}

func (q *Queries) listRecoveryRequests(ctx context.Context, where string, args ...any) ([]RecoveryRequest, error) {
	rows, err := q.x.QueryContext(ctx, `SELECT `+recoveryRequestCols+` FROM recovery_request WHERE `+where+` ORDER BY requested_at DESC, id`, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []RecoveryRequest{}
	for rows.Next() {
		r, err := scanRecoveryRequest(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, r)
	}
	return out, rows.Err()
}

// ListRecoveryRequestsForMember は本人への要求のうち requested_at >= since のものを新しい順に返す。
func (q *Queries) ListRecoveryRequestsForMember(ctx context.Context, memberID string, since int64) ([]RecoveryRequest, error) {
	return q.listRecoveryRequests(ctx, `member_id = ? AND requested_at >= ?`, memberID, since)
}

// ListRecoveryRequestsByApprover は approver が始めた要求のうち requested_at >= since のものを新しい順に返す。
func (q *Queries) ListRecoveryRequestsByApprover(ctx context.Context, approver string, since int64) ([]RecoveryRequest, error) {
	return q.listRecoveryRequests(ctx, `approver_member = ? AND requested_at >= ?`, approver, since)
}

// ListOpenRecoveryRequests は保存された状態が waiting / collected の要求を新しい順に返す
// (時間による失効は含まれたまま。呼び出し側が時刻で判定する)。
func (q *Queries) ListOpenRecoveryRequests(ctx context.Context) ([]RecoveryRequest, error) {
	return q.listRecoveryRequests(ctx, `state IN ('waiting', 'collected')`)
}

// ExpireRecoveryRequestsForMember は本人への進行中(waiting / collected)の要求をすべて失効させる。
func (q *Queries) ExpireRecoveryRequestsForMember(ctx context.Context, memberID string) error {
	_, err := q.x.ExecContext(ctx, `UPDATE recovery_request SET state = 'expired', updated_at = ?, updated_by_device = NULL,
		ephemeral_pk = NULL, handoff_share = NULL WHERE member_id = ? AND state IN ('waiting', 'collected')`, q.clock.Now().Unix(), memberID)
	return mapErr(err)
}

// ExpireAllRecoveryRequests は進行中の要求をすべて失効させ、件数を返す(サーバーの復元のとき。ADR-004 改訂 F-6)。at は失効の時刻。
// 断片がすでに渡っていた(collected)要求の本人の設定と断片は消す(ほかの終わり方と同じ。同じ RS で次の要求を狙わせない。M-4)。
func (q *Queries) ExpireAllRecoveryRequests(ctx context.Context, at int64) (int64, error) {
	const collected = `SELECT member_id FROM recovery_request WHERE state = 'collected'`
	if _, err := q.x.ExecContext(ctx, `DELETE FROM recovery_share WHERE member_id IN (`+collected+`)`); err != nil {
		return 0, mapErr(err)
	}
	if _, err := q.x.ExecContext(ctx, `DELETE FROM recovery_config WHERE member_id IN (`+collected+`)`); err != nil {
		return 0, mapErr(err)
	}
	res, err := q.x.ExecContext(ctx, `UPDATE recovery_request SET state = 'expired', updated_at = ?, updated_by_device = NULL,
		ephemeral_pk = NULL, handoff_share = NULL WHERE state IN ('waiting', 'collected')`, at)
	if err != nil {
		return 0, mapErr(err)
	}
	return res.RowsAffected()
}

// FamilyRecoveryMarks は本人が最後に家族リカバリーで復旧された時刻と、その復旧が取り消された時刻(どちらも無ければ nil)。
// 要求の行(90 日で消える)ではなく member の列から読む。
func (q *Queries) FamilyRecoveryMarks(ctx context.Context, memberID string) (recoveredAt, undoneAt *int64, err error) {
	err = q.x.QueryRowContext(ctx, `SELECT family_recovered_at, family_recovery_undone_at FROM member WHERE id = ?`, memberID).Scan(&recoveredAt, &undoneAt)
	return recoveredAt, undoneAt, notFound(err)
}

// MarkFamilyRecovered は完了の時刻を記録する(前の取り消しの印は消す)。
func (q *Queries) MarkFamilyRecovered(ctx context.Context, memberID string) error {
	_, err := q.x.ExecContext(ctx, `UPDATE member SET family_recovered_at = ?, family_recovery_undone_at = NULL WHERE id = ?`, q.clock.Now().Unix(), memberID)
	return mapErr(err)
}

// MarkFamilyRecoveryUndone は取り消しの時刻を記録する(復旧された時刻は残す)。
func (q *Queries) MarkFamilyRecoveryUndone(ctx context.Context, memberID string) error {
	_, err := q.x.ExecContext(ctx, `UPDATE member SET family_recovery_undone_at = ? WHERE id = ?`, q.clock.Now().Unix(), memberID)
	return mapErr(err)
}

// SweepRecoveryRequests は家族リカバリーの掃除(定期の削除ジョブと、要求の開始の直前に呼ぶ)。
//   - 時間で失効した要求(requested_at が now - 待機 - 受け取りの期間 以前で、まだ waiting / collected のもの)を expired にし、材料を消す。
//     そのうち断片が渡っていた(collected)要求の本人の設定は消す(同じ RS で次の要求を狙わせない)。
//   - 終わってから purgeBefore より前に変わらなくなった要求の行を消す(purgeBefore が 0 以下なら消さない)。
//
// 失効させた件数と消した件数を返す。
func (q *Queries) SweepRecoveryRequests(ctx context.Context, purgeBefore int64) (expired, purged int64, err error) {
	now := q.clock.Now().Unix()
	deadline := now - int64((RecoveryWait+RecoveryCollectWindow)/time.Second)
	const timedOutCollected = `SELECT member_id FROM recovery_request WHERE state = 'collected' AND requested_at <= ?`
	if _, err = q.x.ExecContext(ctx, `DELETE FROM recovery_share WHERE member_id IN (`+timedOutCollected+`)`, deadline); err != nil {
		return 0, 0, mapErr(err)
	}
	if _, err = q.x.ExecContext(ctx, `DELETE FROM recovery_config WHERE member_id IN (`+timedOutCollected+`)`, deadline); err != nil {
		return 0, 0, mapErr(err)
	}
	res, err := q.x.ExecContext(ctx, `UPDATE recovery_request SET state = 'expired', updated_at = ?, updated_by_device = NULL,
		ephemeral_pk = NULL, handoff_share = NULL WHERE state IN ('waiting', 'collected') AND requested_at <= ?`, now, deadline)
	if err != nil {
		return 0, 0, mapErr(err)
	}
	if expired, err = res.RowsAffected(); err != nil || purgeBefore <= 0 {
		return expired, 0, err
	}
	res, err = q.x.ExecContext(ctx, `DELETE FROM recovery_request WHERE state IN ('cancelled', 'completed', 'expired') AND updated_at < ?`, purgeBefore)
	if err != nil {
		return expired, 0, mapErr(err)
	}
	purged, err = res.RowsAffected()
	return expired, purged, err
}

// RecoveryUndo は recovery_undo 行(家族リカバリーの完了で置き換える前の資格情報と復旧コード。完了ごとに 1 行。0005)。
// ID は積んだ順(同じ人の中で、大きいほど後の完了)。
type RecoveryUndo struct {
	ID              int64
	MemberID        string
	RequestID       string
	CompletedAt     int64
	NewDeviceID     string
	KDFSalt         []byte
	KDFParams       string
	AccountAuthPK   []byte
	EWrapPersonalSK []byte
	AdminSignWrap   []byte
	RecoveryWrap    []byte
	RecoveryAuthPK  []byte
}

func (q *Queries) undoDeadline() int64 {
	return q.clock.Now().Unix() - int64(RecoveryUndoWindow/time.Second)
}

const recoveryUndoCols = `id, member_id, request_id, completed_at, new_device_id, kdf_salt, kdf_params, account_auth_pk,
	e_wrap_personal_sk, admin_sign_wrap, recovery_wrap, recovery_auth_pk`

func scanRecoveryUndo(s interface{ Scan(...any) error }) (RecoveryUndo, error) {
	var u RecoveryUndo
	err := s.Scan(&u.ID, &u.MemberID, &u.RequestID, &u.CompletedAt, &u.NewDeviceID, &u.KDFSalt, &u.KDFParams, &u.AccountAuthPK,
		&u.EWrapPersonalSK, &u.AdminSignWrap, &u.RecoveryWrap, &u.RecoveryAuthPK)
	return u, err
}

// StashRecoveryUndo は、完了で置き換える前の値を退避に積む(完了と同じ取引)。completed_at は注入時計の現在時刻。
// 期限内の退避が有っても上書きしない(完了ごとに 1 行。どの完了も、その直前の値へ戻せる)。
func (q *Queries) StashRecoveryUndo(ctx context.Context, u RecoveryUndo) error {
	_, err := q.x.ExecContext(ctx, `INSERT INTO recovery_undo (member_id, request_id, completed_at, new_device_id, kdf_salt, kdf_params,
		account_auth_pk, e_wrap_personal_sk, admin_sign_wrap, recovery_wrap, recovery_auth_pk) VALUES (?,?,?,?,?,?,?,?,?,?,?)`,
		u.MemberID, u.RequestID, q.clock.Now().Unix(), u.NewDeviceID, u.KDFSalt, u.KDFParams, u.AccountAuthPK, u.EWrapPersonalSK,
		u.AdminSignWrap, u.RecoveryWrap, u.RecoveryAuthPK)
	return mapErr(err)
}

// ListRecoveryUndo は memberID の期限内の退避を、新しい順(後の完了が先)で返す。
func (q *Queries) ListRecoveryUndo(ctx context.Context, memberID string) ([]RecoveryUndo, error) {
	rows, err := q.x.QueryContext(ctx, `SELECT `+recoveryUndoCols+` FROM recovery_undo WHERE member_id = ? AND completed_at > ? ORDER BY id DESC`,
		memberID, q.undoDeadline())
	if err != nil {
		return nil, mapErr(err)
	}
	defer rows.Close()
	var out []RecoveryUndo
	for rows.Next() {
		u, err := scanRecoveryUndo(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, u)
	}
	return out, rows.Err()
}

// GetRecoveryUndo は、memberID の完了 requestID の期限内の退避を返す。無い・期限を過ぎていれば ErrNotFound。
func (q *Queries) GetRecoveryUndo(ctx context.Context, memberID, requestID string) (RecoveryUndo, error) {
	u, err := scanRecoveryUndo(q.x.QueryRowContext(ctx, `SELECT `+recoveryUndoCols+` FROM recovery_undo
		WHERE member_id = ? AND request_id = ? AND completed_at > ?`, memberID, requestID, q.undoDeadline()))
	return u, notFound(err)
}

// DeleteRecoveryUndoFrom は、memberID の退避のうち fromID とそれより後に積んだものを消す(取り消したとき。
// 取り消した完了より後の完了は、まとめて無かったことになる)。それより前の退避は残す。
func (q *Queries) DeleteRecoveryUndoFrom(ctx context.Context, memberID string, fromID int64) error {
	_, err := q.x.ExecContext(ctx, `DELETE FROM recovery_undo WHERE member_id = ? AND id >= ?`, memberID, fromID)
	return mapErr(err)
}

// PurgeRecoveryUndo は期限を過ぎた退避を消し、件数を返す(定期の削除ジョブ)。
func (q *Queries) PurgeRecoveryUndo(ctx context.Context) (int64, error) {
	res, err := q.x.ExecContext(ctx, `DELETE FROM recovery_undo WHERE completed_at <= ?`, q.undoDeadline())
	if err != nil {
		return 0, mapErr(err)
	}
	return res.RowsAffected()
}

// RevokedDeviceMayUndoRecovery は、revokedAt に無効化された端末(持ち主は memberID。登録は createdAt)に、
// 家族リカバリーの完了の取り消しを許すかを返す(2026-12-25 人間の決定。乗っ取った相手が管理者として本人の端末を無効にしても、
// 本人が取り消せるようにする)。許すのは、期限内の退避が有り、端末の登録がその完了より前で、無効化がその完了の時か後のときだけ。
// 完了より前に無効化されていた端末(本人が手放した・盗まれた端末)は通さない。登録の時刻が分からない端末(0004 より前)は、
// Undo の端末の条件と同じく「前から有った端末」として扱う。
func (q *Queries) RevokedDeviceMayUndoRecovery(ctx context.Context, memberID string, createdAt *int64, revokedAt int64) (bool, error) {
	var n int
	err := q.x.QueryRowContext(ctx, `SELECT COUNT(*) FROM recovery_undo WHERE member_id = ? AND completed_at > ?
		AND completed_at <= ? AND (? IS NULL OR ? < completed_at)`, memberID, q.undoDeadline(), revokedAt, createdAt, createdAt).Scan(&n)
	return n > 0, mapErr(err)
}

// RevokedDeviceMayWatchRecovery は、revokedAt に無効化された端末(持ち主は memberID)に、復旧の状態の確認と停止を許すかを返す。
// 許すのは、持ち主への進行中の要求(待機中・受け取れる・受け取り済みで、時間による失効の前)が有り、
// 端末の無効化がその要求の開始の RecoveryRevokedDeviceGrace 前より後(開始の後を含む)のときだけ。
// 攻撃者が先に本人の端末を無効にさせてから要求を始めても、本人が気づいて止められるようにする(M-3)。
func (q *Queries) RevokedDeviceMayWatchRecovery(ctx context.Context, memberID string, revokedAt int64) (bool, error) {
	now := q.clock.Now().Unix()
	var n int
	err := q.x.QueryRowContext(ctx, `SELECT COUNT(*) FROM recovery_request WHERE member_id = ? AND state IN ('waiting', 'collected')
		AND requested_at > ? AND requested_at - ? <= ?`,
		memberID, now-int64((RecoveryWait+RecoveryCollectWindow)/time.Second), int64(RecoveryRevokedDeviceGrace/time.Second), revokedAt).Scan(&n)
	return n > 0, mapErr(err)
}

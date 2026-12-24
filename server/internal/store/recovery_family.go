package store

import (
	"context"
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

// RecoveryRequest は recovery_request 行(復旧の要求)。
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

// GetRecoveryShare は本人と承認者の組の断片を返す。無ければ ErrNotFound。
func (q *Queries) GetRecoveryShare(ctx context.Context, memberID, approver string) (RecoveryShare, error) {
	var s RecoveryShare
	err := q.x.QueryRowContext(ctx, `SELECT `+recoveryShareCols+` FROM recovery_share WHERE member_id = ? AND approver_member = ?`, memberID, approver).
		Scan(&s.MemberID, &s.ApproverMember, &s.Version, &s.ShareSrvEnc, &s.ApproverShare, &s.CreatedAt)
	return s, notFound(err)
}

const recoveryRequestCols = `id, member_id, approver_member, config_version, ephemeral_pk, handoff_share, state, requested_at, updated_at, updated_by_device`

func scanRecoveryRequest(sc interface{ Scan(...any) error }) (RecoveryRequest, error) {
	var r RecoveryRequest
	err := sc.Scan(&r.ID, &r.MemberID, &r.ApproverMember, &r.ConfigVersion, &r.EphemeralPK, &r.HandoffShare, &r.State, &r.RequestedAt, &r.UpdatedAt, &r.UpdatedByDevice)
	return r, err
}

// InsertRecoveryRequest は待機中の要求を作る。requested_at / updated_at は注入時計の現在時刻。ID の重複は ErrAlreadyExists。
func (q *Queries) InsertRecoveryRequest(ctx context.Context, r RecoveryRequest) error {
	now := q.clock.Now().Unix()
	_, err := q.x.ExecContext(ctx, `INSERT INTO recovery_request (`+recoveryRequestCols+`) VALUES (?,?,?,?,?,?,?,?,?,NULL)`,
		r.ID, r.MemberID, r.ApproverMember, r.ConfigVersion, r.EphemeralPK, r.HandoffShare, RecoveryWaiting, now, now)
	return mapErr(err)
}

// GetRecoveryRequest は要求を返す。無ければ ErrNotFound。
func (q *Queries) GetRecoveryRequest(ctx context.Context, id string) (RecoveryRequest, error) {
	r, err := scanRecoveryRequest(q.x.QueryRowContext(ctx, `SELECT `+recoveryRequestCols+` FROM recovery_request WHERE id = ?`, id))
	return r, notFound(err)
}

// SetRecoveryRequestState は要求の状態を変える。device は変えた端末(サーバーが変えたときは nil)。無ければ ErrNotFound。
func (q *Queries) SetRecoveryRequestState(ctx context.Context, id, state string, device *string) error {
	return q.oneRow(q.x.ExecContext(ctx, `UPDATE recovery_request SET state = ?, updated_at = ?, updated_by_device = ? WHERE id = ?`,
		state, q.clock.Now().Unix(), device, id))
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
	_, err := q.x.ExecContext(ctx, `UPDATE recovery_request SET state = 'expired', updated_at = ?, updated_by_device = NULL
		WHERE member_id = ? AND state IN ('waiting', 'collected')`, q.clock.Now().Unix(), memberID)
	return mapErr(err)
}

// ExpireAllRecoveryRequests は進行中の要求をすべて失効させ、件数を返す(サーバーの復元のとき。ADR-004 改訂 F-6)。at は失効の時刻。
func (q *Queries) ExpireAllRecoveryRequests(ctx context.Context, at int64) (int64, error) {
	res, err := q.x.ExecContext(ctx, `UPDATE recovery_request SET state = 'expired', updated_at = ?, updated_by_device = NULL
		WHERE state IN ('waiting', 'collected')`, at)
	if err != nil {
		return 0, mapErr(err)
	}
	return res.RowsAffected()
}

// LatestCompletedRecovery は本人の、最後に完了した家族リカバリーの時刻を返す。無ければ ok=false。
func (q *Queries) LatestCompletedRecovery(ctx context.Context, memberID string) (at int64, ok bool, err error) {
	var v *int64
	err = q.x.QueryRowContext(ctx, `SELECT MAX(updated_at) FROM recovery_request WHERE member_id = ? AND state = 'completed'`, memberID).Scan(&v)
	if err != nil || v == nil {
		return 0, false, err
	}
	return *v, true, nil
}

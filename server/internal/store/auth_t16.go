package store

import "context"

// 認証チャレンジの用途(auth_challenge.purpose)。
const (
	ChallengeEnroll  = "enroll"  // POST /v1/auth/challenge
	ChallengeRecover = "recover" // POST /v1/auth/recovery-challenge
)

// MaxChallengesPerMember は 1 メンバー・1 用途あたりに同時に保持するチャレンジの上限(古いものから捨てる)。
// 認証なしで呼べるため、保存先が際限なく増えないようにする。
const MaxChallengesPerMember = 5

// InsertAuthChallenge はチャレンジを保存する。期限切れと、上限を超える古い分は同じトランザクション内で消す。
func (q *Queries) InsertAuthChallenge(ctx context.Context, purpose string, challenge []byte, memberID string, expiresAt int64) error {
	now := q.clock.Now().Unix()
	if _, err := q.x.ExecContext(ctx, `DELETE FROM auth_challenge WHERE expires_at <= ?`, now); err != nil {
		return err
	}
	if _, err := q.x.ExecContext(ctx, `INSERT INTO auth_challenge (purpose, challenge, member_id, expires_at) VALUES (?,?,?,?)`,
		purpose, challenge, memberID, expiresAt); err != nil {
		return mapErr(err)
	}
	_, err := q.x.ExecContext(ctx, `DELETE FROM auth_challenge WHERE purpose = ? AND member_id = ? AND rowid NOT IN (
		SELECT rowid FROM auth_challenge WHERE purpose = ? AND member_id = ? ORDER BY expires_at DESC, rowid DESC LIMIT ?)`,
		purpose, memberID, purpose, memberID, MaxChallengesPerMember)
	return err
}

// ConsumeAuthChallenge は (purpose, member_id, challenge) が有効(期限内)なら削除して true を返す(使い捨て)。
// 無い・期限切れ・用途違い・別メンバーのチャレンジは false(区別しない)。
func (q *Queries) ConsumeAuthChallenge(ctx context.Context, purpose string, challenge []byte, memberID string) (bool, error) {
	res, err := q.x.ExecContext(ctx, `DELETE FROM auth_challenge WHERE purpose = ? AND challenge = ? AND member_id = ? AND expires_at > ?`,
		purpose, challenge, memberID, q.clock.Now().Unix())
	if err != nil {
		return false, err
	}
	n, err := res.RowsAffected()
	return n == 1, err
}

// PurgeAuthChallenges は期限切れのチャレンジを削除し、件数を返す。
func (q *Queries) PurgeAuthChallenges(ctx context.Context) (int64, error) {
	res, err := q.x.ExecContext(ctx, `DELETE FROM auth_challenge WHERE expires_at <= ?`, q.clock.Now().Unix())
	if err != nil {
		return 0, err
	}
	return res.RowsAffected()
}

// CountAuthChallenges は保存中のチャレンジ数(テスト・診断用)。
func (q *Queries) CountAuthChallenges(ctx context.Context, purpose, memberID string) (int, error) {
	var n int
	err := q.x.QueryRowContext(ctx, `SELECT COUNT(*) FROM auth_challenge WHERE purpose = ? AND member_id = ?`, purpose, memberID).Scan(&n)
	return n, err
}

// UpdateCredentials はメンバーの資格情報(パスワード由来の鍵)を置き換える。adminSignWrap は nil なら変えない。無ければ ErrNotFound。
func (q *Queries) UpdateCredentials(ctx context.Context, memberID string, kdfSalt []byte, kdfParams string, accountAuthPK, eWrap, adminSignWrap []byte) error {
	return q.oneRow(q.x.ExecContext(ctx, `UPDATE member SET kdf_salt = ?, kdf_params = ?, account_auth_pk = ?, e_wrap_personal_sk = ?,
		admin_sign_wrap = COALESCE(?, admin_sign_wrap) WHERE id = ?`, kdfSalt, kdfParams, accountAuthPK, eWrap, adminSignWrap, memberID))
}

// UpdateRecovery は復旧コード由来の包みと認証公開鍵を置き換える(RC の作り直し)。無ければ ErrNotFound。
func (q *Queries) UpdateRecovery(ctx context.Context, memberID string, recoveryWrap, recoveryAuthPK []byte) error {
	return q.oneRow(q.x.ExecContext(ctx, `UPDATE member SET recovery_wrap = ?, recovery_auth_pk = ? WHERE id = ?`, recoveryWrap, recoveryAuthPK, memberID))
}

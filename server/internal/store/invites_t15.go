package store

import "context"

// DeleteExpiredUnusedAdminInvites は期限切れで未使用の admin 招待を削除し、件数を返す。
// 部分 UNIQUE インデックス(invite_single_open_admin)が期限切れの招待で塞がり、初代管理者の招待を
// 再発行できなくなるのを避けるために使う。期限の判定は RedeemInvite と同じ(expires_at <= now が期限切れ)。
// 使用済みの招待と member 招待には触れない。
func (q *Queries) DeleteExpiredUnusedAdminInvites(ctx context.Context, now int64) (int64, error) {
	res, err := q.x.ExecContext(ctx, `DELETE FROM invite WHERE role = 'admin' AND used_at IS NULL AND expires_at <= ?`, now)
	if err != nil {
		return 0, err
	}
	return res.RowsAffected()
}

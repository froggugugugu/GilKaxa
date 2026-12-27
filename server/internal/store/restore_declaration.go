package store

import "context"

// RestoreDeclaration は restore_declaration 行(管理者の復元の宣言。署名は検証せずに保存した生の 64 バイト)。
type RestoreDeclaration struct {
	RestoreID      string
	BaseRestoreID  string
	HeadSeq        int64
	DeclaredAt     int64
	Sig            []byte
	PostedByDevice string
	PostedAt       int64
}

// PutRestoreDeclaration は宣言を保存する(posted_at は注入時計の現在時刻)。同じ restore_id は置き換える。
func (q *Queries) PutRestoreDeclaration(ctx context.Context, d RestoreDeclaration) error {
	_, err := q.x.ExecContext(ctx, `INSERT OR REPLACE INTO restore_declaration
		(restore_id, base_restore_id, head_seq, declared_at, sig, posted_by_device, posted_at) VALUES (?,?,?,?,?,?,?)`,
		d.RestoreID, d.BaseRestoreID, d.HeadSeq, d.DeclaredAt, d.Sig, d.PostedByDevice, q.clock.Now().Unix())
	return mapErr(err)
}

// GetRestoreDeclaration は restore_id の宣言を返す。無ければ ErrNotFound。
func (q *Queries) GetRestoreDeclaration(ctx context.Context, restoreID string) (RestoreDeclaration, error) {
	var d RestoreDeclaration
	err := q.x.QueryRowContext(ctx, `SELECT restore_id, base_restore_id, head_seq, declared_at, sig, posted_by_device, posted_at
		FROM restore_declaration WHERE restore_id = ?`, restoreID).
		Scan(&d.RestoreID, &d.BaseRestoreID, &d.HeadSeq, &d.DeclaredAt, &d.Sig, &d.PostedByDevice, &d.PostedAt)
	return d, notFound(err)
}

// HasRestoreDeclaration は restore_id の宣言が登録済みか。
func (q *Queries) HasRestoreDeclaration(ctx context.Context, restoreID string) (bool, error) {
	var n int
	err := q.x.QueryRowContext(ctx, `SELECT COUNT(*) FROM restore_declaration WHERE restore_id = ?`, restoreID).Scan(&n)
	return n > 0, err
}

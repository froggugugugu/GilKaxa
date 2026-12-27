package store

import "context"

// SchemaVersion は適用済みのマイグレーション番号(PRAGMA user_version)。
func (q *Queries) SchemaVersion(ctx context.Context) (int, error) {
	var v int
	err := q.x.QueryRowContext(ctx, `PRAGMA user_version`).Scan(&v)
	return v, err
}

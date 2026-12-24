package store

import "context"

// GetKeyWrap は 1 世代分の包まれた鍵を返す。無ければ ErrNotFound(T17: 同期の key_wrap 変更の解決に使う)。
func (q *Queries) GetKeyWrap(ctx context.Context, vaultID, memberID string, generation int64) (KeyWrap, error) {
	var w KeyWrap
	err := q.x.QueryRowContext(ctx, `SELECT vault_id, member_id, key_generation, wrapped_vk, wrapped_by FROM vault_key_wrap
		WHERE vault_id = ? AND member_id = ? AND key_generation = ?`, vaultID, memberID, generation).
		Scan(&w.VaultID, &w.MemberID, &w.KeyGeneration, &w.WrappedVK, &w.WrappedBy)
	return w, notFound(err)
}

// purgeableVersions は「上書きされた時刻(次の版の created_at)が before より古く、かつ現行値でも直前版でもない版」を選ぶ条件
// (ARCH B.3、Q-03。2026-11-28 改訂: 基準を版の作成時刻から上書き時刻に変更)。
// 現行値 = アイテムの最大 version、直前版 = 最大 version - 1。tombstone もこの条件で履歴として消える。
const purgeableVersions = `FROM item_version iv WHERE iv.version < (
	SELECT MAX(h.version) FROM item_version h WHERE h.vault_id = iv.vault_id AND h.item_id = iv.item_id) - 1
	AND (SELECT n.created_at FROM item_version n WHERE n.vault_id = iv.vault_id AND n.item_id = iv.item_id AND n.version > iv.version
		ORDER BY n.version LIMIT 1) < ?`

// PurgeItemVersions は古い履歴(現行値と直前版を除く、上書きされた時刻 < before の版)を物理削除し、
// 対応する change_log 行(同じ seq)も消す。削除した版の件数を返す。トランザクション内で呼ぶこと。
// 現行値は常に残るので MAX(change_log.seq) は変わらない。
func (q *Queries) PurgeItemVersions(ctx context.Context, before int64) (int64, error) {
	if _, err := q.x.ExecContext(ctx, `DELETE FROM change_log WHERE kind = 'item' AND seq IN (SELECT iv.seq `+purgeableVersions+`)`, before); err != nil {
		return 0, err
	}
	res, err := q.x.ExecContext(ctx, `DELETE FROM item_version WHERE rowid IN (SELECT iv.rowid `+purgeableVersions+`)`, before)
	if err != nil {
		return 0, err
	}
	return res.RowsAffected()
}

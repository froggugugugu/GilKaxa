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

// purgeableVersions は、消してよい版を選ぶ条件。上書きされた時刻(次の版の created_at)が before より古い版のうち、次のどれかに当たるもの
// (ARCH B.3、Q-03。2026-11-28 改訂: 基準は上書きされた時刻。2026-12-25 人間の決定: 2 と 3 を追加)。
//  1. 現行値(アイテムの最大 version)でも直前版(最大 version - 1)でもない(履歴)。
//  2. 鍵の世代が保管庫の今の世代より小さい(ADR-020 R-5。直前版でも消す。外された人が古い鍵で読める暗号文を残さない)。
//  3. 現行値が tombstone(ゴミ箱。削除から期間を過ぎたら、削除の前の暗号文を消す。直前版の上書きの時刻 = 削除の時刻)。
//
// 現行値は上書きされていないので、どの条件でも残る(次の版が無く、時刻の比較が NULL になる)。
const purgeableVersions = `FROM item_version iv WHERE
	(SELECT n.created_at FROM item_version n WHERE n.vault_id = iv.vault_id AND n.item_id = iv.item_id AND n.version > iv.version
		ORDER BY n.version LIMIT 1) < ?
	AND (iv.version < (SELECT MAX(h.version) FROM item_version h WHERE h.vault_id = iv.vault_id AND h.item_id = iv.item_id) - 1
		OR iv.key_generation < (SELECT v.key_generation FROM vault v WHERE v.id = iv.vault_id)
		OR (SELECT h.deleted FROM item_version h WHERE h.vault_id = iv.vault_id AND h.item_id = iv.item_id
			ORDER BY h.version DESC LIMIT 1) = 1)`

// PurgeItemVersions は purgeableVersions に当たる版(上書きされた時刻 < before)を物理削除し、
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

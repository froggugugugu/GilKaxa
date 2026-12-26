package store

import (
	"context"
	"database/sql"
	"errors"
)

// 共有の保管庫・鍵の世代・名簿(ADR-020。0003_sharing.sql)のクエリ。

// TouchVault は保管庫の行を変えずに change_log(kind=vault)へ積み直して seq を返す。
// 途中から入ったメンバーへ保管庫の行を届けるときと、持ち主・世代・作り直し待ちを変えたあとに使う。
func (q *Queries) TouchVault(ctx context.Context, id string) (int64, error) {
	return q.appendChange(ctx, id, "vault", id)
}

// TouchMembership は membership の行を変えずに change_log(kind=membership)へ積み直して seq を返す。
func (q *Queries) TouchMembership(ctx context.Context, vaultID, memberID string) (int64, error) {
	return q.appendChange(ctx, vaultID, "membership", vaultID+":"+memberID)
}

// SetVaultOwner は持ち主を変える(nil = 持ち主なし)。change_log には積まない(呼び出し側が TouchVault する)。無ければ ErrNotFound。
func (q *Queries) SetVaultOwner(ctx context.Context, id string, owner *string) error {
	return q.oneRow(q.x.ExecContext(ctx, `UPDATE vault SET owner_member = ? WHERE id = ?`, owner, id))
}

// SetVaultRotationPending は作り直し待ちの印を変える。change_log には積まない(呼び出し側が TouchVault する)。無ければ ErrNotFound。
func (q *Queries) SetVaultRotationPending(ctx context.Context, id string, pending bool) error {
	return q.oneRow(q.x.ExecContext(ctx, `UPDATE vault SET rotation_pending = ? WHERE id = ?`, pending, id))
}

// AdvanceVaultGeneration は保管庫の世代を from から from + 1 に進め、作り直し待ちを消す。
// 今の世代が from でなければ ErrNotFound(呼び出し側が先に確かめる。二重の守り)。change_log には積まない。
func (q *Queries) AdvanceVaultGeneration(ctx context.Context, id string, from int64) error {
	return q.oneRow(q.x.ExecContext(ctx, `UPDATE vault SET key_generation = key_generation + 1, rotation_pending = 0
		WHERE id = ? AND key_generation = ?`, id, from))
}

// SetMembershipKeyGenerations は保管庫の全メンバーの「包みを持っている最新の世代」を gen にする(change_log には積まない)。
func (q *Queries) SetMembershipKeyGenerations(ctx context.Context, vaultID string, gen int64) error {
	_, err := q.x.ExecContext(ctx, `UPDATE membership SET key_generation = ? WHERE vault_id = ?`, gen, vaultID)
	return mapErr(err)
}

// DeleteKeyWraps は保管庫のメンバー宛ての包みを全世代ぶん消し、消した件数を返す(change_log には積まない。
// 残っている key_wrap の変更は、実体が無いので同期の出力から省かれる)。
func (q *Queries) DeleteKeyWraps(ctx context.Context, vaultID, memberID string) (int64, error) {
	res, err := q.x.ExecContext(ctx, `DELETE FROM vault_key_wrap WHERE vault_id = ? AND member_id = ?`, vaultID, memberID)
	if err != nil {
		return 0, mapErr(err)
	}
	return res.RowsAffected()
}

// MembershipRemoved は membership_removed 行(保管庫から外れた記録)。
type MembershipRemoved struct {
	VaultID       string
	MemberID      string
	Seq           int64 // 外したときの membership の変更の seq
	Role          string
	KeyGeneration int64
	RemovedAt     int64
}

// PutMembershipRemoved は外れた記録を保存する(同じ保管庫・メンバーは置き換える)。removed_at は注入時計の現在時刻。
func (q *Queries) PutMembershipRemoved(ctx context.Context, r MembershipRemoved) error {
	_, err := q.x.ExecContext(ctx, `INSERT OR REPLACE INTO membership_removed (vault_id, member_id, seq, role, key_generation, removed_at)
		VALUES (?,?,?,?,?,?)`, r.VaultID, r.MemberID, r.Seq, r.Role, r.KeyGeneration, q.clock.Now().Unix())
	return mapErr(err)
}

// GetMembershipRemoved は外れた記録を返す。無ければ ErrNotFound。
func (q *Queries) GetMembershipRemoved(ctx context.Context, vaultID, memberID string) (MembershipRemoved, error) {
	var r MembershipRemoved
	err := q.x.QueryRowContext(ctx, `SELECT vault_id, member_id, seq, role, key_generation, removed_at FROM membership_removed
		WHERE vault_id = ? AND member_id = ?`, vaultID, memberID).
		Scan(&r.VaultID, &r.MemberID, &r.Seq, &r.Role, &r.KeyGeneration, &r.RemovedAt)
	return r, notFound(err)
}

// DeleteMembershipRemoved は外れた記録を消す(入れ直したとき)。無くてもエラーにしない。
func (q *Queries) DeleteMembershipRemoved(ctx context.Context, vaultID, memberID string) error {
	_, err := q.x.ExecContext(ctx, `DELETE FROM membership_removed WHERE vault_id = ? AND member_id = ?`, vaultID, memberID)
	return err
}

// ListChangesForMember は同期の取得元(ADR-020 判断 8)。memberID がメンバーの保管庫の変更を seq > after の昇順で最大 limit 件返す。
// sharing が false なら個人の保管庫だけ(規約バージョン 1 の端末)。true なら共有の保管庫に加えて、
// memberID が保管庫から外れたときの変更(membership_removed.seq の 1 件ずつ)も返す。
// 保管庫は membership への副問い合わせで選ぶ(ID を列挙しない。保管庫の数がバインド変数の上限に届かない)。
func (q *Queries) ListChangesForMember(ctx context.Context, memberID string, sharing bool, after int64, limit int) ([]Change, error) {
	if limit <= 0 {
		return nil, nil
	}
	cond := `vault_id IN (SELECT ms.vault_id FROM membership ms JOIN vault v ON v.id = ms.vault_id WHERE ms.member_id = ? AND v.kind = 'personal')`
	args := []any{after, memberID}
	if sharing {
		cond = `vault_id IN (SELECT ms.vault_id FROM membership ms WHERE ms.member_id = ?)
			OR seq IN (SELECT r.seq FROM membership_removed r WHERE r.member_id = ?)`
		args = append(args, memberID)
	}
	args = append(args, limit)
	// #nosec G202 -- 連結するのは固定の文字列だけ。値はすべてバインドする
	rows, err := q.x.QueryContext(ctx, `SELECT seq, vault_id, kind, ref FROM change_log WHERE seq > ? AND (`+cond+`) ORDER BY seq LIMIT ?`, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []Change
	for rows.Next() {
		var c Change
		if err := rows.Scan(&c.Seq, &c.VaultID, &c.Kind, &c.Ref); err != nil {
			return nil, err
		}
		out = append(out, c)
	}
	return out, rows.Err()
}

// CountSharedVaultsOwnedBy は memberID が持ち主の共有の保管庫の数を返す。
func (q *Queries) CountSharedVaultsOwnedBy(ctx context.Context, memberID string) (int, error) {
	var n int
	err := q.x.QueryRowContext(ctx, `SELECT COUNT(*) FROM vault WHERE kind = 'shared' AND owner_member = ?`, memberID).Scan(&n)
	return n, err
}

// CountSharedMemberships は memberID が入っている共有の保管庫の数を返す。
func (q *Queries) CountSharedMemberships(ctx context.Context, memberID string) (int, error) {
	var n int
	err := q.x.QueryRowContext(ctx, `SELECT COUNT(*) FROM membership ms JOIN vault v ON v.id = ms.vault_id
		WHERE ms.member_id = ? AND v.kind = 'shared'`, memberID).Scan(&n)
	return n, err
}

// ListItemKeyGenerations は保管庫に版が残っている鍵の世代(tombstone を除く)を昇順で返す。
// 途中から入るメンバーが開く必要のある世代(包みが要る世代)。
func (q *Queries) ListItemKeyGenerations(ctx context.Context, vaultID string) ([]int64, error) {
	rows, err := q.x.QueryContext(ctx, `SELECT DISTINCT key_generation FROM item_version WHERE vault_id = ? AND deleted = 0 ORDER BY key_generation`, vaultID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []int64
	for rows.Next() {
		var g int64
		if err := rows.Scan(&g); err != nil {
			return nil, err
		}
		out = append(out, g)
	}
	return out, rows.Err()
}

// ListCurrentItems は保管庫の各アイテムの最新版(tombstone を含む)を item_id の昇順で、item_id > after から最大 limit 件返す。
func (q *Queries) ListCurrentItems(ctx context.Context, vaultID, after string, limit int) ([]ItemVersion, error) {
	rows, err := q.x.QueryContext(ctx, `SELECT `+itemCols+` FROM item_version iv WHERE iv.vault_id = ? AND iv.item_id > ?
		AND iv.version = (SELECT MAX(h.version) FROM item_version h WHERE h.vault_id = iv.vault_id AND h.item_id = iv.item_id)
		ORDER BY iv.item_id LIMIT ?`, vaultID, after, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []ItemVersion
	for rows.Next() {
		v, err := scanItem(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, v)
	}
	return out, rows.Err()
}

// Roster は member_roster 行(管理者が署名した名簿。最新の 1 件)。Members は署名した内容の JSON(サービス層が形を確かめる)。
type Roster struct {
	Version        int64
	Members        string
	Sig            []byte
	PostedByDevice string
	PostedAt       int64
}

// PutRoster は名簿を置き換える(posted_at は注入時計の現在時刻)。版の大小は呼び出し側が確かめる。
func (q *Queries) PutRoster(ctx context.Context, r Roster) error {
	_, err := q.x.ExecContext(ctx, `INSERT OR REPLACE INTO member_roster (id, version, members, sig, posted_by_device, posted_at)
		VALUES (1,?,?,?,?,?)`, r.Version, r.Members, r.Sig, r.PostedByDevice, q.clock.Now().Unix())
	return mapErr(err)
}

// GetRoster は名簿を返す。まだ無ければ ErrNotFound。
func (q *Queries) GetRoster(ctx context.Context) (Roster, error) {
	var r Roster
	err := q.x.QueryRowContext(ctx, `SELECT version, members, sig, posted_by_device, posted_at FROM member_roster WHERE id = 1`).
		Scan(&r.Version, &r.Members, &r.Sig, &r.PostedByDevice, &r.PostedAt)
	return r, notFound(err)
}

// RosterVersion は名簿の今の版(無ければ 0)。
func (q *Queries) RosterVersion(ctx context.Context) (int64, error) {
	var v int64
	err := q.x.QueryRowContext(ctx, `SELECT version FROM member_roster WHERE id = 1`).Scan(&v)
	if errors.Is(err, sql.ErrNoRows) {
		return 0, nil
	}
	return v, err
}

// VaultRotation は vault_rotation 行(鍵の作り直しの記録。内容を含まない)。
type VaultRotation struct {
	VaultID        string
	KeyGeneration  int64 // 作り直した後の世代
	RotatedBy      string
	RemovedMembers string // 同時に外したメンバーの ID(カンマ区切り)
	RotatedAt      int64
}

// InsertVaultRotation は作り直しの記録を足す(rotated_at は注入時計の現在時刻)。
func (q *Queries) InsertVaultRotation(ctx context.Context, r VaultRotation) error {
	_, err := q.x.ExecContext(ctx, `INSERT INTO vault_rotation (vault_id, key_generation, rotated_by, removed_members, rotated_at)
		VALUES (?,?,?,?,?)`, r.VaultID, r.KeyGeneration, r.RotatedBy, r.RemovedMembers, q.clock.Now().Unix())
	return mapErr(err)
}

// ListVaultRotations は保管庫の作り直しの記録を世代の昇順で返す。
func (q *Queries) ListVaultRotations(ctx context.Context, vaultID string) ([]VaultRotation, error) {
	rows, err := q.x.QueryContext(ctx, `SELECT vault_id, key_generation, rotated_by, removed_members, rotated_at FROM vault_rotation
		WHERE vault_id = ? ORDER BY key_generation`, vaultID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []VaultRotation
	for rows.Next() {
		var r VaultRotation
		if err := rows.Scan(&r.VaultID, &r.KeyGeneration, &r.RotatedBy, &r.RemovedMembers, &r.RotatedAt); err != nil {
			return nil, err
		}
		out = append(out, r)
	}
	return out, rows.Err()
}

// ListOwnerlessSharedVaults は持ち主が居ない共有の保管庫の ID を返す(管理者が持ち主を指名するための一覧。内容は返さない)。
// メンバーが 1 人も残っていない保管庫は返さない(持ち主に指名できる人が居ないので、一覧に出しても片付かない)。
func (q *Queries) ListOwnerlessSharedVaults(ctx context.Context) ([]string, error) {
	rows, err := q.x.QueryContext(ctx, `SELECT id FROM vault WHERE kind = 'shared' AND owner_member IS NULL
		AND EXISTS (SELECT 1 FROM membership WHERE membership.vault_id = vault.id) ORDER BY created_at, id`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []string
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			return nil, err
		}
		out = append(out, id)
	}
	return out, rows.Err()
}

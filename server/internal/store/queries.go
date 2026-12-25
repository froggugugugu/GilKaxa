package store

import (
	"context"
	"database/sql"
	"errors"
	"strconv"
	"strings"
)

// dbtx は *sql.DB と *sql.Tx の共通部分。
type dbtx interface {
	ExecContext(ctx context.Context, query string, args ...any) (sql.Result, error)
	QueryContext(ctx context.Context, query string, args ...any) (*sql.Rows, error)
	QueryRowContext(ctx context.Context, query string, args ...any) *sql.Row
}

// Queries は各テーブルのクエリ。Store.R(読み取りプール)か Store.Update の引数(トランザクション)として得る。
// 時刻はすべて Unix 秒。ID は小文字 UUID の文字列。
type Queries struct {
	x     dbtx
	clock Clock
}

func notFound(err error) error {
	if errors.Is(err, sql.ErrNoRows) {
		return ErrNotFound
	}
	return err
}

func placeholders(n int) string {
	return strings.TrimSuffix(strings.Repeat("?,", n), ",")
}

// ---- meta ----

// Meta はサーバー自身の情報(1 行)。
type Meta struct {
	ServerID      string
	SchemaVersion int64
	ProtoVersion  int64
	AgeRecipient  *string
	// 系統の識別子と直近の復元(付録 B.3a)。復元していなければ RestoreEpoch = 0、Base / HeadSeq / RestoredAt は nil。
	RestoreID      string
	RestoreEpoch   int64
	RestoreBaseID  *string
	RestoreHeadSeq *int64
	RestoredAt     *int64
}

// EnsureMeta は meta 行が無ければ作る(初回起動)。あれば何もしない。restoreID は新しい DB の系統の識別子。
func (q *Queries) EnsureMeta(ctx context.Context, serverID, restoreID string, protoVersion int64) error {
	_, err := q.x.ExecContext(ctx, `INSERT OR IGNORE INTO meta (id, schema_version, server_id, proto_version, restore_id)
		VALUES (1, (SELECT user_version FROM pragma_user_version), ?, ?, ?)`, serverID, protoVersion, restoreID)
	return mapErr(err)
}

// GetMeta は meta 行を返す。無ければ ErrNotFound。
func (q *Queries) GetMeta(ctx context.Context) (Meta, error) {
	var m Meta
	err := q.x.QueryRowContext(ctx, `SELECT server_id, schema_version, proto_version, age_recipient,
		restore_id, restore_epoch, restore_base_id, restore_head_seq, restored_at FROM meta WHERE id = 1`).
		Scan(&m.ServerID, &m.SchemaVersion, &m.ProtoVersion, &m.AgeRecipient,
			&m.RestoreID, &m.RestoreEpoch, &m.RestoreBaseID, &m.RestoreHeadSeq, &m.RestoredAt)
	return m, notFound(err)
}

// MarkRestored は復元の記録を 1 回分進める(トランザクション内で呼ぶこと)。
// restore_base_id = 旧 restore_id、restore_id = newID、restore_epoch + 1、restore_head_seq = headSeq、restored_at = at。
// meta 行が無ければ ErrNotFound。進行中の家族リカバリーの要求もすべて失効させる。
func (q *Queries) MarkRestored(ctx context.Context, newID string, headSeq, at int64) error {
	res, err := q.x.ExecContext(ctx, `UPDATE meta SET restore_base_id = restore_id, restore_id = ?,
		restore_epoch = restore_epoch + 1, restore_head_seq = ?, restored_at = ? WHERE id = 1`, newID, headSeq, at)
	if err != nil {
		return err
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return ErrNotFound
	}
	// 復元の前に始まった家族リカバリーの要求は、復元後のサーバーでは受け取らせない(ADR-004 改訂 F-6。同じ取引)。
	_, err = q.ExpireAllRecoveryRequests(ctx, at)
	return err
}

// SetAgeRecipient はバックアップ暗号化用の age 公開鍵を設定する。
func (q *Queries) SetAgeRecipient(ctx context.Context, recipient *string) error {
	_, err := q.x.ExecContext(ctx, `UPDATE meta SET age_recipient = ? WHERE id = 1`, recipient)
	return err
}

// ---- member ----

// Member は member 行。
type Member struct {
	ID              string
	DisplayName     string
	Role            string // admin / member
	PersonalPK      []byte
	AccountAuthPK   []byte
	KDFSalt         []byte
	KDFParams       string
	EWrapPersonalSK []byte
	ApprovalSig     []byte // nil = 未承認
	AdminSignWrap   []byte // 管理者だけ
	RecoveryWrap    []byte // 復旧コード由来の鍵で包んだ個人秘密鍵(管理者は署名鍵の種も)。NOT NULL
	RecoveryAuthPK  []byte // 復旧用 Ed25519 公開鍵 32B。NOT NULL
	CreatedAt       int64
	Status          string // pending / active / disabled
}

const memberCols = `id, display_name, role, personal_pk, account_auth_pk, kdf_salt, kdf_params,
	e_wrap_personal_sk, approval_sig, admin_sign_wrap, recovery_wrap, recovery_auth_pk, created_at, status`

func scanMember(s interface{ Scan(...any) error }) (Member, error) {
	var m Member
	err := s.Scan(&m.ID, &m.DisplayName, &m.Role, &m.PersonalPK, &m.AccountAuthPK, &m.KDFSalt, &m.KDFParams,
		&m.EWrapPersonalSK, &m.ApprovalSig, &m.AdminSignWrap, &m.RecoveryWrap, &m.RecoveryAuthPK, &m.CreatedAt, &m.Status)
	return m, err
}

// InsertMember は member を追加する。2 人目の admin は ErrAdminExists。
// RecoveryWrap / RecoveryAuthPK は NOT NULL 列。nil のまま渡すと挿入は失敗する(空 blob への置き換えはしない。値の検査はサービス層が受け持つ)。
func (q *Queries) InsertMember(ctx context.Context, m Member) error {
	_, err := q.x.ExecContext(ctx, `INSERT INTO member (`+memberCols+`) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)`,
		m.ID, m.DisplayName, m.Role, m.PersonalPK, m.AccountAuthPK, m.KDFSalt, m.KDFParams,
		m.EWrapPersonalSK, m.ApprovalSig, m.AdminSignWrap, m.RecoveryWrap, m.RecoveryAuthPK, m.CreatedAt, m.Status)
	return mapErr(err)
}

// GetMember は ID で member を返す。無ければ ErrNotFound。
func (q *Queries) GetMember(ctx context.Context, id string) (Member, error) {
	m, err := scanMember(q.x.QueryRowContext(ctx, `SELECT `+memberCols+` FROM member WHERE id = ?`, id))
	return m, notFound(err)
}

// GetAdmin は管理者を返す。居なければ ErrNotFound。
func (q *Queries) GetAdmin(ctx context.Context) (Member, error) {
	m, err := scanMember(q.x.QueryRowContext(ctx, `SELECT `+memberCols+` FROM member WHERE role = 'admin'`))
	return m, notFound(err)
}

// ListMembers は全メンバーを作成順に返す。
func (q *Queries) ListMembers(ctx context.Context) ([]Member, error) {
	rows, err := q.x.QueryContext(ctx, `SELECT `+memberCols+` FROM member ORDER BY created_at, id`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []Member
	for rows.Next() {
		m, err := scanMember(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, m)
	}
	return out, rows.Err()
}

// ApproveMember は承認署名を保存し status を active にする。無ければ ErrNotFound。
func (q *Queries) ApproveMember(ctx context.Context, id string, approvalSig []byte) error {
	return q.oneRow(q.x.ExecContext(ctx, `UPDATE member SET approval_sig = ?, status = 'active' WHERE id = ?`, approvalSig, id))
}

// SetMemberStatus は status を変更する。無ければ ErrNotFound。
func (q *Queries) SetMemberStatus(ctx context.Context, id, status string) error {
	return q.oneRow(q.x.ExecContext(ctx, `UPDATE member SET status = ? WHERE id = ?`, status, id))
}

func (q *Queries) oneRow(res sql.Result, err error) error {
	if err != nil {
		return mapErr(err)
	}
	n, err := res.RowsAffected()
	if err != nil {
		return err
	}
	if n == 0 {
		return ErrNotFound
	}
	return nil
}

// ---- device ----

// Device は device 行。
type Device struct {
	ID       string
	MemberID string
	SignPK   []byte
	Name     string
	Status   string // active / revoked
	LastSeen *int64
	// CreatedAt は登録の時刻、RevokedAt は無効化の時刻(0004 より前の行は nil)。InsertDevice / RevokeDevice が入れる。
	CreatedAt *int64
	RevokedAt *int64
}

const deviceCols = `id, member_id, sign_pk, name, status, last_seen, created_at, revoked_at`

func scanDevice(s interface{ Scan(...any) error }) (Device, error) {
	var d Device
	err := s.Scan(&d.ID, &d.MemberID, &d.SignPK, &d.Name, &d.Status, &d.LastSeen, &d.CreatedAt, &d.RevokedAt)
	return d, err
}

// InsertDevice は端末を追加する。created_at は注入時計の現在時刻(d.CreatedAt は見ない)。
func (q *Queries) InsertDevice(ctx context.Context, d Device) error {
	_, err := q.x.ExecContext(ctx, `INSERT INTO device (`+deviceCols+`) VALUES (?,?,?,?,?,?,?,NULL)`,
		d.ID, d.MemberID, d.SignPK, d.Name, d.Status, d.LastSeen, q.clock.Now().Unix())
	return mapErr(err)
}

// GetDevice は端末を返す。無ければ ErrNotFound。
func (q *Queries) GetDevice(ctx context.Context, id string) (Device, error) {
	d, err := scanDevice(q.x.QueryRowContext(ctx, `SELECT `+deviceCols+` FROM device WHERE id = ?`, id))
	return d, notFound(err)
}

// ListDevices はメンバーの端末を返す。
func (q *Queries) ListDevices(ctx context.Context, memberID string) ([]Device, error) {
	rows, err := q.x.QueryContext(ctx, `SELECT `+deviceCols+` FROM device WHERE member_id = ? ORDER BY id`, memberID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []Device
	for rows.Next() {
		d, err := scanDevice(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, d)
	}
	return out, rows.Err()
}

// RevokeDevice は端末を無効化する。無ければ ErrNotFound。
func (q *Queries) RevokeDevice(ctx context.Context, id string) error {
	return q.oneRow(q.x.ExecContext(ctx, `UPDATE device SET status = 'revoked', revoked_at = COALESCE(revoked_at, ?) WHERE id = ?`,
		q.clock.Now().Unix(), id))
}

// RevokeDevicesCreatedSince は、メンバーの有効な端末のうち since 以後に登録されたものを無効化し、その ID を返す
// (家族リカバリーの取り消し。登録の時刻が分からない端末 = 0004 より前の端末は対象にしない)。
func (q *Queries) RevokeDevicesCreatedSince(ctx context.Context, memberID string, since int64) ([]string, error) {
	ids, err := q.deviceIDsCreatedSince(ctx, memberID, since)
	if err != nil {
		return nil, err
	}
	for _, id := range ids {
		if err := q.RevokeDevice(ctx, id); err != nil {
			return nil, err
		}
	}
	return ids, nil
}

func (q *Queries) deviceIDsCreatedSince(ctx context.Context, memberID string, since int64) ([]string, error) {
	rows, err := q.x.QueryContext(ctx, `SELECT id FROM device WHERE member_id = ? AND status = 'active' AND created_at >= ? ORDER BY id`, memberID, since)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var ids []string
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			return nil, err
		}
		ids = append(ids, id)
	}
	return ids, rows.Err()
}

// TouchDevice は last_seen を注入時計の現在時刻にする。
func (q *Queries) TouchDevice(ctx context.Context, id string) error {
	return q.oneRow(q.x.ExecContext(ctx, `UPDATE device SET last_seen = ? WHERE id = ?`, q.clock.Now().Unix(), id))
}

// ---- invite ----

// Invite は invite 行。TokenHash は SHA-256(トークン) 32B。
type Invite struct {
	TokenHash []byte
	Role      string  // admin / member
	CreatedBy *string // nil = サーバーが発行したブートストラップ招待
	ExpiresAt int64
	UsedAt    *int64
}

// InsertInvite は招待を追加する。未使用の admin 招待が既にあれば ErrAdminInviteOpen。
func (q *Queries) InsertInvite(ctx context.Context, in Invite) error {
	_, err := q.x.ExecContext(ctx, `INSERT INTO invite (token_hash, role, created_by, expires_at, used_at) VALUES (?,?,?,?,?)`,
		in.TokenHash, in.Role, in.CreatedBy, in.ExpiresAt, in.UsedAt)
	return mapErr(err)
}

// GetInvite は招待を返す。無ければ ErrNotFound。
func (q *Queries) GetInvite(ctx context.Context, tokenHash []byte) (Invite, error) {
	var in Invite
	err := q.x.QueryRowContext(ctx, `SELECT token_hash, role, created_by, expires_at, used_at FROM invite WHERE token_hash = ?`, tokenHash).
		Scan(&in.TokenHash, &in.Role, &in.CreatedBy, &in.ExpiresAt, &in.UsedAt)
	return in, notFound(err)
}

// RedeemInvite は未使用かつ期限内の招待を原子的に使用済みにして返す。
// 無い・使用済み・期限切れは ErrInviteUnusable(区別しない)。
func (q *Queries) RedeemInvite(ctx context.Context, tokenHash []byte) (Invite, error) {
	now := q.clock.Now().Unix()
	res, err := q.x.ExecContext(ctx, `UPDATE invite SET used_at = ? WHERE token_hash = ? AND used_at IS NULL AND expires_at > ?`,
		now, tokenHash, now)
	if err != nil {
		return Invite{}, mapErr(err)
	}
	if n, err := res.RowsAffected(); err != nil {
		return Invite{}, err
	} else if n == 0 {
		return Invite{}, ErrInviteUnusable
	}
	return q.GetInvite(ctx, tokenHash)
}

// ---- vault / membership / key wrap(変更は change_log に積む) ----

// Vault は vault 行。
type Vault struct {
	ID        string
	Kind      string // personal / shared
	MetaBlob  []byte
	CreatedAt int64
	// OwnerMember は持ち主(ADR-020 判断 2)。nil = 持ち主が居ない(家族から外れ、管理者がまだ指名していない)。
	OwnerMember *string
	// KeyGeneration は保管庫の鍵の今の世代(1 から。InsertVault は 0 を 1 として扱う)。
	KeyGeneration int64
	// RotationPending はメンバーが外れたあと、まだ鍵を作り直していない印。
	RotationPending bool
}

const vaultCols = `id, kind, meta_blob, created_at, owner_member, key_generation, rotation_pending`

func scanVault(s interface{ Scan(...any) error }) (Vault, error) {
	var v Vault
	err := s.Scan(&v.ID, &v.Kind, &v.MetaBlob, &v.CreatedAt, &v.OwnerMember, &v.KeyGeneration, &v.RotationPending)
	return v, err
}

// appendChange は change_log に 1 行足して seq を返す。
func (q *Queries) appendChange(ctx context.Context, vaultID, kind, ref string) (int64, error) {
	res, err := q.x.ExecContext(ctx, `INSERT INTO change_log (vault_id, kind, ref) VALUES (?,?,?)`, vaultID, kind, ref)
	if err != nil {
		return 0, mapErr(err)
	}
	return res.LastInsertId()
}

// InsertVault は保管庫を追加し、change_log(kind=vault)に積んで seq を返す。トランザクション内で呼ぶこと。
func (q *Queries) InsertVault(ctx context.Context, v Vault) (int64, error) {
	if v.KeyGeneration == 0 {
		v.KeyGeneration = 1
	}
	if _, err := q.x.ExecContext(ctx, `INSERT INTO vault (`+vaultCols+`) VALUES (?,?,?,?,?,?,?)`,
		v.ID, v.Kind, v.MetaBlob, v.CreatedAt, v.OwnerMember, v.KeyGeneration, v.RotationPending); err != nil {
		return 0, mapErr(err)
	}
	return q.appendChange(ctx, v.ID, "vault", v.ID)
}

// UpdateVaultMeta は meta_blob を更新し、change_log に積んで seq を返す。トランザクション内で呼ぶこと。
func (q *Queries) UpdateVaultMeta(ctx context.Context, id string, metaBlob []byte) (int64, error) {
	if err := q.oneRow(q.x.ExecContext(ctx, `UPDATE vault SET meta_blob = ? WHERE id = ?`, metaBlob, id)); err != nil {
		return 0, err
	}
	return q.appendChange(ctx, id, "vault", id)
}

// GetVault は保管庫を返す。無ければ ErrNotFound。
func (q *Queries) GetVault(ctx context.Context, id string) (Vault, error) {
	v, err := scanVault(q.x.QueryRowContext(ctx, `SELECT `+vaultCols+` FROM vault WHERE id = ?`, id))
	return v, notFound(err)
}

// ListVaultsForMember はメンバーが membership を持つ保管庫を返す。
func (q *Queries) ListVaultsForMember(ctx context.Context, memberID string) ([]Vault, error) {
	rows, err := q.x.QueryContext(ctx, `SELECT v.id, v.kind, v.meta_blob, v.created_at, v.owner_member, v.key_generation, v.rotation_pending
		FROM vault v JOIN membership m ON m.vault_id = v.id WHERE m.member_id = ? ORDER BY v.created_at, v.id`, memberID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []Vault
	for rows.Next() {
		v, err := scanVault(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, v)
	}
	return out, rows.Err()
}

// Membership は membership 行。
type Membership struct {
	VaultID       string
	MemberID      string
	Role          string // editor / viewer
	KeyGeneration int64
}

// UpsertMembership は membership を追加または更新し、change_log(kind=membership、ref="vault_id:member_id")に積んで seq を返す。
func (q *Queries) UpsertMembership(ctx context.Context, m Membership) (int64, error) {
	if _, err := q.x.ExecContext(ctx, `INSERT INTO membership (vault_id, member_id, role, key_generation) VALUES (?,?,?,?)
		ON CONFLICT (vault_id, member_id) DO UPDATE SET role = excluded.role, key_generation = excluded.key_generation`,
		m.VaultID, m.MemberID, m.Role, m.KeyGeneration); err != nil {
		return 0, mapErr(err)
	}
	return q.appendChange(ctx, m.VaultID, "membership", m.VaultID+":"+m.MemberID)
}

// GetMembership は membership を返す。無ければ ErrNotFound。
func (q *Queries) GetMembership(ctx context.Context, vaultID, memberID string) (Membership, error) {
	var m Membership
	err := q.x.QueryRowContext(ctx, `SELECT vault_id, member_id, role, key_generation FROM membership WHERE vault_id = ? AND member_id = ?`,
		vaultID, memberID).Scan(&m.VaultID, &m.MemberID, &m.Role, &m.KeyGeneration)
	return m, notFound(err)
}

// ListMemberships は保管庫の membership を返す。
func (q *Queries) ListMemberships(ctx context.Context, vaultID string) ([]Membership, error) {
	return q.listMemberships(ctx, `WHERE vault_id = ?`, vaultID)
}

// ListMembershipsForMember はメンバーの membership を返す。
func (q *Queries) ListMembershipsForMember(ctx context.Context, memberID string) ([]Membership, error) {
	return q.listMemberships(ctx, `WHERE member_id = ?`, memberID)
}

func (q *Queries) listMemberships(ctx context.Context, where string, arg string) ([]Membership, error) {
	rows, err := q.x.QueryContext(ctx, `SELECT vault_id, member_id, role, key_generation FROM membership `+where+` ORDER BY vault_id, member_id`, arg)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []Membership
	for rows.Next() {
		var m Membership
		if err := rows.Scan(&m.VaultID, &m.MemberID, &m.Role, &m.KeyGeneration); err != nil {
			return nil, err
		}
		out = append(out, m)
	}
	return out, rows.Err()
}

// DeleteMembership は membership を削除し、change_log に積んで seq を返す。無ければ ErrNotFound。
func (q *Queries) DeleteMembership(ctx context.Context, vaultID, memberID string) (int64, error) {
	if err := q.oneRow(q.x.ExecContext(ctx, `DELETE FROM membership WHERE vault_id = ? AND member_id = ?`, vaultID, memberID)); err != nil {
		return 0, err
	}
	return q.appendChange(ctx, vaultID, "membership", vaultID+":"+memberID)
}

// KeyWrap は vault_key_wrap 行。
type KeyWrap struct {
	VaultID       string
	MemberID      string
	KeyGeneration int64
	WrappedVK     []byte
	// WrappedBy は包んだメンバー(送り主つきの包み。ADR-020 判断 1)。nil = M1 の匿名の包み(個人の保管庫)。
	WrappedBy *string
}

// InsertKeyWrap は包んだ保管庫鍵を追加し、change_log(kind=key_wrap、ref="vault_id:member_id:generation")に積んで seq を返す。
func (q *Queries) InsertKeyWrap(ctx context.Context, w KeyWrap) (int64, error) {
	if _, err := q.x.ExecContext(ctx, `INSERT INTO vault_key_wrap (vault_id, member_id, key_generation, wrapped_vk, wrapped_by) VALUES (?,?,?,?,?)`,
		w.VaultID, w.MemberID, w.KeyGeneration, w.WrappedVK, w.WrappedBy); err != nil {
		return 0, mapErr(err)
	}
	return q.appendChange(ctx, w.VaultID, "key_wrap", w.VaultID+":"+w.MemberID+":"+itoa(w.KeyGeneration))
}

// ListKeyWraps はメンバーの包まれた鍵を返す。vaultID が空なら全保管庫。
func (q *Queries) ListKeyWraps(ctx context.Context, memberID, vaultID string) ([]KeyWrap, error) {
	query := `SELECT vault_id, member_id, key_generation, wrapped_vk, wrapped_by FROM vault_key_wrap WHERE member_id = ?`
	args := []any{memberID}
	if vaultID != "" {
		query += ` AND vault_id = ?`
		args = append(args, vaultID)
	}
	rows, err := q.x.QueryContext(ctx, query+` ORDER BY vault_id, key_generation`, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []KeyWrap
	for rows.Next() {
		var w KeyWrap
		if err := rows.Scan(&w.VaultID, &w.MemberID, &w.KeyGeneration, &w.WrappedVK, &w.WrappedBy); err != nil {
			return nil, err
		}
		out = append(out, w)
	}
	return out, rows.Err()
}

// ---- item_version / change_log ----

// ItemVersion は item_version 行。Deleted の版(tombstone)は Blob が空。
type ItemVersion struct {
	VaultID      string
	ItemID       string
	Version      int64
	Seq          int64
	Blob         []byte
	Deleted      bool
	AuthorMember string
	CreatedAt    int64
	// KeyGeneration はこの版を封じた鍵の世代(AppendItemVersion は 0 を 1 として扱う)。Resealed は封じ直しだけの版の印(ADR-020 判断 4 / 5)。
	KeyGeneration int64
	Resealed      bool
	// OrigAuthorMember / OrigCreatedAt は、封じ直しだけの版(Resealed)の元の更新者と更新日時(0005)。
	// 封じ直しでない版と、0005 より前に封じ直された版は nil。
	OrigAuthorMember *string
	OrigCreatedAt    *int64
}

// AppendItemVersion は item の次の版を追加する。change_log への採番と item_version の挿入を同じトランザクションで行う
// (Store.Update の中で呼ぶこと)。v.Version は「保存済みの最新版 + 1」でなければならず、違えば
// *VersionConflictError(ErrVersionConflict)。Seq は採番した値で上書きして返す。CreatedAt が 0 なら注入時計を使う。
func (q *Queries) AppendItemVersion(ctx context.Context, v ItemVersion) (ItemVersion, error) {
	var cur int64
	if err := q.x.QueryRowContext(ctx, `SELECT COALESCE(MAX(version), 0) FROM item_version WHERE vault_id = ? AND item_id = ?`,
		v.VaultID, v.ItemID).Scan(&cur); err != nil {
		return ItemVersion{}, err
	}
	if v.Version != cur+1 {
		return ItemVersion{}, &VersionConflictError{Current: cur}
	}
	if v.CreatedAt == 0 {
		v.CreatedAt = q.clock.Now().Unix()
	}
	if v.Blob == nil {
		v.Blob = []byte{}
	}
	if v.KeyGeneration == 0 {
		v.KeyGeneration = 1
	}
	seq, err := q.appendChange(ctx, v.VaultID, "item", v.ItemID+":"+itoa(v.Version))
	if err != nil {
		return ItemVersion{}, err
	}
	v.Seq = seq
	if _, err := q.x.ExecContext(ctx, `INSERT INTO item_version (`+itemCols+`) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)`,
		v.VaultID, v.ItemID, v.Version, v.Seq, v.Blob, v.Deleted, v.AuthorMember, v.CreatedAt, v.KeyGeneration, v.Resealed,
		v.OrigAuthorMember, v.OrigCreatedAt); err != nil {
		return ItemVersion{}, mapErr(err)
	}
	return v, nil
}

const itemCols = `vault_id, item_id, version, seq, blob, deleted, author_member, created_at, key_generation, resealed,
	orig_author_member, orig_created_at`

func scanItem(s interface{ Scan(...any) error }) (ItemVersion, error) {
	var v ItemVersion
	err := s.Scan(&v.VaultID, &v.ItemID, &v.Version, &v.Seq, &v.Blob, &v.Deleted, &v.AuthorMember, &v.CreatedAt, &v.KeyGeneration, &v.Resealed,
		&v.OrigAuthorMember, &v.OrigCreatedAt)
	return v, err
}

// GetItemVersion は指定の版を返す。無ければ ErrNotFound。
func (q *Queries) GetItemVersion(ctx context.Context, vaultID, itemID string, version int64) (ItemVersion, error) {
	v, err := scanItem(q.x.QueryRowContext(ctx, `SELECT `+itemCols+` FROM item_version WHERE vault_id = ? AND item_id = ? AND version = ?`,
		vaultID, itemID, version))
	return v, notFound(err)
}

// GetLatestItemVersion は最新版を返す。無ければ ErrNotFound。
func (q *Queries) GetLatestItemVersion(ctx context.Context, vaultID, itemID string) (ItemVersion, error) {
	v, err := scanItem(q.x.QueryRowContext(ctx, `SELECT `+itemCols+` FROM item_version WHERE vault_id = ? AND item_id = ?
		ORDER BY version DESC LIMIT 1`, vaultID, itemID))
	return v, notFound(err)
}

// ListItemVersions は item の全版を版の昇順で返す(履歴)。
func (q *Queries) ListItemVersions(ctx context.Context, vaultID, itemID string) ([]ItemVersion, error) {
	rows, err := q.x.QueryContext(ctx, `SELECT `+itemCols+` FROM item_version WHERE vault_id = ? AND item_id = ? ORDER BY version`, vaultID, itemID)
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

// Change は change_log 行。
type Change struct {
	Seq     int64
	VaultID string
	Kind    string // vault / membership / key_wrap / item
	Ref     string
}

// ListChanges は vaultIDs の変更を seq > after の昇順で最大 limit 件返す(同期の取得元)。
func (q *Queries) ListChanges(ctx context.Context, vaultIDs []string, after int64, limit int) ([]Change, error) {
	if len(vaultIDs) == 0 || limit <= 0 {
		return nil, nil
	}
	args := []any{after}
	for _, id := range vaultIDs {
		args = append(args, id)
	}
	args = append(args, limit)
	rows, err := q.x.QueryContext(ctx, `SELECT seq, vault_id, kind, ref FROM change_log WHERE seq > ? AND vault_id IN (`+
		placeholders(len(vaultIDs))+`) ORDER BY seq LIMIT ?`, args...)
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

// MaxSeq は change_log の最大 seq(無ければ 0)。
func (q *Queries) MaxSeq(ctx context.Context) (int64, error) {
	var n int64
	err := q.x.QueryRowContext(ctx, `SELECT COALESCE(MAX(seq), 0) FROM change_log`).Scan(&n)
	return n, err
}

// ---- request_nonce ----

// ConsumeNonce は (deviceID, nonce) を記録する。既にあれば ErrNonceReused(リプレイ)。
func (q *Queries) ConsumeNonce(ctx context.Context, deviceID, nonce string, ts int64) error {
	_, err := q.x.ExecContext(ctx, `INSERT INTO request_nonce (device_id, nonce, ts) VALUES (?,?,?)`, deviceID, nonce, ts)
	if err != nil {
		if e := mapErr(err); errors.Is(e, ErrAlreadyExists) {
			return ErrNonceReused
		}
		return mapErr(err)
	}
	return nil
}

// PurgeNonces は ts < before のノンスを削除し、削除件数を返す。
func (q *Queries) PurgeNonces(ctx context.Context, before int64) (int64, error) {
	res, err := q.x.ExecContext(ctx, `DELETE FROM request_nonce WHERE ts < ?`, before)
	if err != nil {
		return 0, err
	}
	return res.RowsAffected()
}

// ---- ops_event ----

// OpsEvent は ops_event 行。Detail に内容(アイテム名など)を入れないこと。
type OpsEvent struct {
	TS     int64
	Kind   string
	Detail string
}

// InsertOpsEvent は注入時計の現在時刻でイベントを記録する。
func (q *Queries) InsertOpsEvent(ctx context.Context, kind, detail string) error {
	_, err := q.x.ExecContext(ctx, `INSERT INTO ops_event (ts, kind, detail) VALUES (?,?,?)`, q.clock.Now().Unix(), kind, detail)
	return err
}

// ListOpsEvents は ts >= since のイベントを新しい順に最大 limit 件返す。
func (q *Queries) ListOpsEvents(ctx context.Context, since int64, limit int) ([]OpsEvent, error) {
	rows, err := q.x.QueryContext(ctx, `SELECT ts, kind, detail FROM ops_event WHERE ts >= ? ORDER BY ts DESC, rowid DESC LIMIT ?`, since, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []OpsEvent
	for rows.Next() {
		var e OpsEvent
		if err := rows.Scan(&e.TS, &e.Kind, &e.Detail); err != nil {
			return nil, err
		}
		out = append(out, e)
	}
	return out, rows.Err()
}

// 状態の表示(GET /v1/admin/status)とセルフチェックが「最後の 1 件」を読む ops_event.kind。
// 保持期間の削除(PurgeOpsEvents)でも、それぞれの最新の 1 件は残す。
const (
	OpsKindBackup          = "backup"
	OpsKindBackupFailed    = "backup_failed"
	OpsKindMemberRecovered = "member_recovered"
	// OpsKindMemberFamilyRecovered は家族リカバリーの完了(ADR-004 改訂)。detail は member_id と device_id だけ。
	OpsKindMemberFamilyRecovered = "member_family_recovered"
)

// LatestOpsEvent は kinds のどれかに当たるイベントのうち最新の 1 件を返す(並びは ListOpsEvents と同じ)。無ければ ok = false。
func (q *Queries) LatestOpsEvent(ctx context.Context, kinds ...string) (e OpsEvent, ok bool, err error) {
	if len(kinds) == 0 {
		return OpsEvent{}, false, nil
	}
	args := make([]any, len(kinds))
	for i, k := range kinds {
		args[i] = k
	}
	// #nosec G202 -- 連結するのはプレースホルダ(?)だけ。値はすべてバインドする
	err = q.x.QueryRowContext(ctx, `SELECT ts, kind, detail FROM ops_event WHERE kind IN (`+placeholders(len(kinds))+`)
		ORDER BY ts DESC, rowid DESC LIMIT 1`, args...).Scan(&e.TS, &e.Kind, &e.Detail)
	if errors.Is(err, sql.ErrNoRows) {
		return OpsEvent{}, false, nil
	}
	if err != nil {
		return OpsEvent{}, false, err
	}
	return e, true, nil
}

// PurgeOpsEvents は ts < before のイベントを削除し、件数を返す(ログ保持)。
// keepLatest の各組(kind の一覧)について、その組で最新の 1 件は古くても残す(「最後のバックアップ」「直近の復旧」の表示用)。
func (q *Queries) PurgeOpsEvents(ctx context.Context, before int64, keepLatest ...[]string) (int64, error) {
	query := `DELETE FROM ops_event WHERE ts < ?`
	args := []any{before}
	for _, kinds := range keepLatest {
		if len(kinds) == 0 {
			continue
		}
		query += ` AND rowid NOT IN (SELECT rowid FROM ops_event WHERE kind IN (` + placeholders(len(kinds)) + `) ORDER BY ts DESC, rowid DESC LIMIT 1)`
		for _, k := range kinds {
			args = append(args, k)
		}
	}
	res, err := q.x.ExecContext(ctx, query, args...) // #nosec G202 -- 連結するのはプレースホルダ(?)だけ。値はすべてバインドする
	if err != nil {
		return 0, err
	}
	return res.RowsAffected()
}

func itoa(n int64) string { return strconv.FormatInt(n, 10) }

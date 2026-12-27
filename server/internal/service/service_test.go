package service

import (
	"bytes"
	"context"
	"errors"
	"path/filepath"
	"sort"
	"testing"
	"time"

	"gilkaxa/server/internal/store"
)

// service 層の分岐の単体テスト(HTTP を介さない)。署名の検証は VerifyFunc で差し替える。

var testNow = time.Unix(1_800_000_000, 0)

func testClock() store.Clock { return store.ClockFunc(func() time.Time { return testNow }) }

func openStore(t *testing.T) *store.Store {
	t.Helper()
	s, err := store.Open(context.Background(), filepath.Join(t.TempDir(), "g.db"), store.Options{Clock: testClock()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.Close() })
	return s
}

const (
	vaultID = "00000000-0000-4000-8000-000000000001"
	adminID = "00000000-0000-4000-8000-0000000000a1"
	memID   = "00000000-0000-4000-8000-0000000000b1"
)

func member(id, role, status string) store.Member {
	m := store.Member{ID: id, DisplayName: id, Role: role, PersonalPK: []byte{1}, AccountAuthPK: []byte{2}, KDFSalt: []byte{3},
		KDFParams: "{}", EWrapPersonalSK: []byte{4}, RecoveryWrap: bytes.Repeat([]byte{5}, 72), RecoveryAuthPK: []byte{6},
		CreatedAt: 1, Status: status}
	if role == "admin" {
		m.AdminSignWrap = []byte{7}
	}
	return m
}

// seed は admin(端末 1 台)と member を作り、保管庫に editor / viewer として載せる。
func seed(t *testing.T, st *store.Store, memberRole string) (admin, mem store.Member) {
	t.Helper()
	ctx := context.Background()
	admin, mem = member(adminID, "admin", "active"), member(memID, "member", "active")
	err := st.Update(ctx, func(q *store.Queries) error {
		for _, m := range []store.Member{admin, mem} {
			if err := q.InsertMember(ctx, m); err != nil {
				return err
			}
		}
		for _, d := range []store.Device{
			{ID: "dev-admin-1", MemberID: adminID, SignPK: []byte{9}, Name: "a", Status: "active"},
			{ID: "dev-mem-1", MemberID: memID, SignPK: []byte{9}, Name: "m", Status: "active"},
		} {
			if err := q.InsertDevice(ctx, d); err != nil {
				return err
			}
		}
		if _, err := q.InsertVault(ctx, store.Vault{ID: vaultID, Kind: "shared", MetaBlob: []byte{1}, CreatedAt: 1}); err != nil {
			return err
		}
		if _, err := q.UpsertMembership(ctx, store.Membership{VaultID: vaultID, MemberID: adminID, Role: "editor", KeyGeneration: 1}); err != nil {
			return err
		}
		_, err := q.UpsertMembership(ctx, store.Membership{VaultID: vaultID, MemberID: memID, Role: memberRole, KeyGeneration: 1})
		return err
	})
	if err != nil {
		t.Fatal(err)
	}
	return admin, mem
}

func TestItemPutDeleteBranches(t *testing.T) {
	ctx := context.Background()
	st := openStore(t)
	admin, mem := seed(t, st, "viewer")
	svc := NewItemService(st)
	const item = "00000000-0000-4000-8000-0000000000c1"

	// 権限(403)が存在・base_version より先
	if _, err := svc.Put(ctx, mem, vaultID, item, 5, []byte("x")); !errors.Is(err, ErrViewerCannotWrite) {
		t.Fatalf("viewer: %v", err)
	}
	if _, err := svc.Put(ctx, member("zz", "member", "active"), vaultID, item, 0, []byte("x")); !errors.Is(err, ErrVaultNotMember) {
		t.Fatalf("非メンバー: %v", err)
	}
	pending := admin
	pending.Status = "pending"
	if _, err := svc.Put(ctx, pending, vaultID, item, 0, []byte("x")); !errors.Is(err, ErrMemberNotApproved) {
		t.Fatalf("未承認: %v", err)
	}
	// 無いアイテムへの base != 0 と delete は 404
	if _, err := svc.Put(ctx, admin, vaultID, item, 3, []byte("x")); !errors.Is(err, ErrItemNotFound) {
		t.Fatalf("base!=0: %v", err)
	}
	if _, err := svc.Delete(ctx, admin, vaultID, item, 0); !errors.Is(err, ErrItemNotFound) {
		t.Fatalf("delete 未作成: %v", err)
	}
	// 新規 → 更新 → 古い base は 409(最新版を返す)
	v1, err := svc.Put(ctx, admin, vaultID, item, 0, []byte("a"))
	if err != nil || v1.Version != 1 {
		t.Fatalf("v1: %+v %v", v1, err)
	}
	v2, err := svc.Put(ctx, admin, vaultID, item, 1, []byte("b"))
	if err != nil || v2.Version != 2 {
		t.Fatalf("v2: %+v %v", v2, err)
	}
	_, err = svc.Put(ctx, admin, vaultID, item, 1, []byte("c"))
	var ce *ItemConflictError
	if !errors.As(err, &ce) || !errors.Is(err, ErrItemConflict) || ce.Latest.Version != 2 {
		t.Fatalf("conflict: %v", err)
	}
	// 削除(tombstone)→ 二重削除は 404 → 一致する base なら復元できる
	d, err := svc.Delete(ctx, admin, vaultID, item, 2)
	if err != nil || !d.Deleted || d.Version != 3 {
		t.Fatalf("delete: %+v %v", d, err)
	}
	if _, err := svc.Delete(ctx, admin, vaultID, item, 3); !errors.Is(err, ErrItemNotFound) {
		t.Fatalf("二重削除: %v", err)
	}
	if r, err := svc.Put(ctx, admin, vaultID, item, 3, []byte("back")); err != nil || r.Version != 4 {
		t.Fatalf("復元: %+v %v", r, err)
	}
	// 履歴は version 降順。viewer も読める。非メンバーは読めない。無いアイテムは 404
	vs, err := svc.Versions(ctx, mem, vaultID, item)
	if err != nil || len(vs) != 4 || vs[0].Version != 4 || vs[3].Version != 1 {
		t.Fatalf("versions: %+v %v", vs, err)
	}
	if _, err := svc.Versions(ctx, member("zz", "member", "active"), vaultID, item); !errors.Is(err, ErrVaultNotMember) {
		t.Fatalf("履歴の非メンバー: %v", err)
	}
	if _, err := svc.Versions(ctx, admin, vaultID, "00000000-0000-4000-8000-0000000000c2"); !errors.Is(err, ErrItemNotFound) {
		t.Fatalf("履歴なし: %v", err)
	}
}

func TestDeviceRevokeBranches(t *testing.T) {
	ctx := context.Background()
	st := openStore(t)
	admin, mem := seed(t, st, "editor")
	svc := NewDeviceService(st)

	if _, err := svc.Revoke(ctx, mem, "dev-admin-1"); !errors.Is(err, ErrNotAdmin) {
		t.Fatalf("非 admin: %v", err)
	}
	if _, err := svc.Revoke(ctx, admin, "nope"); !errors.Is(err, ErrDeviceNotFound) {
		t.Fatalf("未知の端末: %v", err)
	}
	if _, err := svc.Revoke(ctx, admin, "dev-admin-1"); !errors.Is(err, ErrLastAdminDevice) {
		t.Fatalf("管理者の最後の端末: %v", err)
	}
	// 他メンバーの最後の端末は無効化できる。2 回目は冪等
	for i := 0; i < 2; i++ {
		d, err := svc.Revoke(ctx, admin, "dev-mem-1")
		if err != nil || d.Status != "revoked" {
			t.Fatalf("#%d: %+v %v", i, d, err)
		}
	}
	// 管理者に 2 台目があれば 1 台目を無効化できる
	if err := st.Update(ctx, func(q *store.Queries) error {
		return q.InsertDevice(ctx, store.Device{ID: "dev-admin-2", MemberID: adminID, SignPK: []byte{9}, Name: "a2", Status: "active"})
	}); err != nil {
		t.Fatal(err)
	}
	if d, err := svc.Revoke(ctx, admin, "dev-admin-1"); err != nil || d.Status != "revoked" {
		t.Fatalf("2 台目あり: %+v %v", d, err)
	}
	// 無効化の ops_event は 1 回だけ(冪等の 2 回目は記録しない)+ 無効化が済んだ端末だけになったので最後の 1 台は再び守られる
	if _, err := svc.Revoke(ctx, admin, "dev-admin-2"); !errors.Is(err, ErrLastAdminDevice) {
		t.Fatalf("再び最後の 1 台: %v", err)
	}
	evs, _ := st.R.ListOpsEvents(ctx, 0, 100)
	n := 0
	for _, e := range evs {
		if e.Kind == "device_revoked" {
			n++
		}
	}
	if n != 2 {
		t.Fatalf("device_revoked は 2 件のはず: %d", n)
	}
}

func TestDeviceStatusBranches(t *testing.T) {
	ctx := context.Background()
	st := openStore(t)
	admin, mem := seed(t, st, "editor")
	svc := NewDeviceService(st)
	if _, err := svc.Status(ctx, mem); !errors.Is(err, ErrNotAdmin) {
		t.Fatalf("非 admin: %v", err)
	}
	st.Update(ctx, func(q *store.Queries) error {
		for _, e := range [][2]string{
			{"backup_failed", "disk"}, {"backup", ""}, {"self_check", ""}, {"self_check_failed", "x"},
			{"unrelated", ""}, {OpsMemberRecovered, "member_id=" + memID + " device_id=dev-mem-1"}, {OpsMemberRecovered, "garbage"},
		} {
			if err := q.InsertOpsEvent(ctx, e[0], e[1]); err != nil {
				return err
			}
		}
		return nil
	})
	got, err := svc.Status(ctx, admin)
	if err != nil {
		t.Fatal(err)
	}
	if len(got.Checks) != 4 {
		t.Fatalf("checks は関係する 4 件のみ: %+v", got.Checks)
	}
	if got.LastBackup == nil || !got.LastBackup.OK || got.LastBackup.Kind != "backup" {
		t.Fatalf("直近のバックアップ(新しい方 = 成功): %+v", got.LastBackup)
	}
	if got.LastRecovery == nil || got.LastRecovery.MemberID != memID || got.LastRecovery.DeviceID != "dev-mem-1" {
		t.Fatalf("直近の復旧(壊れた detail は読み飛ばす): %+v", got.LastRecovery)
	}
	if len(got.Members) != 2 || len(got.Devices) != 2 {
		t.Fatalf("members/devices: %d/%d", len(got.Members), len(got.Devices))
	}
}

// T136: 一覧の窓(新しい順 1000 件)から外れるほど古くても、最後のバックアップと直近の復旧は status に出る。
func TestDeviceStatusKeepsLastBackupAndRecoveryBeyondWindow(t *testing.T) {
	ctx := context.Background()
	st := openStore(t)
	admin, _ := seed(t, st, "editor")
	if err := st.Update(ctx, func(q *store.Queries) error {
		if err := q.InsertOpsEvent(ctx, "backup_failed", "encrypt"); err != nil {
			return err
		}
		if err := q.InsertOpsEvent(ctx, OpsMemberRecovered, "member_id="+memID+" device_id=dev-mem-1"); err != nil {
			return err
		}
		for i := 0; i < 1000; i++ {
			if err := q.InsertOpsEvent(ctx, "device_enrolled", ""); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	got, err := NewDeviceService(st).Status(ctx, admin)
	if err != nil {
		t.Fatal(err)
	}
	if got.LastBackup == nil || got.LastBackup.OK || got.LastBackup.Kind != "backup" || got.LastBackup.Detail != "encrypt" {
		t.Fatalf("last_backup = %+v", got.LastBackup)
	}
	if got.LastRecovery == nil || got.LastRecovery.MemberID != memID || got.LastRecovery.DeviceID != "dev-mem-1" {
		t.Fatalf("last_recovery = %+v", got.LastRecovery)
	}
	if len(got.Checks) != 0 {
		t.Fatalf("checks = %+v", got.Checks)
	}
}

func TestInviteCreate(t *testing.T) {
	ctx := context.Background()
	st := openStore(t)
	admin, mem := seed(t, st, "editor")
	svc := NewInviteService(st, testClock(), bytes.NewReader(bytes.Repeat([]byte{7}, 256)))

	if _, _, err := svc.Create(ctx, mem, 0); !errors.Is(err, ErrNotAdmin) {
		t.Fatalf("非 admin: %v", err)
	}
	for _, d := range []time.Duration{MinInviteTTL - time.Second, MaxInviteTTL + time.Second} {
		var ie *InputError
		if _, _, err := svc.Create(ctx, admin, d); !errors.As(err, &ie) {
			t.Fatalf("範囲外 %v: %v", d, err)
		}
	}
	tok, exp, err := svc.Create(ctx, admin, 0)
	if err != nil || len(tok) != 43 || exp != testNow.Add(DefaultInviteTTL).Unix() {
		t.Fatalf("既定 24h: %q %d %v", tok, exp, err)
	}
	// 保存されるのはハッシュ(平文で引けない)で、引ける
	if err := st.Update(ctx, func(q *store.Queries) error { _, err := q.RedeemInvite(ctx, store.HashInviteToken(tok)); return err }); err != nil {
		t.Fatalf("ハッシュで引けるはず: %v", err)
	}
	// 乱数が尽きたらエラー(トークンを返さない)
	short := NewInviteService(st, testClock(), bytes.NewReader([]byte{1}))
	if tok, _, err := short.Create(ctx, admin, 0); err == nil || tok != "" {
		t.Fatalf("乱数不足: %q %v", tok, err)
	}
}

func redeemInput(token, mid string) RedeemInput {
	return RedeemInput{
		Token: token, MemberID: mid, DisplayName: "n", PersonalPK: []byte{1}, AccountAuthPK: []byte{2}, KDFSalt: []byte{3},
		KDFParams: KDFParams{Alg: "argon2id", OpsLimit: 3, MemLimit: 1 << 26}, EWrapPersonalSK: []byte{4},
		RecoveryWrap: bytes.Repeat([]byte{5}, 72), RecoveryAuthPK: bytes.Repeat([]byte{6}, 32),
		DeviceID: "dev-" + mid, DeviceSignPK: []byte{8}, DeviceName: "d", VaultID: "v-" + mid, VaultMetaBlob: []byte{9}, WrappedVK: []byte{10},
		Nonce: "n-" + mid, Ts: testNow.Unix(),
	}
}

func TestRedeemAndApprove(t *testing.T) {
	ctx := context.Background()
	st := openStore(t)
	admin, _ := seed(t, st, "editor")
	inv := NewInviteService(st, testClock(), bytes.NewReader(append(bytes.Repeat([]byte{3}, 32), bytes.Repeat([]byte{4}, 480)...)))
	ms := NewMemberService(st, testClock())

	tok, _, err := inv.Create(ctx, admin, 0)
	if err != nil {
		t.Fatal(err)
	}
	// recovery_wrap の長さ違反は *InputError で、招待は使い切りにならない(巻き戻し)
	bad := redeemInput(tok, "m-new")
	bad.RecoveryWrap = []byte{1}
	var ie *InputError
	if _, err := ms.Redeem(ctx, bad); !errors.As(err, &ie) {
		t.Fatalf("長さ違反: %v", err)
	}
	// member 招待に admin_sign_wrap は禁止
	bad = redeemInput(tok, "m-new")
	bad.AdminSignWrap = []byte{1}
	if _, err := ms.Redeem(ctx, bad); !errors.As(err, &ie) {
		t.Fatalf("admin_sign_wrap 禁止: %v", err)
	}
	res, err := ms.Redeem(ctx, redeemInput(tok, "m-new"))
	if err != nil || res.Role != "member" || res.Status != "pending" {
		t.Fatalf("redeem: %+v %v", res, err)
	}
	// 使用済み・未知の招待は区別なく ErrInviteInvalid
	if _, err := ms.Redeem(ctx, redeemInput(tok, "m-other")); !errors.Is(err, ErrInviteInvalid) {
		t.Fatalf("使用済み: %v", err)
	}
	if _, err := ms.Redeem(ctx, redeemInput("unknown", "m-other")); !errors.Is(err, ErrInviteInvalid) {
		t.Fatalf("未知: %v", err)
	}
	// 同じ ID の再登録は招待が生きていても ErrIDConflict
	tok2, _, _ := inv.Create(ctx, admin, 0)
	dup := redeemInput(tok2, "m-new")
	dup.Nonce = "other"
	if _, err := ms.Redeem(ctx, dup); !errors.Is(err, ErrIDConflict) {
		t.Fatalf("ID 衝突: %v", err)
	}

	// 承認: 非 admin / 未知 / admin 自身は不可。承認は冪等
	if _, err := ms.Approve(ctx, member("x", "member", "active"), "m-new", []byte{1}); !errors.Is(err, ErrNotAdmin) {
		t.Fatalf("非 admin: %v", err)
	}
	if _, err := ms.Approve(ctx, admin, "nobody", []byte{1}); !errors.Is(err, ErrMemberNotFound) {
		t.Fatalf("未知: %v", err)
	}
	if _, err := ms.Approve(ctx, admin, adminID, []byte{1}); !errors.As(err, &ie) {
		t.Fatalf("admin 自身: %v", err)
	}
	m, err := ms.Approve(ctx, admin, "m-new", []byte("sig1"))
	if err != nil || m.Status != "active" || string(m.ApprovalSig) != "sig1" {
		t.Fatalf("承認: %+v %v", m, err)
	}
	m, err = ms.Approve(ctx, admin, "m-new", []byte("sig2"))
	if err != nil || string(m.ApprovalSig) != "sig1" {
		t.Fatalf("冪等(最初の署名のまま): %+v %v", m, err)
	}
	st.Update(ctx, func(q *store.Queries) error { return q.SetMemberStatus(ctx, "m-new", "disabled") })
	if _, err := ms.Approve(ctx, admin, "m-new", []byte("sig3")); !errors.As(err, &ie) {
		t.Fatalf("無効のメンバー: %v", err)
	}
}

func TestEnrollAndRecover(t *testing.T) {
	ctx := context.Background()
	st := openStore(t)
	seed(t, st, "editor")
	svc := NewEnrollService(st, testClock()).WithRand(bytes.NewReader(bytes.Repeat([]byte{1, 2, 3, 4}, 64)))
	yes := func(store.Member) bool { return true }
	no := func(store.Member) bool { return false }
	in := func(ch []byte, dev string) EnrollInput {
		return EnrollInput{MemberID: memID, Challenge: ch, DeviceID: dev, DeviceName: "n", DeviceSignPK: []byte{1}}
	}

	// 未知のメンバーにも同じ形でチャレンジを返すが保存しない
	u, err := svc.IssueChallenge(ctx, store.ChallengeEnroll, "ghost")
	if err != nil || u.Known || len(u.Challenge) != 32 || u.ExpiresAt != testNow.Add(ChallengeTTL).Unix() {
		t.Fatalf("未知: %+v %v", u, err)
	}
	if _, err := svc.Enroll(ctx, EnrollInput{MemberID: "ghost", Challenge: u.Challenge, DeviceID: "d"}, yes); !errors.Is(err, ErrAuthFailed) {
		t.Fatalf("未知の enroll: %v", err)
	}
	c1, _ := svc.IssueChallenge(ctx, store.ChallengeEnroll, memID)
	if !c1.Known {
		t.Fatal("既知のはず")
	}
	// 署名不正はチャレンジを消費しない → 同じチャレンジで正しい署名なら通る
	if _, err := svc.Enroll(ctx, in(c1.Challenge, "dev-new"), no); !errors.Is(err, ErrAuthFailed) {
		t.Fatalf("署名不正: %v", err)
	}
	if _, err := svc.Enroll(ctx, in(c1.Challenge, "dev-new"), yes); err != nil {
		t.Fatalf("署名正: %v", err)
	}
	// 使用済みチャレンジは再利用不可
	if _, err := svc.Enroll(ctx, in(c1.Challenge, "dev-new2"), yes); !errors.Is(err, ErrAuthFailed) {
		t.Fatalf("再利用: %v", err)
	}
	// 用途違い(recover 用で enroll)は失敗
	c2, _ := svc.IssueChallenge(ctx, store.ChallengeRecover, memID)
	if _, err := svc.Enroll(ctx, in(c2.Challenge, "dev-x"), yes); !errors.Is(err, ErrAuthFailed) {
		t.Fatalf("用途違い: %v", err)
	}
	// 端末 ID の衝突
	c3, _ := svc.IssueChallenge(ctx, store.ChallengeEnroll, memID)
	if _, err := svc.Enroll(ctx, in(c3.Challenge, "dev-new"), yes); !errors.Is(err, ErrIDConflict) {
		t.Fatalf("ID 衝突: %v", err)
	}

	// recover: 役割と admin_sign_wrap の不整合は InputError。成功すると資格情報が置き換わり ops_event が残る
	creds := NewCredentials{KDFSalt: []byte{9}, KDFParams: KDFParams{Alg: "argon2id", OpsLimit: 1, MemLimit: 2}, AccountAuthPK: []byte{8}, EWrap: []byte{7}}
	c4, _ := svc.IssueChallenge(ctx, store.ChallengeRecover, memID)
	withWrap := creds
	withWrap.AdminSignWrap = []byte{1}
	var ie *InputError
	if _, err := svc.Recover(ctx, RecoverInput{EnrollInput: in(c4.Challenge, "dev-r"), Credentials: withWrap}, yes); !errors.As(err, &ie) {
		t.Fatalf("member に admin_sign_wrap: %v", err)
	}
	c5, _ := svc.IssueChallenge(ctx, store.ChallengeRecover, memID)
	m, err := svc.Recover(ctx, RecoverInput{EnrollInput: in(c5.Challenge, "dev-r"), Credentials: creds}, yes)
	if err != nil || !bytes.Equal(m.AccountAuthPK, []byte{8}) || !bytes.Equal(m.KDFSalt, []byte{9}) {
		t.Fatalf("recover: %+v %v", m, err)
	}
	// 無効のメンバーは復旧できない(署名が正しくても)
	st.Update(ctx, func(q *store.Queries) error { return q.SetMemberStatus(ctx, memID, "disabled") })
	c6, _ := svc.IssueChallenge(ctx, store.ChallengeRecover, memID)
	if _, err := svc.Recover(ctx, RecoverInput{EnrollInput: in(c6.Challenge, "dev-r2"), Credentials: creds}, yes); !errors.Is(err, ErrMemberDisabled) {
		t.Fatalf("無効: %v", err)
	}
	c7, _ := svc.IssueChallenge(ctx, store.ChallengeEnroll, memID)
	if _, err := svc.Enroll(ctx, in(c7.Challenge, "dev-e2"), yes); !errors.Is(err, ErrMemberDisabled) {
		t.Fatalf("無効の enroll: %v", err)
	}
}

func TestUpdateCredentials(t *testing.T) {
	ctx := context.Background()
	st := openStore(t)
	seed(t, st, "editor")
	svc := NewEnrollService(st, testClock())
	creds := &NewCredentials{KDFSalt: []byte{9}, KDFParams: KDFParams{Alg: "argon2id", OpsLimit: 1, MemLimit: 2}, AccountAuthPK: []byte{8}, EWrap: []byte{7}}
	yes := func(store.Member) bool { return true }

	if _, err := svc.UpdateCredentials(ctx, memID, creds, nil, func(store.Member) bool { return false }); !errors.Is(err, ErrCurrentAuthInvalid) {
		t.Fatalf("現在の証明が不正: %v", err)
	}
	var ie *InputError
	if _, err := svc.UpdateCredentials(ctx, memID, nil, &NewRecovery{RecoveryWrap: []byte{1}, RecoveryAuthPK: []byte{2}}, yes); !errors.As(err, &ie) {
		t.Fatalf("recovery_wrap の長さ: %v", err)
	}
	if _, err := svc.UpdateCredentials(ctx, memID, creds, nil, yes); err == nil {
		// member に admin_sign_wrap が無いので通るのが正
	} else {
		t.Fatalf("member の資格情報変更: %v", err)
	}
	// admin は 104B・admin_sign_wrap 必須
	if _, err := svc.UpdateCredentials(ctx, adminID, creds, nil, yes); !errors.As(err, &ie) {
		t.Fatalf("admin に admin_sign_wrap なし: %v", err)
	}
	rec := &NewRecovery{RecoveryWrap: bytes.Repeat([]byte{1}, 104), RecoveryAuthPK: bytes.Repeat([]byte{2}, 32)}
	m, err := svc.UpdateCredentials(ctx, adminID, nil, rec, yes)
	if err != nil || len(m.RecoveryWrap) != 104 {
		t.Fatalf("admin の recovery: %+v %v", m, err)
	}
	// 未知のメンバー(認証済みでは到達しない)
	if _, err := svc.UpdateCredentials(ctx, "ghost", creds, nil, yes); !errors.Is(err, ErrMemberNotFound) {
		t.Fatalf("未知: %v", err)
	}
}

func TestSyncPullPaging(t *testing.T) {
	ctx := context.Background()
	st := openStore(t)
	admin, mem := seed(t, st, "viewer")
	items := NewItemService(st)
	for i := 0; i < 5; i++ {
		if _, err := items.Put(ctx, admin, vaultID, "00000000-0000-4000-8000-00000000d00"+string(rune('0'+i)), 0, []byte{byte(i)}); err != nil {
			t.Fatal(err)
		}
	}
	// 無関係の保管庫(mem は非メンバー)の変更は見えない
	st.Update(ctx, func(q *store.Queries) error {
		_, err := q.InsertVault(ctx, store.Vault{ID: "00000000-0000-4000-8000-0000000000ff", Kind: "personal", MetaBlob: []byte{1}, CreatedAt: 1})
		return err
	})
	svc := NewSyncService(st)
	var since int64
	var seen int
	for pages := 0; pages < 20; pages++ {
		p, err := svc.Pull(ctx, memID, since, 2)
		if err != nil {
			t.Fatal(err)
		}
		if p.Cursor > p.HeadSeq || len(p.Changes) > 2 {
			t.Fatalf("cursor/limit: %+v", p)
		}
		for _, c := range p.Changes {
			if c.VaultID != "" && c.VaultID != vaultID {
				t.Fatalf("他の保管庫が漏れた: %+v", c)
			}
		}
		seen += len(p.Changes)
		since = p.Cursor
		if !p.HasMore {
			break
		}
	}
	if seen < 5 {
		t.Fatalf("少なくとも item 5 件は届く: %d", seen)
	}
	// limit <= 0 は既定、巨大値は上限に丸める(エラーにしない)
	if _, err := svc.Pull(ctx, memID, 0, 0); err != nil {
		t.Fatal(err)
	}
	if p, err := svc.Pull(ctx, memID, 0, 1<<30); err != nil || len(p.Members) != 2 {
		t.Fatalf("巨大 limit: %v", err)
	}
	// 変更が無ければ cursor は since のまま
	head, _ := svc.Pull(ctx, memID, 0, 1000)
	p, err := svc.Pull(ctx, memID, head.HeadSeq, 10)
	if err != nil || p.Cursor != head.HeadSeq || len(p.Changes) != 0 || p.HasMore {
		t.Fatalf("空: %+v %v", p, err)
	}
	_ = mem
}

func TestRestoreDeclaration(t *testing.T) {
	ctx := context.Background()
	st := openStore(t)
	admin, mem := seed(t, st, "editor")
	svc := NewRestoreDeclarationService(st)

	if _, err := svc.Get(ctx); !errors.Is(err, ErrNoRestoreDeclaration) {
		t.Fatalf("meta なし: %v", err)
	}
	d := RestoreDeclaration{ServerID: "srv", RestoreID: "r0", BaseRestoreID: "r0", HeadSeq: 3, DeclaredAt: 5, Sig: []byte{1}}
	if err := svc.Post(ctx, mem, "dev-mem-1", d); !errors.Is(err, ErrNotAdmin) {
		t.Fatalf("非 admin: %v", err)
	}
	if err := svc.Post(ctx, admin, "dev-admin-1", d); !errors.Is(err, ErrNotRestored) {
		t.Fatalf("meta なし(未復元): %v", err)
	}
	st.Update(ctx, func(q *store.Queries) error { return q.EnsureMeta(ctx, "srv", "r0", 1) })
	if err := svc.Post(ctx, admin, "dev-admin-1", d); !errors.Is(err, ErrNotRestored) {
		t.Fatalf("epoch 0: %v", err)
	}
	st.Update(ctx, func(q *store.Queries) error { return q.MarkRestored(ctx, "r1", 3, 4) })
	if _, err := svc.Get(ctx); !errors.Is(err, ErrNoRestoreDeclaration) {
		t.Fatalf("宣言なし: %v", err)
	}
	// meta と一致しない宣言(restore_id / base / head_seq / server_id)は拒否
	for name, mut := range map[string]func(*RestoreDeclaration){
		"restore_id": func(x *RestoreDeclaration) { x.RestoreID = "r9" },
		"base":       func(x *RestoreDeclaration) { x.BaseRestoreID = "r9" },
		"head_seq":   func(x *RestoreDeclaration) { x.HeadSeq = 99 },
		"server_id":  func(x *RestoreDeclaration) { x.ServerID = "other" },
	} {
		x := RestoreDeclaration{ServerID: "srv", RestoreID: "r1", BaseRestoreID: "r0", HeadSeq: 3, DeclaredAt: 5, Sig: []byte{1}}
		mut(&x)
		if err := svc.Post(ctx, admin, "dev-admin-1", x); !errors.Is(err, ErrRestoreMismatch) {
			t.Fatalf("%s: %v", name, err)
		}
	}
	good := RestoreDeclaration{ServerID: "srv", RestoreID: "r1", BaseRestoreID: "r0", HeadSeq: 3, DeclaredAt: 5, Sig: []byte{1}}
	if err := svc.Post(ctx, admin, "dev-admin-1", good); err != nil {
		t.Fatal(err)
	}
	good.Sig = []byte{2} // 同じ restore_id は置き換え
	if err := svc.Post(ctx, admin, "dev-admin-1", good); err != nil {
		t.Fatal(err)
	}
	got, err := svc.Get(ctx)
	if err != nil || got.ServerID != "srv" || !bytes.Equal(got.Sig, []byte{2}) || got.HeadSeq != 3 {
		t.Fatalf("get: %+v %v", got, err)
	}
	// 次の復元で restore_id が進むと、前の宣言は現在のものとして返らない
	st.Update(ctx, func(q *store.Queries) error { return q.MarkRestored(ctx, "r2", 3, 6) })
	if _, err := svc.Get(ctx); !errors.Is(err, ErrNoRestoreDeclaration) {
		t.Fatalf("restore_id が進んだ後: %v", err)
	}
}

// ---- 共有の保管庫(T121 / T124。ADR-020) ----

const (
	sharedVaultID = "00000000-0000-4000-8000-0000000000c1"
	thirdID       = "00000000-0000-4000-8000-0000000000b2"
)

func wrap109(tag byte) []byte { return bytes.Repeat([]byte{tag}, 109) }

// 選ばれていないメンバーは vault_key_wrap も版も取得できない。見るだけは書けない。管理者でも他人の個人の保管庫は取れない。
func TestSharedVaultAccess(t *testing.T) {
	ctx := context.Background()
	st := openStore(t)
	admin, mem := seed(t, st, "viewer")
	third := member(thirdID, "member", "active")
	const personal = "00000000-0000-4000-8000-0000000000c2" // mem の個人の保管庫
	if err := st.Update(ctx, func(q *store.Queries) error {
		if err := q.InsertMember(ctx, third); err != nil {
			return err
		}
		owner := memID
		if _, err := q.InsertVault(ctx, store.Vault{ID: personal, Kind: "personal", MetaBlob: []byte("P-META"), CreatedAt: 1, OwnerMember: &owner}); err != nil {
			return err
		}
		if _, err := q.UpsertMembership(ctx, store.Membership{VaultID: personal, MemberID: memID, Role: "editor", KeyGeneration: 1}); err != nil {
			return err
		}
		_, err := q.InsertKeyWrap(ctx, store.KeyWrap{VaultID: personal, MemberID: memID, KeyGeneration: 1, WrappedVK: []byte("P-WRAP")})
		return err
	}); err != nil {
		t.Fatal(err)
	}
	vaults, items, sync := NewVaultService(st, testClock()), NewItemService(st), NewSyncService(st)

	// mem が共有の保管庫を作り、third を「見るだけ」で入れる。admin は選ばれていない
	if _, err := vaults.Create(ctx, mem, sharedVaultID, []byte("S-META"), wrap109(1)); err != nil {
		t.Fatal(err)
	}
	if _, err := vaults.Create(ctx, mem, sharedVaultID, []byte("S-META"), wrap109(1)); !errors.Is(err, ErrIDConflict) {
		t.Fatalf("同じ ID: %v", err)
	}
	if _, err := vaults.PutMember(ctx, mem, sharedVaultID, thirdID, "viewer", []WrapInput{{KeyGeneration: 1, WrappedVK: wrap109(2)}}); err != nil {
		t.Fatal(err)
	}
	const item = "00000000-0000-4000-8000-00000000e001"
	if _, err := items.PutSealed(ctx, mem, sharedVaultID, item, 0, []byte("S-BLOB"), 1, false); err != nil {
		t.Fatal(err)
	}
	if _, err := items.Put(ctx, mem, personal, item, 0, []byte("P-BLOB")); err != nil {
		t.Fatal(err)
	}

	// 管理者(選ばれていない): 共有の保管庫も、他人の個人の保管庫も、同期にも一覧にも履歴にも出ない
	page, err := sync.Pull(ctx, adminID, 0, 1000)
	if err != nil {
		t.Fatal(err)
	}
	for _, c := range page.Changes {
		if c.VaultID == sharedVaultID || c.VaultID == personal {
			t.Fatalf("管理者の同期に他人の保管庫が出た: %+v", c)
		}
	}
	for _, vid := range []string{sharedVaultID, personal} {
		if _, _, err := vaults.CurrentItems(ctx, admin, vid, "", 10); !errors.Is(err, ErrVaultNotMember) {
			t.Fatalf("管理者の一覧(%s): %v", vid, err)
		}
		if _, err := items.Versions(ctx, admin, vid, item); !errors.Is(err, ErrVaultNotMember) {
			t.Fatalf("管理者の履歴(%s): %v", vid, err)
		}
		if _, err := items.PutSealed(ctx, admin, vid, item, 1, []byte("x"), 1, false); !errors.Is(err, ErrVaultNotMember) {
			t.Fatalf("管理者の書き込み(%s): %v", vid, err)
		}
		if _, err := vaults.PutMember(ctx, admin, vid, adminID, "editor", []WrapInput{{KeyGeneration: 1, WrappedVK: wrap109(9)}}); !errors.Is(err, ErrVaultNotMember) {
			t.Fatalf("管理者が自分を足す(%s): %v", vid, err)
		}
		if _, err := vaults.Rotate(ctx, admin, vid, 1, nil, []MemberWrap{{MemberID: adminID, WrappedVK: wrap109(9)}}, []byte("META2")); !errors.Is(err, ErrVaultNotMember) {
			t.Fatalf("管理者の作り直し(%s): %v", vid, err)
		}
	}
	// 見るだけ: 読めるが書けない。自分宛ての包みだけが届く。メンバーの操作はできない
	if _, err := items.PutSealed(ctx, third, sharedVaultID, item, 1, []byte("x"), 1, false); !errors.Is(err, ErrViewerCannotWrite) {
		t.Fatalf("見るだけの書き込み: %v", err)
	}
	if _, err := items.Delete(ctx, third, sharedVaultID, item, 1); !errors.Is(err, ErrViewerCannotWrite) {
		t.Fatalf("見るだけの削除: %v", err)
	}
	if _, err := vaults.PutMember(ctx, third, sharedVaultID, adminID, "viewer", []WrapInput{{KeyGeneration: 1, WrappedVK: wrap109(9)}}); !errors.Is(err, ErrNotOwner) {
		t.Fatalf("見るだけのメンバー追加: %v", err)
	}
	if got, _, err := vaults.CurrentItems(ctx, third, sharedVaultID, "", 10); err != nil || len(got) != 1 || string(got[0].Blob) != "S-BLOB" {
		t.Fatalf("見るだけの一覧: %+v %v", got, err)
	}
	page, _ = sync.Pull(ctx, thirdID, 0, 1000)
	wraps := 0
	for _, c := range page.Changes {
		if c.KeyWrap != nil {
			wraps++
			if c.KeyWrap.MemberID != thirdID || !bytes.Equal(c.KeyWrap.WrappedVK, wrap109(2)) || c.KeyWrap.WrappedBy == nil || *c.KeyWrap.WrappedBy != memID {
				t.Fatalf("見るだけに届いた包み = %+v", c.KeyWrap)
			}
		}
		if c.VaultID == personal {
			t.Fatalf("他人の個人の保管庫が届いた: %+v", c)
		}
	}
	if wraps != 1 {
		t.Fatalf("見るだけに届いた包みの数 = %d", wraps)
	}
	// 版 1 の端末には共有の保管庫を出さない
	old, _ := sync.PullFor(ctx, memID, 1, 0, 1000)
	for _, c := range old.Changes {
		if c.VaultID != personal {
			t.Fatalf("版 1 に共有の保管庫が出た: %+v", c)
		}
	}
	if len(old.Changes) == 0 {
		t.Fatal("版 1 に個人の保管庫が出ない")
	}

	// 作り直し(third を外す): 外された人は新しい世代の包みを取得できない
	if _, err := vaults.Rotate(ctx, mem, sharedVaultID, 1, []string{thirdID}, []MemberWrap{{MemberID: memID, WrappedVK: wrap109(3)}, {MemberID: thirdID, WrappedVK: wrap109(4)}}, []byte("META2")); !errors.Is(err, ErrKeyWrapsMismatch) {
		t.Fatalf("外す人への包み: %v", err)
	}
	v, err := vaults.Rotate(ctx, mem, sharedVaultID, 1, []string{thirdID}, []MemberWrap{{MemberID: memID, WrappedVK: wrap109(3)}}, []byte("META2"))
	if err != nil || v.KeyGeneration != 2 || v.RotationPending {
		t.Fatalf("作り直し: %+v %v", v, err)
	}
	page, _ = sync.Pull(ctx, thirdID, 0, 1000)
	removed := 0
	for _, c := range page.Changes {
		if c.KeyWrap != nil || c.Item != nil || c.Vault != nil {
			t.Fatalf("外された人に包み・版・保管庫が届いた: %+v", c)
		}
		if c.Membership != nil && c.MembershipRemoved && c.Membership.MemberID == thirdID {
			removed++
		}
	}
	if removed != 1 || len(page.Changes) != 1 {
		t.Fatalf("外された人の同期 = %+v", page.Changes)
	}
	if ws, err := st.R.ListKeyWraps(ctx, thirdID, ""); err != nil || len(ws) != 0 {
		t.Fatalf("外された人宛ての包みが残っている: %d %v", len(ws), err)
	}
	if _, _, err := vaults.CurrentItems(ctx, third, sharedVaultID, "", 10); !errors.Is(err, ErrVaultNotMember) {
		t.Fatalf("外された後の一覧: %v", err)
	}
	var stale *StaleKeyGenerationError
	if _, err := items.PutSealed(ctx, mem, sharedVaultID, item, 1, []byte("x"), 1, false); !errors.As(err, &stale) || stale.Current != 2 {
		t.Fatalf("古い世代での書き込み: %v", err)
	}
	if _, err := vaults.Rotate(ctx, mem, sharedVaultID, 1, nil, []MemberWrap{{MemberID: memID, WrappedVK: wrap109(5)}}, []byte("META2")); !errors.As(err, &stale) {
		t.Fatalf("二重の作り直し: %v", err)
	}
	if rs, _ := st.R.ListVaultRotations(ctx, sharedVaultID); len(rs) != 1 || rs[0].KeyGeneration != 2 || rs[0].RotatedBy != memID || rs[0].RemovedMembers != thirdID {
		t.Fatalf("作り直しの記録 = %+v", rs)
	}
}

func TestDisableMemberService(t *testing.T) {
	ctx := context.Background()
	st := openStore(t)
	admin, mem := seed(t, st, "editor")
	ms, vaults := NewMemberService(st, testClock()), NewVaultService(st, testClock())
	if _, err := vaults.Create(ctx, mem, sharedVaultID, []byte{1}, wrap109(1)); err != nil {
		t.Fatal(err)
	}
	if _, err := vaults.PutMember(ctx, mem, sharedVaultID, adminID, "viewer", []WrapInput{{KeyGeneration: 1, WrappedVK: wrap109(2)}}); err != nil {
		t.Fatal(err)
	}
	rosterMembers := []RosterMember{{MemberID: adminID, PersonalPK: "AQ==", DisplayName: "a", Status: "active"},
		{MemberID: memID, PersonalPK: "AQ==", DisplayName: "m", Status: "disabled"}}
	sort.Slice(rosterMembers, func(i, j int) bool { return rosterMembers[i].MemberID < rosterMembers[j].MemberID })
	roster := RosterInput{Version: 1, Sig: bytes.Repeat([]byte{1}, 64), Members: rosterMembers}
	if _, err := ms.Disable(ctx, mem, memID, roster, "dev-mem-1"); !errors.Is(err, ErrNotAdmin) {
		t.Fatalf("管理者でない: %v", err)
	}
	if _, err := ms.Disable(ctx, admin, adminID, roster, "dev-admin-1"); !errors.Is(err, ErrCannotDisableAdmin) {
		t.Fatalf("管理者の削除: %v", err)
	}
	if _, err := ms.Disable(ctx, admin, "nobody", roster, "dev-admin-1"); !errors.Is(err, ErrMemberNotFound) {
		t.Fatalf("居ないメンバー: %v", err)
	}
	var ie *InputError
	if _, err := ms.Disable(ctx, admin, memID, RosterInput{Version: 1}, "dev-admin-1"); !errors.As(err, &ie) {
		t.Fatalf("形の不正な名簿: %v", err)
	}
	if m, _ := st.R.GetMember(ctx, memID); m.Status != "active" {
		t.Fatalf("拒否されたのに削除された: %s", m.Status)
	}
	m, err := ms.Disable(ctx, admin, memID, roster, "dev-admin-1")
	if err != nil || m.Status != "disabled" {
		t.Fatalf("削除: %+v %v", m, err)
	}
	v, _ := st.R.GetVault(ctx, sharedVaultID)
	if v.OwnerMember != nil || !v.RotationPending {
		t.Fatalf("持ち主だった保管庫 = %+v", v)
	}
	if ws, err := st.R.ListKeyWraps(ctx, memID, ""); err != nil || len(ws) != 0 {
		t.Fatalf("削除した人宛ての包みが残っている: %d %v", len(ws), err)
	}
	// 管理者は持ち主を指名できるが、自分が居ない保管庫の中身は取れない
	ol, err := vaults.Ownerless(ctx, admin)
	if err != nil || len(ol) != 2 { // seed の保管庫(持ち主なし)と、今回のもの
		t.Fatalf("持ち主なし = %+v %v", ol, err)
	}
	if _, err := vaults.AppointOwner(ctx, admin, sharedVaultID, memID); !errors.Is(err, ErrVaultMemberNotFound) {
		t.Fatalf("削除した人の指名: %v", err)
	}
	v, err = vaults.AppointOwner(ctx, admin, sharedVaultID, adminID)
	if err != nil || v.OwnerMember == nil || *v.OwnerMember != adminID {
		t.Fatalf("指名: %+v %v", v, err)
	}
	if got, _ := st.R.GetMembership(ctx, sharedVaultID, adminID); got.Role != "editor" {
		t.Fatalf("指名された人の権限 = %s", got.Role)
	}
	if _, err := vaults.AppointOwner(ctx, admin, sharedVaultID, adminID); !errors.Is(err, ErrOwnerExists) {
		t.Fatalf("持ち主の居る保管庫: %v", err)
	}
}

// 作成時の状態は取引の中で読み直す(認証の後に家族から削除された人の、古い状態のままの要求を通さない)。
func TestCreateVaultRechecksStatusInTransaction(t *testing.T) {
	ctx := context.Background()
	st := openStore(t)
	_, mem := seed(t, st, "editor")
	if err := st.Update(ctx, func(q *store.Queries) error { return q.SetMemberStatus(ctx, memID, "disabled") }); err != nil {
		t.Fatal(err)
	}
	if mem.Status != "active" {
		t.Fatalf("前提: 手元の状態は古いまま(active)のはず: %s", mem.Status)
	}
	vaults := NewVaultService(st, testClock())
	if _, err := vaults.Create(ctx, mem, "00000000-0000-4000-8000-0000000000c9", []byte{1}, wrap109(1)); !errors.Is(err, ErrMemberNotApproved) {
		t.Fatalf("削除済みの人の作成: %v", err)
	}
	if _, err := vaults.PutMember(ctx, mem, sharedVaultID, adminID, "viewer", nil); err == nil {
		t.Fatal("削除済みの人の操作が通った")
	}
}

// レビューの指摘 B5・B6: 家族リカバリーの設定は、取引の中で読み直した本人の状態と、名簿で確かめる。
func TestReviewPutConfigRechecksInTransaction(t *testing.T) {
	ctx := context.Background()
	st := openStore(t)
	_, mem := seed(t, st, "editor")
	fr := NewFamilyRecoveryService(st, testClock())
	in := FamilyConfigInput{Version: 1, ApproverID: adminID, ShareSrvEnc: []byte{1}, ApproverShare: []byte{2},
		FamilyWrap: bytes.Repeat([]byte{3}, familyWrapMemberLen), FamilyAuthPK: bytes.Repeat([]byte{4}, 32)}
	ok := func(store.Member) bool { return true }
	// 名簿がまだ無い: 設定できない(新しい端末が名簿で確かめられない設定を作らせない)
	if _, err := fr.PutConfig(ctx, mem, in, ok); !errors.Is(err, ErrNotInRoster) {
		t.Fatalf("名簿なし: %v", err)
	}
	// 認証の後に家族から削除された(渡された actor は active のまま)
	if err := st.Update(ctx, func(q *store.Queries) error { return q.SetMemberStatus(ctx, memID, "disabled") }); err != nil {
		t.Fatal(err)
	}
	if _, err := fr.PutConfig(ctx, mem, in, ok); !errors.Is(err, ErrMemberNotApproved) {
		t.Fatalf("取引の中の状態を見ていない: %v", err)
	}
	if _, err := st.R.GetRecoveryConfig(ctx, memID); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("削除された人の設定が残った: %v", err)
	}
}

// レビューの指摘 B7: メンバーが 1 人も残っていない「持ち主なし」の保管庫は、指名できる人が居ないので一覧に出さない(データは残す)。
func TestReviewOwnerlessSkipsVaultWithoutMembers(t *testing.T) {
	ctx := context.Background()
	st := openStore(t)
	admin, mem := seed(t, st, "editor")
	ms, vaults := NewMemberService(st, testClock()), NewVaultService(st, testClock())
	before, err := vaults.Ownerless(ctx, admin)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := vaults.Create(ctx, mem, sharedVaultID, []byte{1}, wrap109(1)); err != nil {
		t.Fatal(err)
	}
	rosterMembers := []RosterMember{{MemberID: adminID, PersonalPK: "AQ==", DisplayName: "a", Status: "active"},
		{MemberID: memID, PersonalPK: "AQ==", DisplayName: "m", Status: "disabled"}}
	sort.Slice(rosterMembers, func(i, j int) bool { return rosterMembers[i].MemberID < rosterMembers[j].MemberID })
	if _, err := ms.Disable(ctx, admin, memID, RosterInput{Version: 1, Sig: bytes.Repeat([]byte{1}, 64), Members: rosterMembers}, "dev-admin-1"); err != nil {
		t.Fatal(err)
	}
	v, err := st.R.GetVault(ctx, sharedVaultID)
	if err != nil || v.OwnerMember != nil {
		t.Fatalf("保管庫は持ち主なしで残る(消さない): %+v %v", v, err)
	}
	if ms, err := st.R.ListMemberships(ctx, sharedVaultID); err != nil || len(ms) != 0 {
		t.Fatalf("前提: メンバーは 0 人 = %+v %v", ms, err)
	}
	after, err := vaults.Ownerless(ctx, admin)
	if err != nil || len(after) != len(before) {
		t.Fatalf("持ち主なしの一覧 = %+v %v(前は %d 件)", after, err, len(before))
	}
	for _, o := range after {
		if o.VaultID == sharedVaultID || len(o.MemberIDs) == 0 {
			t.Fatalf("メンバーの居ない保管庫が一覧に出た: %+v", o)
		}
	}
}

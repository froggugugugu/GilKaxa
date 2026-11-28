package store

import (
	"context"
	"path/filepath"
	"testing"
)

func TestDeleteExpiredUnusedAdminInvites(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "gk.db"), Options{})
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	used := int64(50)
	by := "creator"
	// 期限切れ・未使用の admin(削除対象)。
	ins := func(q *Queries, h byte, role string, exp int64, usedAt *int64, createdBy *string) {
		t.Helper()
		if err := q.InsertInvite(ctx, Invite{TokenHash: []byte{h}, Role: role, ExpiresAt: exp, UsedAt: usedAt, CreatedBy: createdBy}); err != nil {
			t.Fatal(err)
		}
	}
	if err := st.Update(ctx, func(q *Queries) error {
		if err := q.InsertMember(ctx, Member{ID: by, DisplayName: "x", Role: "member", PersonalPK: []byte{1}, AccountAuthPK: []byte{1},
			KDFSalt: []byte{1}, KDFParams: "{}", EWrapPersonalSK: []byte{1}, RecoveryWrap: []byte{5}, RecoveryAuthPK: []byte{6}, Status: "active"}); err != nil {
			return err
		}
		ins(q, 1, "admin", 100, nil, nil)   // 期限切れ・未使用 admin
		ins(q, 2, "admin", 100, &used, nil) // 使用済み admin
		ins(q, 3, "member", 100, nil, &by)  // 期限切れ member
		ins(q, 4, "member", 1000, nil, &by) // 有効 member
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	var n int64
	if err := st.Update(ctx, func(q *Queries) error {
		var err error
		n, err = q.DeleteExpiredUnusedAdminInvites(ctx, 100) // expires_at <= now が期限切れ
		return err
	}); err != nil || n != 1 {
		t.Fatalf("削除件数 %d, err %v", n, err)
	}
	for h, want := range map[byte]bool{1: false, 2: true, 3: true, 4: true} {
		_, err := st.R.GetInvite(ctx, []byte{h})
		if (err == nil) != want {
			t.Errorf("invite %d の残存 = %v, want %v", h, err == nil, want)
		}
	}
	// 削除後は新しい admin 招待を入れられる。
	if err := st.Update(ctx, func(q *Queries) error { ins(q, 5, "admin", 200, nil, nil); return nil }); err != nil {
		t.Fatal(err)
	}
}

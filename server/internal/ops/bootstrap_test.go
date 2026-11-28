package ops

import (
	"bytes"
	"context"
	"path/filepath"
	"testing"
	"time"

	"gilkaxa/server/internal/store"
)

func openStore(t *testing.T) *store.Store {
	t.Helper()
	st, err := store.Open(context.Background(), filepath.Join(t.TempDir(), "gk.db"), store.Options{})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { st.Close() })
	return st
}

func TestEnsureServerIDStable(t *testing.T) {
	st := openStore(t)
	a, err := EnsureServerID(context.Background(), st, 1)
	if err != nil || len(a) != 32 {
		t.Fatalf("server_id: %q %v", a, err)
	}
	b, err := EnsureServerID(context.Background(), st, 1)
	if err != nil || a != b {
		t.Fatalf("2 回目で変わった: %q %q %v", a, b, err)
	}
}

func TestIssueBootstrapInviteOnce(t *testing.T) {
	ctx := context.Background()
	st := openStore(t)
	now := time.Now()
	tok, issued, err := IssueBootstrapInvite(ctx, st, now, NewRand())
	if err != nil || !issued || len(tok) != 43 {
		t.Fatalf("初回は発行: %q %v %v", tok, issued, err)
	}
	// DB にはハッシュだけ。平文トークンは保存されない。
	inv, err := st.R.GetInvite(ctx, HashInviteToken(tok))
	if err != nil || inv.Role != "admin" || inv.CreatedBy != nil || inv.UsedAt != nil || inv.ExpiresAt != now.Add(BootstrapInviteTTL).Unix() {
		t.Fatalf("招待: %+v %v", inv, err)
	}
	if bytes.Contains(inv.TokenHash, []byte(tok)) {
		t.Fatal("平文が保存されている")
	}
	// 未使用の admin 招待が残っている間は再発行しない。
	tok2, issued, err := IssueBootstrapInvite(ctx, st, now, NewRand())
	if err != nil || issued || tok2 != "" {
		t.Fatalf("2 回目は発行しない: %q %v %v", tok2, issued, err)
	}
}

func TestIssueBootstrapInviteSkippedWhenAdminExists(t *testing.T) {
	ctx := context.Background()
	st := openStore(t)
	err := st.Update(ctx, func(q *store.Queries) error {
		return q.InsertMember(ctx, store.Member{
			ID: "m1", DisplayName: "a", Role: "admin", PersonalPK: []byte{1}, AccountAuthPK: []byte{2},
			KDFSalt: []byte{3}, KDFParams: "{}", EWrapPersonalSK: []byte{4}, AdminSignWrap: []byte{5}, Status: "active",
		})
	})
	if err != nil {
		t.Fatalf("InsertMember: %v", err)
	}
	tok, issued, err := IssueBootstrapInvite(ctx, st, time.Now(), NewRand())
	if err != nil || issued || tok != "" {
		t.Fatalf("管理者が居るなら発行しない: %q %v %v", tok, issued, err)
	}
}

package ops

import (
	"bytes"
	"context"
	"crypto/rand"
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
	tok, issued, err := IssueBootstrapInvite(ctx, st, now, rand.Reader)
	if err != nil || !issued || len(tok) != 43 {
		t.Fatalf("初回は発行: %q %v %v", tok, issued, err)
	}
	// DB にはハッシュだけ。平文トークンは保存されない。
	inv, err := st.R.GetInvite(ctx, store.HashInviteToken(tok))
	if err != nil || inv.Role != "admin" || inv.CreatedBy != nil || inv.UsedAt != nil || inv.ExpiresAt != now.Add(BootstrapInviteTTL).Unix() {
		t.Fatalf("招待: %+v %v", inv, err)
	}
	if bytes.Contains(inv.TokenHash, []byte(tok)) {
		t.Fatal("平文が保存されている")
	}
	// 未使用の admin 招待が残っている間は再発行しない。
	tok2, issued, err := IssueBootstrapInvite(ctx, st, now, rand.Reader)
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
			KDFSalt: []byte{3}, RecoveryWrap: []byte{5}, RecoveryAuthPK: []byte{6}, KDFParams: "{}", EWrapPersonalSK: []byte{4}, AdminSignWrap: []byte{5}, Status: "active",
		})
	})
	if err != nil {
		t.Fatalf("InsertMember: %v", err)
	}
	tok, issued, err := IssueBootstrapInvite(ctx, st, time.Now(), rand.Reader)
	if err != nil || issued || tok != "" {
		t.Fatalf("管理者が居るなら発行しない: %q %v %v", tok, issued, err)
	}
}

func TestIssueBootstrapInviteReissuesAfterExpiry(t *testing.T) {
	ctx := context.Background()
	st := openStore(t)
	t0 := time.Unix(1_800_000_000, 0)
	old, issued, err := IssueBootstrapInvite(ctx, st, t0, rand.Reader)
	if err != nil || !issued {
		t.Fatalf("初回: %v %v", issued, err)
	}
	// 期限の 1 秒前はまだ再発行しない(使える招待が残っている)。
	if _, issued, err := IssueBootstrapInvite(ctx, st, t0.Add(BootstrapInviteTTL-time.Second), rand.Reader); err != nil || issued {
		t.Fatalf("期限前は再発行しない: %v %v", issued, err)
	}
	// 期限ちょうどから再発行できる(RedeemInvite と同じ境界)。
	now := t0.Add(BootstrapInviteTTL)
	tok, issued, err := IssueBootstrapInvite(ctx, st, now, rand.Reader)
	if err != nil || !issued || tok == "" || tok == old {
		t.Fatalf("期限後は再発行: %q %v %v", tok, issued, err)
	}
	if _, err := st.R.GetInvite(ctx, store.HashInviteToken(old)); err == nil {
		t.Fatal("期限切れの招待が残っている")
	}
	inv, err := st.R.GetInvite(ctx, store.HashInviteToken(tok))
	if err != nil || inv.Role != "admin" || inv.ExpiresAt != now.Add(BootstrapInviteTTL).Unix() {
		t.Fatalf("新しい招待: %+v %v", inv, err)
	}
	// 新しい招待が生きている間はまた発行しない。
	if _, issued, err := IssueBootstrapInvite(ctx, st, now.Add(BootstrapInviteTTL-time.Second), rand.Reader); err != nil || issued {
		t.Fatalf("再々発行しない: %v %v", issued, err)
	}
}

func TestIssueBootstrapInviteExpiredButAdminExistsDoesNotTouchInvites(t *testing.T) {
	ctx := context.Background()
	st := openStore(t)
	t0 := time.Unix(1_800_000_000, 0)
	old, _, _ := IssueBootstrapInvite(ctx, st, t0, rand.Reader)
	if err := st.Update(ctx, func(q *store.Queries) error {
		return q.InsertMember(ctx, store.Member{
			ID: "m1", DisplayName: "a", Role: "admin", PersonalPK: []byte{1}, AccountAuthPK: []byte{2},
			KDFSalt: []byte{3}, RecoveryWrap: []byte{5}, RecoveryAuthPK: []byte{6}, KDFParams: "{}", EWrapPersonalSK: []byte{4}, AdminSignWrap: []byte{5}, Status: "active",
		})
	}); err != nil {
		t.Fatal(err)
	}
	if tok, issued, err := IssueBootstrapInvite(ctx, st, t0.Add(30*24*time.Hour), rand.Reader); err != nil || issued || tok != "" {
		t.Fatalf("管理者が居れば発行しない: %q %v %v", tok, issued, err)
	}
	if _, err := st.R.GetInvite(ctx, store.HashInviteToken(old)); err != nil {
		t.Fatalf("管理者が居るときは招待を掃除しない: %v", err)
	}
}

// 招待は docker logs に残るので、有効期間は短く保つ(L-5)。延ばすならセキュリティの判断を経る。
func TestBootstrapInviteTTLIsShort(t *testing.T) {
	if BootstrapInviteTTL > time.Hour {
		t.Fatalf("BootstrapInviteTTL = %v(1 時間以下にする)", BootstrapInviteTTL)
	}
}

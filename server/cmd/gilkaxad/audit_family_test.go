package main

import (
	"bytes"
	"context"
	"errors"
	"io"
	"log/slog"
	"path/filepath"
	"testing"
	"time"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/store"
)

// L-5: セルフチェックの口は、今の server_secret で開けない断片を数える(秘密を取り違えると全件が開けない)。
func TestFamilySharesProbeCountsUnreadable(t *testing.T) {
	ctx := context.Background()
	st, err := store.Open(ctx, filepath.Join(t.TempDir(), "p.db"), store.Options{})
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	secret := bytes.Repeat([]byte{5}, 32)
	if total, bad, err := familySharesProbe(st, secret)(ctx); err != nil || total != 0 || bad != 0 {
		t.Fatalf("設定なし = %d %d %v", total, bad, err)
	}
	const principal, approver = "aaaaaaaa-0000-4000-8000-000000000001", "aaaaaaaa-0000-4000-8000-000000000002"
	sealed, err := auth.SealFamilyShareAtRest(secret, principal, 1, bytes.Repeat([]byte{9}, 32), nil)
	if err != nil {
		t.Fatal(err)
	}
	if err := st.Update(ctx, func(q *store.Queries) error {
		for _, id := range []string{principal, approver} {
			if err := q.InsertMember(ctx, store.Member{ID: id, DisplayName: "家族", Role: "member", PersonalPK: bytes.Repeat([]byte{1}, 32),
				AccountAuthPK: []byte("a"), KDFSalt: []byte("s"), KDFParams: "{}", EWrapPersonalSK: []byte("e"), RecoveryWrap: []byte("r"),
				RecoveryAuthPK: []byte("p"), CreatedAt: 1, Status: "active"}); err != nil {
				return err
			}
		}
		return q.PutRecoveryConfig(ctx, store.RecoveryConfig{MemberID: principal, Version: 1, FamilyWrap: bytes.Repeat([]byte{2}, 72),
			FamilyAuthPK: bytes.Repeat([]byte{3}, 32)},
			[]store.RecoveryShare{{MemberID: principal, ApproverMember: approver, Version: 1, ShareSrvEnc: sealed, ApproverShare: bytes.Repeat([]byte{4}, 110)}})
	}); err != nil {
		t.Fatal(err)
	}
	if total, bad, err := familySharesProbe(st, secret)(ctx); err != nil || total != 1 || bad != 0 {
		t.Fatalf("正しい秘密 = %d %d %v", total, bad, err)
	}
	if total, bad, err := familySharesProbe(st, bytes.Repeat([]byte{6}, 32))(ctx); err != nil || total != 1 || bad != 1 {
		t.Fatalf("別の秘密 = %d %d %v", total, bad, err)
	}
}

// L-2: 通知メールは、失敗したら決めた回数だけやり直す。成功したら止まる。停止(ctx の終了)でもやめる。
func TestNotifyWithRetry(t *testing.T) {
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	waits := []time.Duration{time.Millisecond, time.Millisecond, time.Millisecond}
	n := 0
	notifyWithRetry(context.Background(), waits, log, func(context.Context) error {
		n++
		if n < 3 {
			return errors.New("smtp")
		}
		return nil
	})
	if n != 3 {
		t.Fatalf("3 回めで成功するまで試すはず: %d 回", n)
	}
	n = 0
	notifyWithRetry(context.Background(), waits, log, func(context.Context) error { n++; return errors.New("smtp") })
	if n != 4 {
		t.Fatalf("全部で 4 回(最初 + やり直し 3 回)のはず: %d 回", n)
	}
	ctx, cancel := context.WithCancel(context.Background())
	n = 0
	notifyWithRetry(ctx, []time.Duration{time.Hour}, log, func(context.Context) error { n++; cancel(); return errors.New("smtp") })
	if n != 1 {
		t.Fatalf("停止の後はやり直さないはず: %d 回", n)
	}
}

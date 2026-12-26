package store

import (
	"context"
	"testing"
	"time"
)

func TestAuthChallengeLifecycle(t *testing.T) {
	ctx := context.Background()
	var now = fixedNow
	clock := ClockFunc(func() time.Time { return now })
	s, err := Open(ctx, t.TempDir()+"/gk.db", Options{Clock: clock})
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	must := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	must(s.Update(ctx, func(q *Queries) error {
		must(q.InsertMember(ctx, mkMember("m1", "admin")))
		return q.InsertMember(ctx, mkMember("m2", "member"))
	}))
	exp := now.Add(120 * time.Second).Unix()
	ch := func(b byte) []byte { return []byte{b, 1, 2, 3} }
	consume := func(purpose string, c []byte, member string) bool {
		var ok bool
		must(s.Update(ctx, func(q *Queries) error {
			var err error
			ok, err = q.ConsumeAuthChallenge(ctx, purpose, c, member)
			return err
		}))
		return ok
	}
	must(s.Update(ctx, func(q *Queries) error {
		return q.InsertAuthChallenge(ctx, ChallengeEnroll, ch(1), "m1", exp)
	}))
	// 用途違い・別メンバーでは消費できない(消費もされない)
	if consume(ChallengeRecover, ch(1), "m1") || consume(ChallengeEnroll, ch(1), "m2") {
		t.Fatal("用途違い / 別メンバーで消費できた")
	}
	// 使い捨て
	if !consume(ChallengeEnroll, ch(1), "m1") {
		t.Fatal("有効なチャレンジを消費できない")
	}
	if consume(ChallengeEnroll, ch(1), "m1") {
		t.Fatal("再利用できた")
	}
	// 期限(expires_at <= now は期限切れ)
	must(s.Update(ctx, func(q *Queries) error { return q.InsertAuthChallenge(ctx, ChallengeRecover, ch(2), "m1", exp) }))
	now = time.Unix(exp, 0)
	if consume(ChallengeRecover, ch(2), "m1") {
		t.Fatal("期限切れを消費できた")
	}
	// 期限切れは次の挿入と purge で消える
	var n int64
	must(s.Update(ctx, func(q *Queries) error { var err error; n, err = q.PurgeAuthChallenges(ctx); return err }))
	if n != 1 {
		t.Fatalf("purge 件数 %d", n)
	}
	// メンバー・用途ごとの上限
	exp = now.Add(120 * time.Second).Unix()
	for i := 0; i < MaxChallengesPerMember+3; i++ {
		i := i
		must(s.Update(ctx, func(q *Queries) error {
			return q.InsertAuthChallenge(ctx, ChallengeEnroll, ch(byte(10+i)), "m1", exp+int64(i))
		}))
	}
	if c, _ := s.R.CountAuthChallenges(ctx, ChallengeEnroll, "m1"); c != MaxChallengesPerMember {
		t.Fatalf("保持数 %d", c)
	}
	if !consume(ChallengeEnroll, ch(10+MaxChallengesPerMember+2), "m1") {
		t.Fatal("新しいチャレンジが残っていない")
	}
	if consume(ChallengeEnroll, ch(10), "m1") {
		t.Fatal("古いチャレンジが残っている")
	}
}

func TestUpdateCredentialsAndRecovery(t *testing.T) {
	s, _ := openTemp(t)
	ctx := context.Background()
	must := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	adm := mkMember("a", "admin")
	adm.AdminSignWrap = []byte{9}
	must(s.Update(ctx, func(q *Queries) error { return q.InsertMember(ctx, adm) }))
	must(s.Update(ctx, func(q *Queries) error {
		must(q.UpdateCredentials(ctx, "a", []byte{1, 1}, `{"alg":"argon2id13"}`, []byte{2, 2}, []byte{3, 3}, nil)) // admin_sign_wrap は変えない
		return q.UpdateRecovery(ctx, "a", []byte{7, 7}, []byte{8, 8})
	}))
	m, _ := s.R.GetMember(ctx, "a")
	if string(m.KDFSalt) != "\x01\x01" || m.KDFParams != `{"alg":"argon2id13"}` || string(m.AccountAuthPK) != "\x02\x02" || string(m.EWrapPersonalSK) != "\x03\x03" ||
		string(m.AdminSignWrap) != "\x09" || string(m.RecoveryWrap) != "\x07\x07" || string(m.RecoveryAuthPK) != "\x08\x08" {
		t.Fatalf("%+v", m)
	}
	must(s.Update(ctx, func(q *Queries) error {
		return q.UpdateCredentials(ctx, "a", []byte{1}, "{}", []byte{2}, []byte{3}, []byte{5})
	}))
	m, _ = s.R.GetMember(ctx, "a")
	if string(m.AdminSignWrap) != "\x05" {
		t.Fatalf("admin_sign_wrap %v", m.AdminSignWrap)
	}
	if err := s.Update(ctx, func(q *Queries) error { return q.UpdateRecovery(ctx, "none", []byte{1}, []byte{2}) }); err == nil {
		t.Fatal("存在しないメンバーで成功した")
	}
}

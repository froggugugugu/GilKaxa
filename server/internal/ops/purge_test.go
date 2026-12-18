package ops

import (
	"context"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"

	"gilkaxa/server/internal/store"
)

type purgeClock struct{ now atomic.Int64 }

func (c *purgeClock) Now() time.Time { return time.Unix(c.now.Load(), 0) }

func TestRunPurge(t *testing.T) {
	ctx := context.Background()
	clk := &purgeClock{}
	const now = int64(1_800_000_000)
	day := int64(24 * 3600)
	clk.now.Store(now - 100*day) // 古い ops_event を作るために過去から始める
	st, err := store.Open(ctx, filepath.Join(t.TempDir(), "p.db"), store.Options{Clock: clk})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { st.Close() })

	if err := st.Update(ctx, func(q *store.Queries) error {
		if err := q.InsertMember(ctx, store.Member{ID: "m1", DisplayName: "m1", Role: "member", PersonalPK: []byte{1}, AccountAuthPK: []byte{2},
			KDFSalt: []byte{3}, RecoveryWrap: []byte{5}, RecoveryAuthPK: []byte{6}, KDFParams: "{}", EWrapPersonalSK: []byte{4}, CreatedAt: 1, Status: "active"}); err != nil {
			return err
		}
		if _, err := q.InsertVault(ctx, store.Vault{ID: "v1", Kind: "personal", MetaBlob: []byte{9}, CreatedAt: 1}); err != nil {
			return err
		}
		for v := int64(1); v <= 4; v++ { // 31 日前の 4 版: 現行 4 と直前 3 だけ残る
			if _, err := q.AppendItemVersion(ctx, store.ItemVersion{VaultID: "v1", ItemID: "i1", Version: v, Blob: []byte{1}, AuthorMember: "m1", CreatedAt: now - 31*day}); err != nil {
				return err
			}
		}
		for v := int64(1); v <= 3; v++ { // 29 日前: 消えない
			if _, err := q.AppendItemVersion(ctx, store.ItemVersion{VaultID: "v1", ItemID: "i2", Version: v, Blob: []byte{1}, AuthorMember: "m1", CreatedAt: now - 29*day}); err != nil {
				return err
			}
		}
		if err := q.ConsumeNonce(ctx, "d1", "old", now-601); err != nil {
			return err
		}
		if err := q.ConsumeNonce(ctx, "d1", "edge", now-600); err != nil { // ちょうど 600 秒前は残す(< のみ削除)
			return err
		}
		if err := q.ConsumeNonce(ctx, "d1", "new", now-599); err != nil {
			return err
		}
		return q.InsertOpsEvent(ctx, "selfcheck", "") // ts = now - 100 日 → 削除
	}); err != nil {
		t.Fatal(err)
	}
	clk.now.Store(now - 10*day)
	if err := st.Update(ctx, func(q *store.Queries) error { return q.InsertOpsEvent(ctx, "selfcheck", "") }); err != nil { // 10 日前 → 残る
		t.Fatal(err)
	}
	clk.now.Store(now)

	res, err := RunPurge(ctx, st, clk, PurgeConfig{})
	if err != nil {
		t.Fatal(err)
	}
	if res != (PurgeResult{ItemVersions: 2, Nonces: 1, OpsEvents: 1}) {
		t.Fatalf("結果 = %+v", res)
	}
	vs, _ := st.R.ListItemVersions(ctx, "v1", "i1")
	if len(vs) != 2 || vs[0].Version != 3 || vs[1].Version != 4 {
		t.Fatalf("i1 の版 = %+v", vs)
	}
	if vs, _ = st.R.ListItemVersions(ctx, "v1", "i2"); len(vs) != 3 {
		t.Fatalf("i2 の版 = %d", len(vs))
	}
	if evs, _ := st.R.ListOpsEvents(ctx, 0, 10); len(evs) != 1 {
		t.Fatalf("ops_event = %d", len(evs))
	}
	// 2 回目は何も消さない
	res, err = RunPurge(ctx, st, clk, PurgeConfig{})
	if err != nil || res != (PurgeResult{}) {
		t.Fatalf("2 回目 = %+v, %v", res, err)
	}
	// 保持期間の設定が効く(履歴 0 日相当の下限は既定値に戻るので、短い正の値で確かめる)
	res, err = RunPurge(ctx, st, clk, PurgeConfig{HistoryRetention: 28 * 24 * time.Hour})
	if err != nil || res.ItemVersions != 1 { // i2 の v1(29 日前)が対象
		t.Fatalf("短い保持期間 = %+v, %v", res, err)
	}
}

// T136(FR-029): 保持期間(設定値)を過ぎた ops_event は消える。ただし「最後のバックアップ」と「直近の復旧」の最新の 1 件ずつは、
// 管理者への表示(/v1/admin/status)のために古くても残す。
func TestRunPurgeOpsEventRetention(t *testing.T) {
	ctx := context.Background()
	clk := &purgeClock{}
	const now = int64(1_800_000_000)
	day := int64(24 * 3600)
	st, err := store.Open(ctx, filepath.Join(t.TempDir(), "p.db"), store.Options{Clock: clk})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { st.Close() })
	insert := func(daysAgo int64, kind, detail string) {
		t.Helper()
		clk.now.Store(now - daysAgo*day)
		if err := st.Update(ctx, func(q *store.Queries) error { return q.InsertOpsEvent(ctx, kind, detail) }); err != nil {
			t.Fatal(err)
		}
	}
	insert(40, "backup", "ok")                     // 古い成功(より新しい結果があるので消える)
	insert(35, "backup_failed", "encrypt")         // バックアップの最新の結果 → 残る
	insert(34, "member_recovered", "member_id=a device_id=b") // 古い復旧 → 消える
	insert(33, "member_recovered", "member_id=c device_id=d") // 直近の復旧 → 残る
	insert(32, "device_revoked", "")               // 接続の記録 → 消える
	insert(31, "self_check_failed", "disk")        // → 消える
	insert(29, "device_enrolled", "member_id=a device_id=b") // 期間内 → 残る
	clk.now.Store(now)

	res, err := RunPurge(ctx, st, clk, PurgeConfig{OpsEventRetention: 30 * 24 * time.Hour})
	if err != nil {
		t.Fatal(err)
	}
	if res.OpsEvents != 4 {
		t.Fatalf("消えた ops_event = %d(4 のはず)", res.OpsEvents)
	}
	evs, err := st.R.ListOpsEvents(ctx, 0, 10)
	if err != nil {
		t.Fatal(err)
	}
	var got []string
	for _, e := range evs {
		got = append(got, e.Kind+":"+e.Detail)
	}
	want := []string{"device_enrolled:member_id=a device_id=b", "member_recovered:member_id=c device_id=d", "backup_failed:encrypt"}
	if len(got) != len(want) {
		t.Fatalf("残った ops_event = %v", got)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("残った ops_event = %v(want %v)", got, want)
		}
	}
	// 既定(90 日)なら、同じデータでも何も消えない
	if res, err = RunPurge(ctx, st, clk, PurgeConfig{}); err != nil || res.OpsEvents != 0 {
		t.Fatalf("既定の保持期間 = %+v, %v", res, err)
	}
	// 新しい結果が入れば、残していた古い 1 件は次の削除で消える
	insert(0, "backup", "ok")
	if res, err = RunPurge(ctx, st, clk, PurgeConfig{OpsEventRetention: 30 * 24 * time.Hour}); err != nil || res.OpsEvents != 1 {
		t.Fatalf("入れ替わり = %+v, %v", res, err)
	}
}

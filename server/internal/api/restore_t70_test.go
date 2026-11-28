package api

import (
	"context"
	"encoding/json"
	"net/http/httptest"
	"testing"

	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

const (
	t70Server  = "ssssssssssssssssssssssssssssssss" // t17New の EnsureMeta と同じ
	t70Restore = "rrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrr"
)

func t70Mark(t *testing.T, st *store.Store, newID string, head, at int64) {
	t.Helper()
	ctx := context.Background()
	if err := st.Update(ctx, func(q *store.Queries) error { return q.MarkRestored(ctx, newID, head, at) }); err != nil {
		t.Fatal(err)
	}
}

func t70JSON(t *testing.T, rec *httptest.ResponseRecorder) map[string]any {
	t.Helper()
	if rec.Code != 200 {
		t.Fatalf("status %d %s", rec.Code, rec.Body.String())
	}
	var m map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &m); err != nil {
		t.Fatal(err)
	}
	return m
}

// 契約: hello は restore_epoch / restore_id / restore_declared を返す。復元後は新しい値。T71 前は declared = false。
func TestT70HelloRestoreFields(t *testing.T) {
	e := t17New(t)
	h := NewRouter(Deps{Proto: 1, MinProto: 1, ServerID: t70Server, ServerVersion: "t", Restore: service.NewRestoreService(e.st)})
	got := t70JSON(t, do(h, "GET", "/v1/hello", nil, ""))
	if got["restore_epoch"] != 0.0 || got["restore_id"] != t70Restore || got["restore_declared"] != false {
		t.Fatalf("復元前: %v", got)
	}
	t70Mark(t, e.st, "11111111111111111111111111111111", 7, 100) // 稼働中の mark-restored も次の応答に反映される
	got = t70JSON(t, do(h, "GET", "/v1/hello", nil, ""))
	if got["restore_epoch"] != 1.0 || got["restore_id"] != "11111111111111111111111111111111" || got["restore_declared"] != false || len(got) != 7 {
		t.Fatalf("復元後: %v", got)
	}
}

func TestT70SyncRestoreFields(t *testing.T) {
	e := t17New(t)
	got := t70JSON(t, e.do("editor", "GET", "/v1/sync", ""))
	if got["restore_epoch"] != 0.0 || got["restore_id"] != t70Restore || got["restore_declared"] != false {
		t.Fatalf("復元前: %v", got)
	}
	t70Mark(t, e.st, "22222222222222222222222222222222", 3, 100)
	got = t70JSON(t, e.do("editor", "GET", "/v1/sync?since=0", ""))
	if got["restore_epoch"] != 1.0 || got["restore_id"] != "22222222222222222222222222222222" || got["restore_declared"] != false {
		t.Fatalf("復元後: %v", got)
	}
}

func TestT70AdminStatusRestore(t *testing.T) {
	e := t18New(t)
	got := t70JSON(t, e.do("admin1", "GET", "/v1/admin/status", ""))
	r, _ := got["restore"].(map[string]any)
	if len(r) != 6 || r["restore_epoch"] != 0.0 || r["restore_id"] != t70Restore || r["declared"] != false {
		t.Fatalf("復元前: %v", got["restore"])
	}
	for _, k := range []string{"base_restore_id", "head_seq", "restored_at"} {
		if v, ok := r[k]; !ok || v != nil {
			t.Fatalf("%s は null のはず: %v", k, r)
		}
	}
	t70Mark(t, e.st, "33333333333333333333333333333333", 42, 1_800_000_000)
	got = t70JSON(t, e.do("admin1", "GET", "/v1/admin/status", ""))
	r, _ = got["restore"].(map[string]any)
	if r["restore_epoch"] != 1.0 || r["restore_id"] != "33333333333333333333333333333333" || r["base_restore_id"] != t70Restore ||
		r["head_seq"] != 42.0 || r["restored_at"] != 1.8e9 || r["declared"] != false {
		t.Fatalf("復元後: %v", r)
	}
}

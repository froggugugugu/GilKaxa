package api

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"testing"
	"time"

	"gilkaxa/server/internal/ops"
	"gilkaxa/server/internal/store"
)

// fresh context のレビュー(仕様照合・バグ探し)の指摘に対するテスト。

// B2: サーバーの復元で、断片がすでに渡っていた(collected)要求の本人の設定と断片は消える(同じ RS で次の要求を狙わせない)。
// まだ渡っていない(waiting)要求の本人の設定は残る。
func TestReviewRestoreDropsConfigOfCollectedRequest(t *testing.T) {
	ctx := context.Background()
	e := frNew(t)
	e.setup()
	e.clock.advance(frWait)
	t121Want(t, e.anon(frCollectPath(frRequest), ""), 200, "", "受け取り")
	t121Want(t, e.do("other", "PUT", "/v1/recovery/config", e.configBody(1, frApprover, 72)), 200, "", "ほかの人の設定")
	t121Want(t, e.do("approver", "POST", "/v1/recovery/requests", e.startBody(frRequest2, frOther)), 201, "", "ほかの人への要求(待機中)")
	if err := e.st.Update(ctx, func(q *store.Queries) error {
		return q.MarkRestored(ctx, "nnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnn", 0, e.clock.Now().Unix())
	}); err != nil {
		t.Fatal(err)
	}
	for _, id := range []string{frRequest, frRequest2} {
		if r, err := e.st.R.GetRecoveryRequest(ctx, id); err != nil || r.State != store.RecoveryExpired {
			t.Fatalf("復元後の要求 %s = %s %v", id, r.State, err)
		}
	}
	if _, err := e.st.R.GetRecoveryConfig(ctx, frPrincipal); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("受け取り済みの本人の設定が残っている: %v", err)
	}
	if _, err := e.st.R.GetRecoveryShare(ctx, frPrincipal, frApprover); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("受け取り済みの本人の断片が残っている: %v", err)
	}
	if _, err := e.st.R.GetRecoveryConfig(ctx, frOther); err != nil {
		t.Fatalf("待機中だった人の設定まで消えた: %v", err)
	}
	if _, err := e.st.R.GetRecoveryShare(ctx, frOther, frApprover); err != nil {
		t.Fatalf("待機中だった人の断片まで消えた: %v", err)
	}
	// 同じ承認者は、本人が設定し直すまで始められない
	t121Want(t, e.do("approver", "POST", "/v1/recovery/requests", e.startBody("dddddddd-0000-4000-8000-0000000000a9", frPrincipal)), 403, "not_approver", "復元後のやり直し")
}

// B3: 規約バージョン 1 の端末には共有の保管庫を見せない。「見るだけ」の人の書き込みも、役割(viewer_cannot_write)ではなく not_member。
func TestReviewProto1ViewerWriteToSharedVaultIsNotMember(t *testing.T) {
	e := t121New(t)
	item := t17Path(t17Vault, t17ItemID(9))
	body := `{"base_version":0,"blob":"QUJD"}`
	t121Want(t, e.doProto("viewer", "PUT", item, body, 1), 403, "not_member", "版 1 の見るだけの人の PUT")
	t121Want(t, e.doProto("viewer", "DELETE", item+"?base_version=1", "", 1), 403, "not_member", "版 1 の見るだけの人の DELETE")
	// 版 2 の端末には、役割の理由で断る(陽性対照)
	t121Want(t, e.doProto("viewer", "PUT", item, `{"base_version":0,"blob":"QUJD","key_generation":1}`, 2), 403, "viewer_cannot_write", "版 2 の見るだけの人の PUT")
}

// B6: 設定と要求の開始は、本人と承認者が名簿に active で載っているときだけ受ける(載っていなければ 48 時間後に端末で必ず失敗する)。
func TestReviewFamilyRecoveryRequiresRoster(t *testing.T) {
	ctx := context.Background()
	putRoster := func(e *frEnv, version int64, ids ...string) {
		t.Helper()
		ms := ""
		for i, id := range ids {
			if i > 0 {
				ms += ","
			}
			ms += fmt.Sprintf(`{"member_id":%q,"personal_pk":"AQ==","display_name":"家族","status":"active"}`, id)
		}
		if err := e.st.Update(ctx, func(q *store.Queries) error {
			return q.PutRoster(ctx, store.Roster{Version: version, Members: "[" + ms + "]", Sig: bytes.Repeat([]byte{7}, 64), PostedByDevice: e.actors["admin"].device})
		}); err != nil {
			t.Fatal(err)
		}
	}
	t.Run("設定: 承認者が名簿に居ない", func(t *testing.T) {
		e := frNew(t)
		putRoster(e, 2, frAdmin, frPrincipal, frOther)
		t121Want(t, e.do("principal", "PUT", "/v1/recovery/config", e.configBody(1, frApprover, 72)), 409, "not_in_roster", "設定")
		if _, err := e.st.R.GetRecoveryConfig(ctx, frPrincipal); !errors.Is(err, store.ErrNotFound) {
			t.Fatalf("断った設定が保存された: %v", err)
		}
		putRoster(e, 3, frAdmin, frPrincipal, frApprover, frOther)
		t121Want(t, e.do("principal", "PUT", "/v1/recovery/config", e.configBody(1, frApprover, 72)), 200, "", "名簿に載った後の設定")
	})
	t.Run("設定: 本人が名簿に居ない", func(t *testing.T) {
		e := frNew(t)
		putRoster(e, 2, frAdmin, frApprover, frOther)
		t121Want(t, e.do("principal", "PUT", "/v1/recovery/config", e.configBody(1, frApprover, 72)), 409, "not_in_roster", "設定")
	})
	t.Run("要求の開始: 名簿から外れた", func(t *testing.T) {
		e := frNew(t)
		t121Want(t, e.do("principal", "PUT", "/v1/recovery/config", e.configBody(1, frApprover, 72)), 200, "", "設定")
		putRoster(e, 2, frAdmin, frApprover, frOther)
		t121Want(t, e.do("approver", "POST", "/v1/recovery/requests", e.startBody(frRequest, frPrincipal)), 409, "not_in_roster", "要求の開始")
		if _, err := e.st.R.GetRecoveryRequest(ctx, frRequest); !errors.Is(err, store.ErrNotFound) {
			t.Fatalf("断った要求が保存された: %v", err)
		}
		// 承認者でない人には、名簿の状態を教えない(権限が先)
		t121Want(t, e.do("other", "POST", "/v1/recovery/requests", e.startBody(frRequest, frPrincipal)), 403, "not_approver", "承認者でない人")
	})
}

// B8: 取り消した後は、同期と管理状態に取り消した時刻が出る。復旧された時刻は、要求の行が保持期間で消えても残る。
func TestReviewFamilyRecoveredMarksSurviveUndoAndPurge(t *testing.T) {
	ctx := context.Background()
	e := frNew(t)
	doneAt := frComplete(t, e)
	type marks struct {
		RecoveredAt *int64 `json:"family_recovered_at"`
		UndoneAt    *int64 `json:"family_recovery_undone_at"`
	}
	sync := func(actor string) marks {
		t.Helper()
		var m marks
		rec := e.do(actor, "GET", "/v1/sync?since=0", "")
		t121Want(t, rec, 200, "", "同期")
		if !bytes.Contains(rec.Body.Bytes(), []byte(`"family_recovery_undone_at"`)) {
			t.Fatalf("同期に family_recovery_undone_at の項目が無い: %s", rec.Body.String())
		}
		t17Decode(t, rec, &m)
		return m
	}
	adminStatus := func() (ts int64, undone *int64) {
		t.Helper()
		var as struct {
			Last *struct {
				TS       int64  `json:"ts"`
				UndoneAt *int64 `json:"undone_at"`
			} `json:"last_family_recovery"`
		}
		t17Decode(t, e.do("admin", "GET", "/v1/admin/status", ""), &as)
		if as.Last == nil {
			t.Fatal("last_family_recovery が無い")
		}
		return as.Last.TS, as.Last.UndoneAt
	}
	if m := sync("principal"); m.RecoveredAt == nil || *m.RecoveredAt != doneAt || m.UndoneAt != nil {
		t.Fatalf("完了の直後 = %+v", m)
	}
	if ts, undone := adminStatus(); ts != doneAt || undone != nil {
		t.Fatalf("完了の直後の管理状態 = %d %v", ts, undone)
	}
	e.clock.advance(time.Hour)
	t121Want(t, e.do("principal", "POST", "/v1/recovery/undo", e.undoBody("principal", frRequest, e.acct["principal"])), 200, "", "取り消し")
	undoneAt := e.clock.now.Load()
	if m := sync("principal"); m.RecoveredAt == nil || *m.RecoveredAt != doneAt || m.UndoneAt == nil || *m.UndoneAt != undoneAt {
		t.Fatalf("取り消しの後 = %+v", m)
	}
	if m := sync("other"); m.RecoveredAt != nil || m.UndoneAt != nil {
		t.Fatalf("ほかの人の同期に出ている: %+v", m)
	}
	if ts, undone := adminStatus(); ts != doneAt || undone == nil || *undone != undoneAt {
		t.Fatalf("取り消しの後の管理状態 = %d %v", ts, undone)
	}
	// 要求の行は保持期間(90 日)で消える。本人への知らせは残る
	e.clock.advance(100 * 24 * time.Hour)
	if _, err := ops.RunPurge(ctx, e.st, e.clock, ops.PurgeConfig{}); err != nil {
		t.Fatal(err)
	}
	if _, err := e.st.R.GetRecoveryRequest(ctx, frRequest); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("前提: 要求の行が消えていない: %v", err)
	}
	if m := sync("principal"); m.RecoveredAt == nil || *m.RecoveredAt != doneAt || m.UndoneAt == nil || *m.UndoneAt != undoneAt {
		t.Fatalf("要求の行が消えた後 = %+v", m)
	}
}

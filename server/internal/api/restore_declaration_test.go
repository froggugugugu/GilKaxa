package api

import (
	"context"
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"strings"
	"testing"
	"time"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

const (
	t71Base = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
	t71New  = "11111111111111111111111111111111"
)

var t71Sig = base64.StdEncoding.EncodeToString(make([]byte, 64))

// t71New は管理者と一般メンバーを持つ環境(宣言のモジュールと hello / sync / status を配線)。
func t71Env(t *testing.T) *t17Env {
	e := t18New(t)
	clock := store.ClockFunc(func() time.Time { return time.Unix(t17Now, 0) })
	a := auth.New(auth.Config{Store: e.st, Clock: clock, RateLimit: 1_000_000})
	ds := service.NewDeviceService(e.st)
	e.h = NewRouter(Deps{Proto: 1, MinProto: 1, ServerID: t70Server, ServerVersion: "t", Restore: service.NewRestoreService(e.st)},
		ItemsModule(service.NewItemService(e.st), a, nil), SyncModule(service.NewSyncService(e.st), a, nil),
		AdminStatusModule(ds, a), RestoreDeclarationModule(service.NewRestoreDeclarationService(e.st), a))
	return e
}

func t71Body(server, restore, base string, head, at int64, sig string) string {
	return fmt.Sprintf(`{"server_id":%q,"restore_id":%q,"base_restore_id":%q,"head_seq":%d,"declared_at":%d,"sig":%q}`, server, restore, base, head, at, sig)
}

func t71Code(t *testing.T, body string) string {
	t.Helper()
	var m struct{ Error struct{ Code string } }
	if err := json.Unmarshal([]byte(body), &m); err != nil {
		t.Fatalf("%s", body)
	}
	return m.Error.Code
}

func TestT71PostAndGet(t *testing.T) {
	e := t71Env(t)
	const path = "/v1/admin/restore-declaration"
	good := t71Body(t70Server, t71New, t70Restore, 7, 500, t71Sig)

	// 未復元: GET は 404、POST は 409 not_restored(形式が正しければ)
	if rec := e.do("editor", "GET", "/v1/restore-declaration", ""); rec.Code != 404 || t71Code(t, rec.Body.String()) != "not_found" {
		t.Fatalf("未復元の GET: %d %s", rec.Code, rec.Body)
	}
	if rec := e.do("admin1", "POST", path, good); rec.Code != 409 || t71Code(t, rec.Body.String()) != "not_restored" {
		t.Fatalf("未復元の POST: %d %s", rec.Code, rec.Body)
	}

	t70Mark(t, e.st, t71New, 7, 100)
	// 管理者以外は 403 not_admin
	if rec := e.do("editor", "POST", path, good); rec.Code != 403 || t71Code(t, rec.Body.String()) != "not_admin" {
		t.Fatalf("一般メンバー: %d %s", rec.Code, rec.Body)
	}
	// 不一致は 409 restore_mismatch で保存されない
	for name, b := range map[string]string{
		"server_id":       t71Body(strings.Repeat("a", 32), t71New, t70Restore, 7, 500, t71Sig),
		"restore_id":      t71Body(t70Server, strings.Repeat("2", 32), t70Restore, 7, 500, t71Sig),
		"base_restore_id": t71Body(t70Server, t71New, t71Base, 7, 500, t71Sig),
		"head_seq":        t71Body(t70Server, t71New, t70Restore, 8, 500, t71Sig),
	} {
		if rec := e.do("admin1", "POST", path, b); rec.Code != 409 || t71Code(t, rec.Body.String()) != "restore_mismatch" {
			t.Fatalf("%s の不一致: %d %s", name, rec.Code, rec.Body)
		}
	}
	if rec := e.do("editor", "GET", "/v1/restore-declaration", ""); rec.Code != 404 {
		t.Fatalf("不一致は保存されない: %d", rec.Code)
	}
	// 形式の誤りは 400
	for name, b := range map[string]string{
		"空":          ``,
		"大文字の ID":    t71Body(t70Server, strings.Repeat("A", 32), t70Restore, 7, 500, t71Sig),
		"短い署名":       t71Body(t70Server, t71New, t70Restore, 7, 500, base64.StdEncoding.EncodeToString(make([]byte, 63))),
		"Base64 でない": t71Body(t70Server, t71New, t70Restore, 7, 500, strings.Repeat("!", 88)),
		"head 負":     t71Body(t70Server, t71New, t70Restore, -1, 500, t71Sig),
		"head 欠落":    `{"server_id":"` + t70Server + `","restore_id":"` + t71New + `","base_restore_id":"` + t70Restore + `","declared_at":1,"sig":"` + t71Sig + `"}`,
		"後ろにゴミ":      good + `{}`,
		"配列":         `[]`,
	} {
		if rec := e.do("admin1", "POST", path, b); rec.Code != 400 {
			t.Fatalf("%s: %d %s", name, rec.Code, rec.Body)
		}
	}

	// 登録前: declared = false(hello / sync / status)
	if got := t70JSON(t, e.do("editor", "GET", "/v1/sync", "")); got["restore_declared"] != false {
		t.Fatalf("登録前の sync: %v", got)
	}
	// 登録 → 200 で同じ値を返す
	rec := e.do("admin1", "POST", path, good)
	got := t70JSON(t, rec)
	if got["restore_id"] != t71New || got["head_seq"] != 7.0 || got["declared_at"] != 500.0 || got["sig"] != t71Sig || got["server_id"] != t70Server {
		t.Fatalf("POST の応答: %v", got)
	}
	if got := t70JSON(t, e.do("editor", "GET", "/v1/restore-declaration", "")); got["base_restore_id"] != t70Restore || got["sig"] != t71Sig || len(got) != 6 {
		t.Fatalf("GET: %v", got)
	}
	if got := t70JSON(t, e.do("editor", "GET", "/v1/sync", "")); got["restore_declared"] != true {
		t.Fatalf("登録後の sync: %v", got)
	}
	r, _ := t70JSON(t, e.do("admin1", "GET", "/v1/admin/status", ""))["restore"].(map[string]any)
	if r["declared"] != true {
		t.Fatalf("登録後の status: %v", r)
	}
	// 同じ restore_id は置き換え
	good2 := t71Body(t70Server, t71New, t70Restore, 7, 900, t71Sig)
	if rec := e.do("admin1", "POST", path, good2); rec.Code != 200 {
		t.Fatalf("置き換え: %d %s", rec.Code, rec.Body)
	}
	if got := t70JSON(t, e.do("editor", "GET", "/v1/restore-declaration", "")); got["declared_at"] != 900.0 {
		t.Fatalf("置き換え後: %v", got)
	}
	// ops_event には restore_id だけを記録
	evs, err := e.st.R.ListOpsEvents(context.Background(), 0, 10)
	if err != nil {
		t.Fatal(err)
	}
	n := 0
	for _, ev := range evs {
		if ev.Kind == "restore_declared" {
			n++
			if ev.Detail != t71New {
				t.Fatalf("detail: %q", ev.Detail)
			}
		}
	}
	if n != 2 {
		t.Fatalf("restore_declared の件数 %d", n)
	}
	// 再復元後は新しい restore_id に宣言が無い(404、declared = false)
	t70Mark(t, e.st, "22222222222222222222222222222222", 9, 200)
	if rec := e.do("editor", "GET", "/v1/restore-declaration", ""); rec.Code != 404 {
		t.Fatalf("再復元後の GET: %d", rec.Code)
	}
	if got := t70JSON(t, e.do("editor", "GET", "/v1/sync", "")); got["restore_declared"] != false {
		t.Fatalf("再復元後の sync: %v", got)
	}
	// 前の restore_id の宣言は新しい復元には登録できない
	if rec := e.do("admin1", "POST", path, good); rec.Code != 409 {
		t.Fatalf("古い宣言の再利用: %d", rec.Code)
	}
}

// 署名は検証しない(長さだけ)。任意の 64 バイトを受理する。
func TestT71SignatureNotVerified(t *testing.T) {
	e := t71Env(t)
	t70Mark(t, e.st, t71New, 0, 100)
	sig := base64.StdEncoding.EncodeToString(ed25519.NewKeyFromSeed(make([]byte, 32))[:64])
	if rec := e.do("admin1", "POST", "/v1/admin/restore-declaration", t71Body(t70Server, t71New, t70Restore, 0, 0, sig)); rec.Code != 200 {
		t.Fatalf("%d %s", rec.Code, rec.Body)
	}
}

// 本文のファジング: どんな入力でも 5xx にならない。
func FuzzRestoreDeclarationBody(f *testing.F) {
	f.Add([]byte(t71Body(t70Server, t71New, t70Restore, 7, 500, t71Sig)))
	f.Add([]byte(`{"head_seq":9223372036854775808}`))
	f.Add([]byte(`{"head_seq":null,"sig":null}`))
	f.Add([]byte(`[]`))
	f.Add([]byte(""))
	f.Add([]byte("\x00\xff{"))
	f.Fuzz(func(t *testing.T, body []byte) {
		dec, ok := parseRestoreDeclaration(body)
		if ok && (len(dec.Sig) != 64 || dec.HeadSeq < 0 || dec.DeclaredAt < 0 || !isLowerHex32(dec.RestoreID)) {
			t.Fatalf("不正な値を受理: %+v", dec)
		}
	})
}

package api

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

// ---- T17 の結合テスト用の環境(T15 など別のテストと名前が衝突しないよう t17 を付ける) ----

const t17Now = int64(1_796_000_000)

const (
	t17Vault      = "aaaaaaaa-0000-4000-8000-000000000001" // 共有: editor / viewer の 2 人
	t17OtherVault = "aaaaaaaa-0000-4000-8000-000000000002" // 別メンバーの個人保管庫
	t17Editor     = "bbbbbbbb-0000-4000-8000-000000000001"
	t17Viewer     = "bbbbbbbb-0000-4000-8000-000000000002"
	t17Other      = "bbbbbbbb-0000-4000-8000-000000000003"
	t17Pending    = "bbbbbbbb-0000-4000-8000-000000000004"
)

type t17Actor struct {
	member string
	device string
	priv   ed25519.PrivateKey
}

type t17Env struct {
	t      *testing.T
	st     *store.Store
	h      http.Handler
	actors map[string]*t17Actor // editor / viewer / other / pending
}

func t17New(t *testing.T) *t17Env {
	t.Helper()
	ctx := context.Background()
	clock := store.ClockFunc(func() time.Time { return time.Unix(t17Now, 0) })
	st, err := store.Open(ctx, filepath.Join(t.TempDir(), "t17.db"), store.Options{Clock: clock})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { st.Close() })
	if err := st.Update(ctx, func(q *store.Queries) error {
		return q.EnsureMeta(ctx, "ssssssssssssssssssssssssssssssss", "rrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrr", 1)
	}); err != nil {
		t.Fatal(err)
	}
	e := &t17Env{t: t, st: st, actors: map[string]*t17Actor{}}
	for i, a := range []struct{ name, member, status string }{
		{"editor", t17Editor, "active"}, {"viewer", t17Viewer, "active"}, {"other", t17Other, "active"}, {"pending", t17Pending, "pending"},
	} {
		seed := make([]byte, 32)
		seed[0], seed[1] = byte(i+1), 17
		priv := ed25519.NewKeyFromSeed(seed)
		dev := fmt.Sprintf("cccccccc-0000-4000-8000-00000000000%d", i+1)
		e.actors[a.name] = &t17Actor{member: a.member, device: dev, priv: priv}
		if err := st.Update(ctx, func(q *store.Queries) error {
			if err := q.InsertMember(ctx, store.Member{ID: a.member, DisplayName: a.name, Role: "member", PersonalPK: append(bytes.Repeat([]byte{1}, 31), byte(i)), AccountAuthPK: []byte{2, byte(i)},
				KDFSalt: []byte{3}, RecoveryWrap: []byte{5}, RecoveryAuthPK: []byte{6}, KDFParams: "{}", EWrapPersonalSK: []byte{4}, CreatedAt: int64(i + 1), Status: a.status}); err != nil {
				return err
			}
			return q.InsertDevice(ctx, store.Device{ID: dev, MemberID: a.member, SignPK: priv.Public().(ed25519.PublicKey), Name: a.name, Status: "active"})
		}); err != nil {
			t.Fatal(err)
		}
	}
	if err := st.Update(ctx, func(q *store.Queries) error {
		for _, v := range []string{t17Vault, t17OtherVault} {
			if _, err := q.InsertVault(ctx, store.Vault{ID: v, Kind: "shared", MetaBlob: []byte{9}, CreatedAt: 1}); err != nil {
				return err
			}
		}
		for _, m := range []store.Membership{
			{VaultID: t17Vault, MemberID: t17Editor, Role: "editor", KeyGeneration: 1},
			{VaultID: t17Vault, MemberID: t17Viewer, Role: "viewer", KeyGeneration: 1},
			{VaultID: t17Vault, MemberID: t17Pending, Role: "editor", KeyGeneration: 1},
			{VaultID: t17OtherVault, MemberID: t17Other, Role: "editor", KeyGeneration: 1},
		} {
			if _, err := q.UpsertMembership(ctx, m); err != nil {
				return err
			}
		}
		for _, w := range []store.KeyWrap{
			{VaultID: t17Vault, MemberID: t17Editor, KeyGeneration: 1, WrappedVK: []byte("wrap-editor")},
			{VaultID: t17Vault, MemberID: t17Viewer, KeyGeneration: 1, WrappedVK: []byte("wrap-viewer")},
		} {
			if _, err := q.InsertKeyWrap(ctx, w); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	a := auth.New(auth.Config{Store: st, Clock: clock, RateLimit: 1_000_000})
	e.h = NewRouter(Deps{Proto: 2, MinProto: 1},
		ItemsModule(service.NewItemService(st), a, nil), SyncModule(service.NewSyncService(st), a, nil),
		VaultsModule(service.NewVaultService(st, clock), a, nil), RosterModule(service.NewRosterService(st), a))
	return e
}

// do は actor の端末署名つきでリクエストを送る。
func (e *t17Env) do(actor, method, pathAndQuery, body string) *httptest.ResponseRecorder {
	e.t.Helper()
	return e.doProto(actor, method, pathAndQuery, body, 2)
}

// doProto は do を、指定した X-GK-Proto で送る(版 1 の端末には共有の保管庫を見せない。ADR-020 D-8)。
func (e *t17Env) doProto(actor, method, pathAndQuery, body string, proto int64) *httptest.ResponseRecorder {
	e.t.Helper()
	a := e.actors[actor]
	nonce := make([]byte, 16)
	_, _ = rand.Read(nonce)
	nb := base64.StdEncoding.EncodeToString(nonce)
	sig := ed25519.Sign(a.priv, auth.Canonical(method, pathAndQuery, []byte(body), t17Now, nb, proto))
	req := httptest.NewRequest(method, pathAndQuery, strings.NewReader(body))
	req.Header.Set(auth.HeaderDevice, a.device)
	req.Header.Set(auth.HeaderTs, fmt.Sprint(t17Now))
	req.Header.Set(auth.HeaderNonce, nb)
	req.Header.Set(auth.HeaderSig, base64.StdEncoding.EncodeToString(sig))
	req.Header.Set(auth.HeaderProto, fmt.Sprint(proto))
	rec := httptest.NewRecorder()
	e.h.ServeHTTP(rec, req)
	return rec
}

func t17ItemID(n int) string { return fmt.Sprintf("dddddddd-0000-4000-8000-%012d", n) }

func t17Path(vault, item string) string { return "/v1/vaults/" + vault + "/items/" + item }

func (e *t17Env) put(actor, vault, item string, base int64, blob []byte) *httptest.ResponseRecorder {
	body := fmt.Sprintf(`{"base_version":%d,"blob":%q}`, base, base64.StdEncoding.EncodeToString(blob))
	return e.do(actor, "PUT", t17Path(vault, item), body)
}

func (e *t17Env) del(actor, vault, item string, base int64) *httptest.ResponseRecorder {
	return e.do(actor, "DELETE", fmt.Sprintf("%s?base_version=%d", t17Path(vault, item), base), "")
}

func (e *t17Env) maxSeq() int64 {
	n, err := e.st.R.MaxSeq(context.Background())
	if err != nil {
		e.t.Fatal(err)
	}
	return n
}

func t17Decode(t *testing.T, rec *httptest.ResponseRecorder, v any) {
	t.Helper()
	if ct := rec.Header().Get("Content-Type"); ct != "application/json" {
		t.Fatalf("Content-Type = %q (status %d)", ct, rec.Code)
	}
	if err := json.Unmarshal(rec.Body.Bytes(), v); err != nil {
		t.Fatalf("JSON でない: %v: %s", err, rec.Body.String())
	}
}

func t17Code(t *testing.T, rec *httptest.ResponseRecorder) string {
	t.Helper()
	var b struct {
		Error struct{ Code string } `json:"error"`
	}
	t17Decode(t, rec, &b)
	return b.Error.Code
}

// ---- protocol/vectors/version_sequence.json の全シナリオ(Kotlin の VersionLedger と同じ期待値) ----

type t17VItem struct {
	Version int64  `json:"version"`
	Seq     int64  `json:"seq"`
	BlobHex string `json:"blob_hex"`
	Deleted bool   `json:"deleted"`
}

func TestT17VersionSequenceVectors(t *testing.T) {
	raw, err := os.ReadFile("../../../protocol/vectors/version_sequence.json")
	if err != nil {
		t.Fatal(err)
	}
	var f struct {
		Vectors []struct {
			ID    string `json:"id"`
			Input struct {
				Steps []struct {
					Op          string `json:"op"`
					ActorRole   string `json:"actor_role"`
					Item        string `json:"item"`
					BaseVersion int64  `json:"base_version"`
					BlobHex     string `json:"blob_hex"`
					Expected    struct {
						Status    int       `json:"status"`
						Version   int64     `json:"version"`
						Seq       int64     `json:"seq"`
						ErrorCode string    `json:"error_code"`
						Latest    *t17VItem `json:"latest"`
					} `json:"expected"`
				} `json:"steps"`
			} `json:"input"`
			Expected struct {
				FinalSeq  int64                 `json:"final_seq"`
				Histories map[string][]t17VItem `json:"histories"`
			} `json:"expected"`
		} `json:"vectors"`
	}
	if err := json.Unmarshal(raw, &f); err != nil {
		t.Fatal(err)
	}
	if len(f.Vectors) != 5 {
		t.Fatalf("ベクタ数 = %d(想定 5。増えたらこのテストの確認も更新する)", len(f.Vectors))
	}
	itemIDs := map[string]string{}
	itemID := func(name string) string {
		if id, ok := itemIDs[name]; ok {
			return id
		}
		id := t17ItemID(len(itemIDs) + 1)
		itemIDs[name] = id
		return id
	}
	for _, v := range f.Vectors {
		t.Run(v.ID, func(t *testing.T) {
			e := t17New(t)
			itemIDs = map[string]string{}
			base := e.maxSeq() // 保管庫・メンバーシップ・鍵の包みで消費済みの seq。ベクタの seq はここからの相対値
			for i, s := range v.Input.Steps {
				blob, _ := hex.DecodeString(s.BlobHex)
				var rec *httptest.ResponseRecorder
				switch s.Op {
				case "put":
					rec = e.put(s.ActorRole, t17Vault, itemID(s.Item), s.BaseVersion, blob)
				case "delete":
					rec = e.del(s.ActorRole, t17Vault, itemID(s.Item), s.BaseVersion)
				default:
					t.Fatalf("未知の op %q", s.Op)
				}
				x := s.Expected
				if rec.Code != x.Status {
					t.Fatalf("step %d (%s %s): status %d, want %d: %s", i, s.Op, s.Item, rec.Code, x.Status, rec.Body.String())
				}
				if x.Status == 200 {
					var got putItemResponse
					t17Decode(t, rec, &got)
					if got.Version != x.Version || got.Seq != base+x.Seq || got.CreatedAt != t17Now {
						t.Fatalf("step %d: %+v, want version %d seq %d", i, got, x.Version, base+x.Seq)
					}
					continue
				}
				if code := t17Code(t, rec); code != x.ErrorCode {
					t.Fatalf("step %d: error.code %q, want %q", i, code, x.ErrorCode)
				}
				if x.Latest != nil {
					var got itemConflictResponse
					t17Decode(t, rec, &got)
					l := got.Latest
					bl, err := base64.StdEncoding.DecodeString(l.Blob)
					if err != nil || l.Version != x.Latest.Version || l.Seq != base+x.Latest.Seq ||
						hex.EncodeToString(bl) != x.Latest.BlobHex || l.Deleted != x.Latest.Deleted ||
						l.VaultID != t17Vault || l.ItemID != itemID(s.Item) || l.AuthorMember != t17Editor {
						t.Fatalf("step %d: latest = %+v, want %+v", i, l, *x.Latest)
					}
				}
			}
			if got := e.maxSeq(); got != base+v.Expected.FinalSeq {
				t.Fatalf("final seq = %d, want %d", got, base+v.Expected.FinalSeq)
			}
			for name, want := range v.Expected.Histories {
				rec := e.do("editor", "GET", t17Path(t17Vault, itemID(name))+"/versions", "")
				if rec.Code != 200 {
					t.Fatalf("versions %s: %d", name, rec.Code)
				}
				var got itemVersionListResponse
				t17Decode(t, rec, &got)
				if len(got.Versions) != len(want) {
					t.Fatalf("%s: %d 版, want %d", name, len(got.Versions), len(want))
				}
				for i, w := range want {
					g := got.Versions[i]
					bl, _ := base64.StdEncoding.DecodeString(g.Blob)
					if g.Version != w.Version || g.Seq != base+w.Seq || hex.EncodeToString(bl) != w.BlobHex || g.Deleted != w.Deleted {
						t.Errorf("%s[%d] = %+v, want %+v", name, i, g, w)
					}
				}
			}
		})
	}
}

// ---- 競合・権限・入力検査(テーブル駆動) ----

func TestT17ItemRequestTable(t *testing.T) {
	i1, i2, ghost := t17ItemID(1), t17ItemID(2), t17ItemID(99)
	blob := base64.StdEncoding.EncodeToString([]byte("0123456789012345678901234567890123456789"))
	okBody := `{"base_version":0,"blob":"` + blob + `"}`
	type req struct {
		actor, method, path, body string
		status                    int
		code                      string
	}
	pre := func(e *t17Env) { // i1 を v1 → v2 → tombstone(v3)、i2 を v1 にする
		e.put("editor", t17Vault, i1, 0, []byte("a"))
		e.put("editor", t17Vault, i1, 1, []byte("b"))
		e.del("editor", t17Vault, i1, 2)
		e.put("editor", t17Vault, i2, 0, []byte("c"))
	}
	cases := []struct {
		name string
		req  req
	}{
		{"新規作成", req{"editor", "PUT", t17Path(t17Vault, t17ItemID(3)), okBody, 200, ""}},
		{"新規なのに既存(base 0)は 409", req{"editor", "PUT", t17Path(t17Vault, i2), okBody, 409, "version_conflict"}},
		{"古い base は 409", req{"editor", "PUT", t17Path(t17Vault, i2), `{"base_version":0,"blob":"` + blob + `"}`, 409, "version_conflict"}},
		{"未来の base は 409", req{"editor", "PUT", t17Path(t17Vault, i2), `{"base_version":7,"blob":"` + blob + `"}`, 409, "version_conflict"}},
		{"無いアイテムに base>0 は 404", req{"editor", "PUT", t17Path(t17Vault, ghost), `{"base_version":1,"blob":"` + blob + `"}`, 404, "not_found"}},
		{"tombstone への PUT(復元)", req{"editor", "PUT", t17Path(t17Vault, i1), `{"base_version":3,"blob":"` + blob + `"}`, 200, ""}},
		{"viewer の PUT は 403", req{"viewer", "PUT", t17Path(t17Vault, i2), `{"base_version":1,"blob":"` + blob + `"}`, 403, "viewer_cannot_write"}},
		{"viewer の DELETE は 403", req{"viewer", "DELETE", t17Path(t17Vault, i2) + "?base_version=1", "", 403, "viewer_cannot_write"}},
		{"viewer は存在しないアイテムでも 403(権限が先)", req{"viewer", "DELETE", t17Path(t17Vault, ghost) + "?base_version=1", "", 403, "viewer_cannot_write"}},
		{"他の保管庫のメンバーは 403 not_member", req{"other", "PUT", t17Path(t17Vault, i2), `{"base_version":1,"blob":"` + blob + `"}`, 403, "not_member"}},
		{"存在しない保管庫も 403 not_member", req{"editor", "PUT", t17Path("aaaaaaaa-0000-4000-8000-0000000000ff", i2), okBody, 403, "not_member"}},
		{"未承認メンバーの書き込みは 403", req{"pending", "PUT", t17Path(t17Vault, t17ItemID(4)), okBody, 403, "member_not_approved"}},
		{"DELETE 競合は 409", req{"editor", "DELETE", t17Path(t17Vault, i2) + "?base_version=5", "", 409, "version_conflict"}},
		{"DELETE 無いアイテムは 404", req{"editor", "DELETE", t17Path(t17Vault, ghost) + "?base_version=1", "", 404, "not_found"}},
		{"DELETE 済みの再 DELETE は 404", req{"editor", "DELETE", t17Path(t17Vault, i1) + "?base_version=3", "", 404, "not_found"}},
		{"DELETE 成功", req{"editor", "DELETE", t17Path(t17Vault, i2) + "?base_version=1", "", 200, ""}},
		{"DELETE に base_version なし", req{"editor", "DELETE", t17Path(t17Vault, i2), "", 400, "bad_request"}},
		{"DELETE の base_version=0", req{"editor", "DELETE", t17Path(t17Vault, i2) + "?base_version=0", "", 400, "bad_request"}},
		{"DELETE の base_version が非数", req{"editor", "DELETE", t17Path(t17Vault, i2) + "?base_version=x", "", 400, "bad_request"}},
		{"DELETE の base_version が先頭ゼロ", req{"editor", "DELETE", t17Path(t17Vault, i2) + "?base_version=01", "", 400, "bad_request"}},
		{"DELETE の base_version が重複", req{"editor", "DELETE", t17Path(t17Vault, i2) + "?base_version=1&base_version=1", "", 400, "bad_request"}},
		{"item_id が UUID でない", req{"editor", "PUT", t17Path(t17Vault, "not-a-uuid"), okBody, 400, "bad_request"}},
		{"item_id が大文字", req{"editor", "PUT", t17Path(t17Vault, strings.ToUpper(i2)), okBody, 400, "bad_request"}},
		{"本文が JSON でない", req{"editor", "PUT", t17Path(t17Vault, i2), `nope`, 400, "bad_request"}},
		{"base_version 欠落", req{"editor", "PUT", t17Path(t17Vault, i2), `{"blob":"` + blob + `"}`, 400, "bad_request"}},
		{"base_version 負", req{"editor", "PUT", t17Path(t17Vault, i2), `{"base_version":-1,"blob":"` + blob + `"}`, 400, "bad_request"}},
		{"base_version が小数", req{"editor", "PUT", t17Path(t17Vault, i2), `{"base_version":1.5,"blob":"` + blob + `"}`, 400, "bad_request"}},
		{"blob 欠落", req{"editor", "PUT", t17Path(t17Vault, i2), `{"base_version":1}`, 400, "bad_request"}},
		{"blob が空", req{"editor", "PUT", t17Path(t17Vault, i2), `{"base_version":1,"blob":""}`, 400, "bad_request"}},
		{"blob が Base64 でない", req{"editor", "PUT", t17Path(t17Vault, i2), `{"base_version":1,"blob":"***"}`, 400, "bad_request"}},
		{"blob に余分な JSON", req{"editor", "PUT", t17Path(t17Vault, i2), `{"base_version":1,"blob":"` + blob + `"} {}`, 400, "bad_request"}},
		{"versions: 履歴", req{"viewer", "GET", t17Path(t17Vault, i1) + "/versions", "", 200, ""}},
		{"versions: メンバー外は 403", req{"other", "GET", t17Path(t17Vault, i1) + "/versions", "", 403, "not_member"}},
		{"versions: 無いアイテムは 404", req{"editor", "GET", t17Path(t17Vault, ghost) + "/versions", "", 404, "not_found"}},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			e := t17New(t)
			pre(e)
			before := e.maxSeq()
			rec := e.do(c.req.actor, c.req.method, c.req.path, c.req.body)
			if rec.Code != c.req.status {
				t.Fatalf("status %d, want %d: %s", rec.Code, c.req.status, rec.Body.String())
			}
			if c.req.code != "" {
				if got := t17Code(t, rec); got != c.req.code {
					t.Fatalf("error.code %q, want %q", got, c.req.code)
				}
			}
			// 成功した書き込みだけが seq を 1 進める。失敗は何も書かない。
			wantSeq := before
			if c.req.status == 200 && c.req.method != "GET" {
				wantSeq++
			}
			if got := e.maxSeq(); got != wantSeq {
				t.Fatalf("seq %d → %d, want %d", before, got, wantSeq)
			}
		})
	}
}

// 全更新で item_version が 1 行増える(FR-008)。409 は増やさない。上書きされた版は履歴に残る。
func TestT17EveryUpdateAddsOneVersion(t *testing.T) {
	e := t17New(t)
	item := t17ItemID(1)
	count := func() int {
		rec := e.do("editor", "GET", t17Path(t17Vault, item)+"/versions", "")
		if rec.Code == 404 {
			return 0
		}
		var l itemVersionListResponse
		t17Decode(t, rec, &l)
		return len(l.Versions)
	}
	steps := []struct {
		fn   func() *httptest.ResponseRecorder
		want int
		rows int
	}{
		{func() *httptest.ResponseRecorder { return e.put("editor", t17Vault, item, 0, []byte("1")) }, 200, 1},
		{func() *httptest.ResponseRecorder { return e.put("editor", t17Vault, item, 1, []byte("2")) }, 200, 2},
		{func() *httptest.ResponseRecorder { return e.put("editor", t17Vault, item, 1, []byte("lost")) }, 409, 2},
		{func() *httptest.ResponseRecorder { return e.put("editor", t17Vault, item, 2, []byte("3")) }, 200, 3},
		{func() *httptest.ResponseRecorder { return e.del("editor", t17Vault, item, 3) }, 200, 4},
		{func() *httptest.ResponseRecorder { return e.put("editor", t17Vault, item, 4, []byte("4")) }, 200, 5},
	}
	for i, s := range steps {
		if rec := s.fn(); rec.Code != s.want {
			t.Fatalf("step %d: %d, want %d", i, rec.Code, s.want)
		}
		if got := count(); got != s.rows {
			t.Fatalf("step %d: item_version %d 行, want %d", i, got, s.rows)
		}
	}
}

// blob の上限は Base64 前で 512 KiB(OpenAPI)。ちょうどは 200、1 バイト超過は 413(payload_too_large)。
func TestT17BlobSizeLimit(t *testing.T) {
	e := t17New(t)
	item := t17ItemID(7)
	if rec := e.put("editor", t17Vault, item, 0, make([]byte, MaxItemBlobBytes)); rec.Code != 200 {
		t.Fatalf("512 KiB ちょうど: %d, want 200: %s", rec.Code, rec.Body.String())
	}
	seq := e.maxSeq()
	rec := e.put("editor", t17Vault, item, 1, make([]byte, MaxItemBlobBytes+1))
	if rec.Code != http.StatusRequestEntityTooLarge || t17Code(t, rec) != "payload_too_large" {
		t.Fatalf("512 KiB + 1: %d %s, want 413 payload_too_large", rec.Code, rec.Body.String())
	}
	if e.maxSeq() != seq {
		t.Error("413 なのに版が追加された")
	}
}

func TestT17Unauthenticated(t *testing.T) {
	e := t17New(t)
	for _, c := range []struct{ method, path string }{
		{"GET", "/v1/sync"}, {"PUT", t17Path(t17Vault, t17ItemID(1))}, {"DELETE", t17Path(t17Vault, t17ItemID(1)) + "?base_version=1"},
		{"GET", t17Path(t17Vault, t17ItemID(1)) + "/versions"},
	} {
		req := httptest.NewRequest(c.method, c.path, nil)
		req.Header.Set(auth.HeaderProto, "1")
		rec := httptest.NewRecorder()
		e.h.ServeHTTP(rec, req)
		if rec.Code != 401 {
			t.Errorf("%s %s: %d, want 401", c.method, c.path, rec.Code)
		}
	}
}

package api

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"strconv"
	"strings"
	"testing"
)

func deps(proto, min int) Deps {
	return Deps{Proto: proto, MinProto: min, ServerID: "srv-1", ServerVersion: "0.1.0"}
}

// pingModule は X-GK-Proto 検証の対象になる保護ルートの代役。
func pingModule(mux *http.ServeMux, _ Deps) {
	mux.HandleFunc("GET /v1/ping", func(w http.ResponseWriter, r *http.Request) {
		WriteJSON(w, 200, map[string]string{"ok": "1"})
	})
	mux.HandleFunc("POST /v1/echo", func(w http.ResponseWriter, r *http.Request) {
		b, ok := ReadBody(w, r)
		if !ok {
			return
		}
		WriteJSON(w, 200, map[string]int{"n": len(b)})
	})
}

func do(h http.Handler, method, path string, hdr map[string]string, body string) *httptest.ResponseRecorder {
	req := httptest.NewRequest(method, path, strings.NewReader(body))
	for k, v := range hdr {
		req.Header.Set(k, v)
	}
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	return rec
}

func TestHello(t *testing.T) {
	h := NewRouter(deps(2, 1), pingModule)
	rec := do(h, "GET", "/v1/hello", nil, "") // X-GK-Proto なしでも通る
	if rec.Code != 200 {
		t.Fatalf("status %d", rec.Code)
	}
	var got map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatal(err)
	}
	want := map[string]any{"proto": 2.0, "min_proto": 1.0, "server_id": "srv-1", "server_version": "0.1.0",
		"restore_epoch": 0.0, "restore_id": noRestoreID, "restore_declared": false}
	if len(got) != 7 { // 4 + restore_epoch / restore_id / restore_declared(Restore 未設定は 0・全 0 の ID・false)
		t.Fatalf("項目数 %v", got)
	}
	for k, v := range want {
		if got[k] != v {
			t.Errorf("%s = %v, want %v", k, got[k], v)
		}
	}
	if ct := rec.Header().Get("Content-Type"); ct != "application/json" {
		t.Errorf("content-type %q", ct)
	}
}

func TestProtoVectors(t *testing.T) {
	// make server-test はリポジトリ全体を読み取り専用でマウントするので、原本を直接読む。
	raw, err := os.ReadFile("../../../protocol/vectors/proto_negotiation.json")
	if err != nil {
		t.Fatal(err)
	}
	var f struct {
		Vectors []struct {
			ID    string `json:"id"`
			Input struct {
				Proto    int     `json:"server_proto"`
				MinProto int     `json:"server_min_proto"`
				Header   *string `json:"x_gk_proto"`
			} `json:"input"`
			Expected struct {
				Status    int    `json:"status"`
				ErrorCode string `json:"error_code"`
				BodyProto int    `json:"body_proto"`
				BodyMin   int    `json:"body_min_proto"`
			} `json:"expected"`
		} `json:"vectors"`
	}
	if err := json.Unmarshal(raw, &f); err != nil {
		t.Fatal(err)
	}
	if len(f.Vectors) == 0 {
		t.Fatal("ベクタが空")
	}
	for _, v := range f.Vectors {
		t.Run(v.ID, func(t *testing.T) {
			h := NewRouter(deps(v.Input.Proto, v.Input.MinProto), pingModule)
			hdr := map[string]string{}
			if v.Input.Header != nil {
				hdr[ProtoHeader] = *v.Input.Header
			}
			rec := do(h, "GET", "/v1/ping", hdr, "")
			if rec.Code != v.Expected.Status {
				t.Fatalf("status %d, want %d (%s)", rec.Code, v.Expected.Status, rec.Body.String())
			}
			if v.Expected.Status == 200 {
				return
			}
			var b struct {
				Error    errorBody `json:"error"`
				Proto    int       `json:"proto"`
				MinProto int       `json:"min_proto"`
			}
			if err := json.Unmarshal(rec.Body.Bytes(), &b); err != nil {
				t.Fatal(err)
			}
			if b.Error.Code != v.Expected.ErrorCode || b.Proto != v.Expected.BodyProto || b.MinProto != v.Expected.BodyMin || b.Error.Message == "" {
				t.Errorf("本文 %+v", b)
			}
		})
	}
}

func TestPreviousProtoAccepted(t *testing.T) {
	// proto を差し替えて「一つ前も受理」を確認する。
	for _, c := range []struct {
		proto, min, hdr, want int
	}{
		{3, 2, 3, 200}, {3, 2, 2, 200}, {3, 2, 1, 426}, {3, 2, 4, 426}, {1, 1, 1, 200}, {1, 1, 0, 426},
	} {
		h := NewRouter(deps(c.proto, c.min), pingModule)
		rec := do(h, "GET", "/v1/ping", map[string]string{ProtoHeader: strconv.Itoa(c.hdr)}, "")
		if rec.Code != c.want {
			t.Errorf("%+v: status %d", c, rec.Code)
		}
	}
}

func TestInvalidProtoForms(t *testing.T) {
	h := NewRouter(deps(2, 1), pingModule)
	for _, v := range []string{"", "one", "-1", "+2", "02", " 2", "2.0", "99999999999"} {
		rec := do(h, "GET", "/v1/ping", map[string]string{ProtoHeader: v}, "")
		if rec.Code != 426 {
			t.Errorf("%q: status %d", v, rec.Code)
		}
	}
}

func TestNotFoundAndMethodNotAllowedAreJSON(t *testing.T) {
	h := NewRouter(deps(1, 1), pingModule)
	cases := []struct {
		method, path string
		want         int
	}{
		{"GET", "/", 404}, {"GET", "/index.html", 404}, {"GET", "/v1/nope", 404},
		{"GET", "/v1//hello", 404}, {"GET", "/v1/../etc", 404},
		{"POST", "/v1/hello", 405}, {"DELETE", "/v1/ping", 405},
	}
	for _, c := range cases {
		// proto ヘッダがなくても、未知パス・未対応メソッドは 426 でなく 404/405。
		rec := do(h, c.method, c.path, nil, "")
		if rec.Code != c.want {
			t.Errorf("%s %s: status %d, want %d", c.method, c.path, rec.Code, c.want)
		}
		if ct := rec.Header().Get("Content-Type"); ct != "application/json" {
			t.Errorf("%s %s: content-type %q", c.method, c.path, ct)
		}
		var b errorResponse
		if err := json.Unmarshal(rec.Body.Bytes(), &b); err != nil || b.Error.Code == "" || b.Error.Message == "" {
			t.Errorf("%s %s: body %q", c.method, c.path, rec.Body.String())
		}
		if strings.Contains(strings.ToLower(rec.Body.String()), "<html") {
			t.Errorf("HTML を返した")
		}
	}
	if a := do(h, "POST", "/v1/hello", nil, "").Header().Get("Allow"); !strings.Contains(a, "GET") {
		t.Errorf("Allow = %q", a)
	}
}

func TestBodyLimit(t *testing.T) {
	h := NewRouter(deps(1, 1), pingModule)
	hdr := map[string]string{ProtoHeader: "1"}
	if rec := do(h, "POST", "/v1/echo", hdr, strings.Repeat("a", MaxBodyBytes)); rec.Code != 200 {
		t.Errorf("上限ちょうど: %d", rec.Code)
	}
	rec := do(h, "POST", "/v1/echo", hdr, strings.Repeat("a", MaxBodyBytes+1))
	if rec.Code != 413 || rec.Header().Get("Content-Type") != "application/json" {
		t.Errorf("超過: %d %s", rec.Code, rec.Header().Get("Content-Type"))
	}
	// Content-Length 不明(チャンク)でも ReadBody が 413 にする。
	req := httptest.NewRequest("POST", "/v1/echo", strings.NewReader(strings.Repeat("a", MaxBodyBytes+1)))
	req.ContentLength = -1
	req.Header.Set(ProtoHeader, "1")
	rec = httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != 413 {
		t.Errorf("チャンク超過: %d", rec.Code)
	}
}

// パターンの {name} が r.PathValue で取れる(NewRouter が mux 経由でハンドラを呼ぶこと)。
func TestPathValueAvailable(t *testing.T) {
	h := NewRouter(deps(1, 1), func(mux *http.ServeMux, _ Deps) {
		mux.HandleFunc("GET /v1/things/{id}/parts/{part}", func(w http.ResponseWriter, r *http.Request) {
			WriteJSON(w, 200, map[string]string{"id": r.PathValue("id"), "part": r.PathValue("part")})
		})
	})
	rec := do(h, "GET", "/v1/things/abc/parts/xyz", map[string]string{"X-GK-Proto": "1"}, "")
	if rec.Code != 200 || !strings.Contains(rec.Body.String(), `"id":"abc"`) || !strings.Contains(rec.Body.String(), `"part":"xyz"`) {
		t.Fatalf("%d %s", rec.Code, rec.Body.String())
	}
}

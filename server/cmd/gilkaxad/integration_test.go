package main

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/ops"
	"gilkaxa/server/internal/store"
)

// actor は署名付き要求を送るテスト用の端末(メンバー 1 人 + 端末 1 台)。
type actor struct {
	t                       *testing.T
	addr                    string
	memberID, deviceID, vID string
	pub                     ed25519.PublicKey
	priv                    ed25519.PrivateKey
	clock                   store.Clock
	client                  *http.Client
}

func newUUID(t *testing.T) string {
	t.Helper()
	b := make([]byte, 16)
	if _, err := rand.Read(b); err != nil {
		t.Fatal(err)
	}
	b[6] = b[6]&0x0f | 0x40
	b[8] = b[8]&0x3f | 0x80
	return fmt.Sprintf("%x-%x-%x-%x-%x", b[0:4], b[4:6], b[6:8], b[8:10], b[10:])
}

func randB64(t *testing.T, n int) string {
	t.Helper()
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		t.Fatal(err)
	}
	return base64.StdEncoding.EncodeToString(b)
}

func newActor(t *testing.T, addr string, clock store.Clock) *actor {
	pub, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return &actor{
		t: t, addr: addr, memberID: newUUID(t), deviceID: newUUID(t), vID: newUUID(t),
		pub: pub, priv: priv, clock: clock,
		client: &http.Client{Transport: &http.Transport{TLSClientConfig: &tls.Config{InsecureSkipVerify: true, MinVersion: tls.VersionTLS13}}},
	}
}

// do は端末鍵で署名した要求を送り、ステータスと本文を返す。
func (a *actor) do(method, pathAndQuery string, body []byte) (int, []byte) {
	a.t.Helper()
	ts := a.clock.Now().Unix()
	nonce := randB64(a.t, 16)
	canon := auth.Canonical(method, pathAndQuery, body, ts, nonce, 1)
	req, err := http.NewRequest(method, "https://"+a.addr+pathAndQuery, bytes.NewReader(body))
	if err != nil {
		a.t.Fatal(err)
	}
	req.Header.Set(auth.HeaderDevice, a.deviceID)
	req.Header.Set(auth.HeaderTs, fmt.Sprint(ts))
	req.Header.Set(auth.HeaderNonce, nonce)
	req.Header.Set(auth.HeaderSig, base64.StdEncoding.EncodeToString(ed25519.Sign(a.priv, canon)))
	req.Header.Set(auth.HeaderProto, "1")
	if len(body) > 0 {
		req.Header.Set("Content-Type", "application/json")
	}
	resp, err := a.client.Do(req)
	if err != nil {
		a.t.Fatal(err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(resp.Body)
	return resp.StatusCode, b
}

func (a *actor) redeem(token string, admin bool) (int, []byte) {
	a.t.Helper()
	req := map[string]any{
		"member_id": a.memberID, "display_name": "テスト",
		"personal_pk": randB64(a.t, 32), "account_auth_pk": randB64(a.t, 32), "kdf_salt": randB64(a.t, 16),
		"kdf_params":         map[string]any{"alg": "argon2id13", "opslimit": 2, "memlimit": 67108864},
		"e_wrap_personal_sk": randB64(a.t, 72), "recovery_wrap": randB64(a.t, 72), "recovery_auth_pk": randB64(a.t, 32),
		"device":         map[string]any{"id": a.deviceID, "sign_pk": base64.StdEncoding.EncodeToString(a.pub), "name": "端末"},
		"personal_vault": map[string]any{"id": a.vID, "meta_blob": randB64(a.t, 40), "wrapped_vk": randB64(a.t, 80)},
	}
	if admin {
		req["admin_sign_wrap"] = randB64(a.t, 72)
		req["recovery_wrap"] = randB64(a.t, 104)
	}
	body, _ := json.Marshal(req)
	return a.do("POST", "/v1/invites/"+token+"/redeem", body)
}

func wantStatus(t *testing.T, step string, got, want int, body []byte) {
	t.Helper()
	if got != want {
		t.Fatalf("%s: status %d(期待 %d): %s", step, got, want, body)
	}
}

func TestIntegrationOnboardingSyncAndConflict(t *testing.T) {
	var info ops.ConnectInfo
	connectInfoHook = func(i ops.ConnectInfo) { info = i }
	defer func() { connectInfoHook = nil }()

	clock := store.ClockFunc(time.Now)
	in := startWithClock(t, t.TempDir(), clock)
	defer in.stop()
	if info.InviteToken == "" {
		t.Fatal("初代招待のトークンが取れない")
	}

	// 1. 初代招待を admin が redeem
	admin := newActor(t, in.addr, clock)
	code, body := admin.redeem(info.InviteToken, true)
	wantStatus(t, "admin redeem", code, 201, body)
	var rr map[string]any
	_ = json.Unmarshal(body, &rr)
	if rr["role"] != "admin" || rr["status"] != "active" {
		t.Fatalf("admin redeem の結果: %s", body)
	}
	// 同じトークンの再利用は不可
	other := newActor(t, in.addr, clock)
	code, body = other.redeem(info.InviteToken, true)
	wantStatus(t, "招待の再利用", code, 403, body)

	// 2. 管理者が member 招待を発行(admin 以外は 403)
	code, body = admin.do("POST", "/v1/admin/invites", []byte(`{"expires_in":3600}`))
	wantStatus(t, "member 招待の発行", code, 201, body)
	var inv struct {
		Token string `json:"token"`
	}
	if err := json.Unmarshal(body, &inv); err != nil || inv.Token == "" {
		t.Fatalf("招待トークン: %s", body)
	}

	// 3. member が redeem(承認前の書き込みは拒否)
	member := newActor(t, in.addr, clock)
	code, body = member.redeem(inv.Token, false)
	wantStatus(t, "member redeem", code, 201, body)
	_ = json.Unmarshal(body, &rr)
	if rr["role"] != "member" || rr["status"] != "pending" {
		t.Fatalf("member redeem の結果: %s", body)
	}
	code, body = admin.do("POST", "/v1/admin/invites", nil)
	wantStatus(t, "admin 招待(本文なし)", code, 201, body)
	code, body = member.do("POST", "/v1/admin/invites", nil)
	wantStatus(t, "member は招待を発行できない", code, 403, body)
	itemPath := "/v1/vaults/" + member.vID + "/items/" + newUUID(t)
	blob1 := randB64(t, 48)
	put := func(a *actor, path string, base int, blob string) (int, []byte) {
		b, _ := json.Marshal(map[string]any{"base_version": base, "blob": blob})
		return a.do("PUT", path, b)
	}
	code, body = put(member, itemPath, 0, blob1)
	wantStatus(t, "承認前の PUT", code, 403, body)
	if !strings.Contains(string(body), "member_not_approved") {
		t.Fatalf("承認前の PUT の理由: %s", body)
	}

	// 4. 管理者が承認
	b, _ := json.Marshal(map[string]string{"approval_sig": randB64(t, 64)})
	code, body = admin.do("POST", "/v1/admin/members/"+member.memberID+"/approve", b)
	wantStatus(t, "承認", code, 200, body)

	// 5. member がアイテムを PUT(版 1)
	code, body = put(member, itemPath, 0, blob1)
	wantStatus(t, "PUT v1", code, 200, body)
	var pr struct{ Version, Seq int64 }
	_ = json.Unmarshal(body, &pr)
	if pr.Version != 1 || pr.Seq < 1 {
		t.Fatalf("PUT v1 の応答: %s", body)
	}

	// 6. GET /v1/sync でアイテムが取れる
	code, body = member.do("GET", "/v1/sync?since=0", nil)
	wantStatus(t, "sync", code, 200, body)
	var sp struct {
		Changes []struct {
			Kind string `json:"kind"`
			Item *struct {
				ItemID  string `json:"item_id"`
				Version int64  `json:"version"`
				Blob    string `json:"blob"`
			} `json:"item"`
		} `json:"changes"`
		Members []struct{ ID, Status string } `json:"members"`
	}
	if err := json.Unmarshal(body, &sp); err != nil {
		t.Fatal(err)
	}
	found := false
	for _, c := range sp.Changes {
		if c.Item != nil && strings.HasSuffix(itemPath, c.Item.ItemID) && c.Item.Version == 1 && c.Item.Blob == blob1 {
			found = true
		}
	}
	if !found {
		t.Fatalf("sync にアイテムが無い: %s", body)
	}
	if len(sp.Members) < 2 {
		t.Fatalf("sync の members: %s", body)
	}

	// 7. 競合 PUT(base_version=0 のまま)は 409 で最新版を返す
	code, body = put(member, itemPath, 0, randB64(t, 48))
	wantStatus(t, "競合 PUT", code, 409, body)
	if !strings.Contains(string(body), "version_conflict") || !strings.Contains(string(body), `"latest"`) {
		t.Fatalf("409 の本文: %s", body)
	}

	// 8. 正しい base で PUT(版 2)→ /versions が 2 件
	code, body = put(member, itemPath, 1, randB64(t, 48))
	wantStatus(t, "PUT v2", code, 200, body)
	code, body = member.do("GET", itemPath+"/versions", nil)
	wantStatus(t, "versions", code, 200, body)
	var vl struct {
		Versions []struct{ Version int64 } `json:"versions"`
	}
	if err := json.Unmarshal(body, &vl); err != nil || len(vl.Versions) != 2 {
		t.Fatalf("履歴が 2 件でない: %s", body)
	}

	// 未実装(T16 / T18)のルートは存在しない
	code, _ = admin.do("GET", "/v1/admin/status", nil)
	if code != 404 && code != 405 {
		t.Fatalf("T18 は未実装のはず: %d", code)
	}
}

// startWithClock は時計を注入して run を起動する(待受アドレスはログから取る)。
func startWithClock(t *testing.T, dataDir string, clock store.Clock) *instance {
	t.Helper()
	orig := runFn
	runFn = func(ctx context.Context, env []string, logw, stdout io.Writer) error {
		return runWithClock(ctx, env, logw, stdout, clock)
	}
	defer func() { runFn = orig }()
	return start(t, dataDir)
}

// 削除ジョブは起動直後に 1 回実行され、ctx の終了で止まる。
func TestPurgeLoopRunsOnStartAndStops(t *testing.T) {
	in := start(t, t.TempDir())
	deadline := time.Now().Add(3 * time.Second)
	for !strings.Contains(in.log.String(), "削除ジョブを実行しました") {
		if time.Now().After(deadline) {
			t.Fatalf("起動直後に削除ジョブが走っていない: %s", in.log.String())
		}
		time.Sleep(20 * time.Millisecond)
	}
	in.stop() // 5 秒以内に正常終了すること(ジョブ待ちで固まらない)
}

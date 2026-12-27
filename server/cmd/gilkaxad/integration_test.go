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
	"os"
	"path/filepath"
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
	// account_auth(パスワード由来)と recovery_auth(復旧コード由来)の鍵
	authPub, recPub   ed25519.PublicKey
	authPriv, recPriv ed25519.PrivateKey
	clock             store.Clock
	client            *http.Client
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
	apub, apriv, _ := ed25519.GenerateKey(rand.Reader)
	rpub, rpriv, _ := ed25519.GenerateKey(rand.Reader)
	return &actor{
		t: t, addr: addr, memberID: newUUID(t), deviceID: newUUID(t), vID: newUUID(t),
		pub: pub, priv: priv, clock: clock, authPub: apub, authPriv: apriv, recPub: rpub, recPriv: rpriv,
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
		"personal_pk": randB64(a.t, 32), "account_auth_pk": b64(a.authPub), "kdf_salt": randB64(a.t, 16),
		"kdf_params":         map[string]any{"alg": "argon2id13", "opslimit": 2, "memlimit": 67108864},
		"e_wrap_personal_sk": randB64(a.t, 72), "recovery_wrap": randB64(a.t, 72), "recovery_auth_pk": b64(a.recPub),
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

func b64(b []byte) string { return base64.StdEncoding.EncodeToString(b) }

// post は署名ヘッダなしの要求(/v1/auth/*)を送る。
func (a *actor) post(path string, body any) (int, []byte) {
	a.t.Helper()
	b, _ := json.Marshal(body)
	req, err := http.NewRequest("POST", "https://"+a.addr+path, bytes.NewReader(b))
	if err != nil {
		a.t.Fatal(err)
	}
	req.Header.Set(auth.HeaderProto, "1")
	req.Header.Set("Content-Type", "application/json")
	resp, err := a.client.Do(req)
	if err != nil {
		a.t.Fatal(err)
	}
	defer resp.Body.Close()
	out, _ := io.ReadAll(resp.Body)
	return resp.StatusCode, out
}

func jsonMap(t *testing.T, b []byte) map[string]any {
	t.Helper()
	var m map[string]any
	if err := json.Unmarshal(b, &m); err != nil {
		t.Fatalf("JSON でない: %s", b)
	}
	return m
}

// enrollDevice は dev(新しい端末の鍵を持つ actor)を a のメンバーとして challenge → enroll-device で登録する。
func (a *actor) enrollDevice(dev *actor, signer ed25519.PrivateKey) (int, []byte) {
	a.t.Helper()
	code, body := a.post("/v1/auth/challenge", map[string]string{"member_id": a.memberID})
	wantStatus(a.t, "challenge", code, 200, body)
	chal := jsonMap(a.t, body)["challenge"].(string)
	sig := ed25519.Sign(signer, auth.EnrollMessage(a.memberID, chal, dev.deviceID, b64(dev.pub)))
	return a.post("/v1/auth/enroll-device", map[string]any{
		"member_id": a.memberID, "challenge": chal, "signature": b64(sig),
		"device": map[string]any{"id": dev.deviceID, "sign_pk": b64(dev.pub), "name": "別の端末"},
	})
}

// recoverWith は復旧コードの鍵で署名して recover し、新しい account_auth 鍵を newAuth に設定する。
func (a *actor) recoverWith(dev *actor, newAuthPub ed25519.PublicKey) (int, []byte) {
	a.t.Helper()
	code, body := a.post("/v1/auth/recovery-challenge", map[string]string{"member_id": a.memberID})
	wantStatus(a.t, "recovery-challenge", code, 200, body)
	chal := jsonMap(a.t, body)["challenge"].(string)
	salt, ewrap := randB64(a.t, 16), randB64(a.t, 72)
	canon := auth.CredentialsCanonical(salt, "argon2id13", 2, 67108864, b64(newAuthPub), ewrap, "")
	sig := ed25519.Sign(a.recPriv, auth.RecoverMessage(a.memberID, chal, dev.deviceID, b64(dev.pub), canon))
	return a.post("/v1/auth/recover", map[string]any{
		"member_id": a.memberID, "challenge": chal, "signature": b64(sig),
		"device":      map[string]any{"id": dev.deviceID, "sign_pk": b64(dev.pub), "name": "復旧した端末"},
		"credentials": map[string]any{"kdf_salt": salt, "kdf_params": map[string]any{"alg": "argon2id13", "opslimit": 2, "memlimit": 67108864}, "account_auth_pk": b64(newAuthPub), "e_wrap_personal_sk": ewrap},
	})
}

func wantStatus(t *testing.T, step string, got, want int, body []byte) {
	t.Helper()
	if got != want {
		t.Fatalf("%s: status %d(期待 %d): %s", step, got, want, body)
	}
}

func TestIntegrationOnboardingSyncAndConflict(t *testing.T) {
	var info ops.ConnectInfo
	testConnectInfo = func(i ops.ConnectInfo) { info = i }
	defer func() { testConnectInfo = nil }()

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

	// 管理状態(T18)は管理者だけが読める
	code, body = admin.do("GET", "/v1/admin/status", nil)
	wantStatus(t, "admin status", code, 200, body)
	code, body = member.do("GET", "/v1/admin/status", nil)
	wantStatus(t, "member は admin status を読めない", code, 403, body)
}

// 新端末登録 → /me → 復旧コードでの復旧 → 資格情報の変更 → 管理者への通知 → 端末の無効化(T16 + T18 の配線)。
func TestIntegrationEnrollRecoverCredentialsAndRevoke(t *testing.T) {
	var info ops.ConnectInfo
	testConnectInfo = func(i ops.ConnectInfo) { info = i }
	defer func() { testConnectInfo = nil }()
	dataDir := t.TempDir()
	clock := store.ClockFunc(time.Now)
	in := startWithClock(t, dataDir, clock)
	defer in.stop()

	// サーバーの秘密は初回起動で作られ、0600 で DATA_DIR に置かれる
	if fi, err := os.Stat(filepath.Join(dataDir, ops.ServerSecretFile)); err != nil || fi.Mode().Perm() != 0o600 {
		t.Fatalf("server_secret: %v %v", err, fi)
	}

	// 1. admin が redeem(account_auth と recovery_auth は本物の鍵)
	admin := newActor(t, in.addr, clock)
	code, body := admin.redeem(info.InviteToken, true)
	wantStatus(t, "admin redeem", code, 201, body)

	// 2. 別の端末で challenge → enroll-device(admin のパスワードの署名)。E_wrap と admin_sign_wrap が返る
	adminDev2 := newActor(t, in.addr, clock)
	adminDev2.memberID = admin.memberID
	code, body = admin.enrollDevice(adminDev2, admin.authPriv)
	wantStatus(t, "enroll-device", code, 200, body)
	if r := jsonMap(t, body); r["e_wrap_personal_sk"] == nil || r["admin_sign_wrap"] == nil {
		t.Fatalf("enroll-device の応答: %s", body)
	}
	// 署名の鍵が違えば 401(レート制限の対象)
	adminDev3 := newActor(t, in.addr, clock)
	adminDev3.memberID = admin.memberID
	code, body = admin.enrollDevice(adminDev3, member0(t).authPriv)
	wantStatus(t, "誤ったパスワードでの enroll-device", code, 401, body)

	// 3. /me
	code, body = adminDev2.do("GET", "/v1/me", nil)
	wantStatus(t, "/me", code, 200, body)
	if me := jsonMap(t, body); me["member"].(map[string]any)["id"] != admin.memberID || me["device"].(map[string]any)["id"] != adminDev2.deviceID {
		t.Fatalf("/me: %s", body)
	}

	// member を招待・登録・承認する
	code, body = admin.do("POST", "/v1/admin/invites", nil)
	wantStatus(t, "member 招待", code, 201, body)
	member := newActor(t, in.addr, clock)
	code, body = member.redeem(jsonMap(t, body)["token"].(string), false)
	wantStatus(t, "member redeem", code, 201, body)
	ab, _ := json.Marshal(map[string]string{"approval_sig": randB64(t, 64)})
	code, body = admin.do("POST", "/v1/admin/members/"+member.memberID+"/approve", ab)
	wantStatus(t, "承認", code, 200, body)

	// 4. RC で recover → 新しいパスワードで enroll-device が通り、旧パスワードでは通らない
	recDev := newActor(t, in.addr, clock)
	recDev.memberID = member.memberID
	newAuthPub, newAuthPriv, _ := ed25519.GenerateKey(rand.Reader)
	code, body = member.recoverWith(recDev, newAuthPub)
	wantStatus(t, "recover", code, 200, body)
	enrolled := newActor(t, in.addr, clock)
	enrolled.memberID = member.memberID
	code, body = member.enrollDevice(enrolled, newAuthPriv)
	wantStatus(t, "新しいパスワードでの enroll-device", code, 200, body)
	stale := newActor(t, in.addr, clock)
	stale.memberID = member.memberID
	code, body = member.enrollDevice(stale, member.authPriv)
	wantStatus(t, "旧パスワードでの enroll-device", code, 401, body)
	// 復旧した端末は /me が読める
	code, body = recDev.do("GET", "/v1/me", nil)
	wantStatus(t, "復旧した端末の /me", code, 200, body)

	// 5. PUT /v1/me/credentials: 端末署名 + 旧パスワードの証明が通り、証明が無ければ拒否される
	nPub, _, _ := ed25519.GenerateKey(rand.Reader)
	salt, ewrap := randB64(t, 16), randB64(t, 72)
	creds := map[string]any{"kdf_salt": salt, "kdf_params": map[string]any{"alg": "argon2id13", "opslimit": 2, "memlimit": 67108864}, "account_auth_pk": b64(nPub), "e_wrap_personal_sk": ewrap}
	canon := auth.CredentialsCanonical(salt, "argon2id13", 2, 67108864, b64(nPub), ewrap, "")
	put := func(sig string) (int, []byte) {
		b := map[string]any{"credentials": creds}
		if sig != "" {
			b["current_auth_sig"] = sig
		}
		raw, _ := json.Marshal(b)
		return recDev.do("PUT", "/v1/me/credentials", raw)
	}
	code, body = put("")
	wantStatus(t, "証明なしの PUT", code, 400, body)
	code, body = put(b64(ed25519.Sign(member.authPriv, auth.CredChangeMessage(member.memberID, recDev.deviceID, canon, "")))) // 旧(復旧前)のパスワード
	wantStatus(t, "古いパスワードの証明", code, 403, body)
	code, body = put(b64(ed25519.Sign(newAuthPriv, auth.CredChangeMessage(member.memberID, recDev.deviceID, canon, ""))))
	wantStatus(t, "PUT credentials", code, 200, body)

	// 6. admin status に直近の復旧が出る
	code, body = admin.do("GET", "/v1/admin/status", nil)
	wantStatus(t, "admin status", code, 200, body)
	lr, _ := jsonMap(t, body)["last_recovery"].(map[string]any)
	if lr == nil || lr["member_id"] != member.memberID || lr["device_id"] != recDev.deviceID {
		t.Fatalf("last_recovery: %s", body)
	}

	// 7. revoke の後、その端末の sync は 401
	code, body = recDev.do("GET", "/v1/sync?since=0", nil)
	wantStatus(t, "revoke 前の sync", code, 200, body)
	code, body = admin.do("POST", "/v1/admin/devices/"+recDev.deviceID+"/revoke", nil)
	wantStatus(t, "revoke", code, 200, body)
	code, body = recDev.do("GET", "/v1/sync?since=0", nil)
	wantStatus(t, "revoke 後の sync", code, 401, body)
	if !strings.Contains(string(body), "device_revoked") {
		t.Fatalf("revoke 後の理由: %s", body)
	}
	// 他の端末(enroll-device で登録した端末)は影響を受けない
	code, body = enrolled.do("GET", "/v1/sync?since=0", nil)
	wantStatus(t, "別の端末の sync", code, 200, body)
}

// member0 は誤った鍵の署名を作るための使い捨ての鍵だけを持つ actor。
func member0(t *testing.T) *actor {
	t.Helper()
	_, priv, _ := ed25519.GenerateKey(rand.Reader)
	return &actor{authPriv: priv}
}

// startWithClock は時計を注入して run を起動する(待受アドレスはログから取る)。
func startWithClock(t *testing.T, dataDir string, clock store.Clock) *instance {
	t.Helper()
	orig := runFn
	runFn = func(ctx context.Context, env []string, logw, stdout io.Writer) error {
		return runWithOptions(ctx, env, logw, stdout, testRunOptions(clock))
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

// 復元の宣言(T71): 復元 → 宣言なし → 管理者が登録 → 一般メンバーは 403 → GET → 不一致は 409 → 再復元で宣言が消える。
func TestIntegrationRestoreDeclaration(t *testing.T) {
	var info ops.ConnectInfo
	testConnectInfo = func(i ops.ConnectInfo) { info = i }
	defer func() { testConnectInfo = nil }()
	clock := store.ClockFunc(time.Now)
	dir := t.TempDir()
	in := startWithClock(t, dir, clock)
	admin := newActor(t, in.addr, clock)
	code, body := admin.redeem(info.InviteToken, true)
	wantStatus(t, "admin redeem", code, 201, body)
	code, body = admin.do("POST", "/v1/admin/invites", []byte(`{"expires_in":3600}`))
	wantStatus(t, "member 招待", code, 201, body)
	var inv struct{ Token string }
	_ = json.Unmarshal(body, &inv)
	member := newActor(t, in.addr, clock)
	code, body = member.redeem(inv.Token, false)
	wantStatus(t, "member redeem", code, 201, body)
	b, _ := json.Marshal(map[string]string{"approval_sig": randB64(t, 64)})
	code, body = admin.do("POST", "/v1/admin/members/"+member.memberID+"/approve", b)
	wantStatus(t, "承認", code, 200, body)

	// 1. 復元(サーバーを止めて mark-restored し、同じデータで起動し直す)
	in.stop()
	var out bytes.Buffer
	if err := runMarkRestoredWith([]string{"--data-dir", dir}, &out, ops.RestoreOptions{Clock: clock}); err != nil {
		t.Fatal(err)
	}
	in = startWithClock(t, dir, clock)
	admin.addr, member.addr = in.addr, in.addr
	status := func() map[string]any {
		code, body := admin.do("GET", "/v1/admin/status", nil)
		wantStatus(t, "admin status", code, 200, body)
		r, _ := jsonMap(t, body)["restore"].(map[string]any)
		return r
	}
	hello := func() map[string]any {
		resp, err := admin.client.Get("https://" + in.addr + "/v1/hello")
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		bb, _ := io.ReadAll(resp.Body)
		return jsonMap(t, bb)
	}

	// 2. 宣言なし: hello / sync の restore_declared = false、GET は 404
	h := hello()
	if h["restore_epoch"] != 1.0 || h["restore_declared"] != false {
		t.Fatalf("宣言前の hello: %v", h)
	}
	code, body = member.do("GET", "/v1/sync?since=0", nil)
	wantStatus(t, "sync", code, 200, body)
	if jsonMap(t, body)["restore_declared"] != false {
		t.Fatalf("宣言前の sync: %s", body)
	}
	code, body = member.do("GET", "/v1/restore-declaration", nil)
	wantStatus(t, "宣言なしの GET", code, 404, body)
	r := status()
	decl := func(server, restore, base string, head float64) []byte {
		bb, _ := json.Marshal(map[string]any{"server_id": server, "restore_id": restore, "base_restore_id": base, "head_seq": head, "declared_at": 1000, "sig": randB64(t, 64)})
		return bb
	}
	good := decl(h["server_id"].(string), r["restore_id"].(string), r["base_restore_id"].(string), r["head_seq"].(float64))

	// 4. 一般メンバーの登録は 403
	code, body = member.do("POST", "/v1/admin/restore-declaration", good)
	wantStatus(t, "メンバーの宣言", code, 403, body)
	if !strings.Contains(string(body), "not_admin") {
		t.Fatalf("403 の理由: %s", body)
	}
	// 6. 不一致は 409
	code, body = admin.do("POST", "/v1/admin/restore-declaration", decl(h["server_id"].(string), r["restore_id"].(string), r["base_restore_id"].(string), r["head_seq"].(float64)+1))
	wantStatus(t, "不一致", code, 409, body)
	if !strings.Contains(string(body), "restore_mismatch") {
		t.Fatalf("409 の理由: %s", body)
	}
	// 3. 管理者が登録
	code, body = admin.do("POST", "/v1/admin/restore-declaration", good)
	wantStatus(t, "宣言の登録", code, 200, body)
	// 5. GET で取得(一般メンバーも取れる)。登録した値と一致
	code, body = member.do("GET", "/v1/restore-declaration", nil)
	wantStatus(t, "宣言の GET", code, 200, body)
	var want, got map[string]any
	_ = json.Unmarshal(good, &want)
	_ = json.Unmarshal(body, &got)
	if fmt.Sprint(want) != fmt.Sprint(got) {
		t.Fatalf("GET が登録と違う:\n%v\n%v", want, got)
	}
	if hello()["restore_declared"] != true || status()["declared"] != true {
		t.Fatal("宣言後に declared = true になっていない")
	}
	code, body = member.do("GET", "/v1/sync?since=0", nil)
	if jsonMap(t, body)["restore_declared"] != true {
		t.Fatalf("宣言後の sync: %s", body)
	}

	// 再復元: 新しい restore_id には宣言が無い
	in.stop()
	if err := runMarkRestoredWith([]string{"--data-dir", dir}, &out, ops.RestoreOptions{Clock: clock}); err != nil {
		t.Fatal(err)
	}
	in = startWithClock(t, dir, clock)
	defer in.stop()
	admin.addr, member.addr = in.addr, in.addr
	code, body = member.do("GET", "/v1/restore-declaration", nil)
	wantStatus(t, "再復元後の GET", code, 404, body)
	if h2 := hello(); h2["restore_declared"] != false || h2["restore_epoch"] != 2.0 {
		t.Fatalf("再復元後の hello: %v", h2)
	}
}

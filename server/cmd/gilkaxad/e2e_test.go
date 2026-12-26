package main

import (
	"bytes"
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"filippo.io/age"

	"gilkaxa/server/internal/ops"
	"gilkaxa/server/internal/store"
)

// TestE2EAllAPIsBackupRestoreDeclare は T21 のシナリオ: 実際の gilkaxad を起動し、署名付き要求で
// 導入 → 同期(PUT / 競合 / 削除 / 履歴 / sync)→ 無効化 → バックアップ → リストア → 復元の宣言 を 1 本で通す。
// 個別の分岐は integration_test.go が見ている。ここでは「全 API が通しで動き、復元後も状態が保たれる」ことを見る。
func TestE2EAllAPIsBackupRestoreDeclare(t *testing.T) {
	ctx := context.Background()
	var info ops.ConnectInfo
	testConnectInfo = func(i ops.ConnectInfo) { info = i }
	defer func() { testConnectInfo = nil }()
	clock := store.ClockFunc(time.Now)
	dir := t.TempDir()
	in := startWithClock(t, dir, clock)

	// 導入: admin と member(承認まで)。GET /v1/me
	admin := newActor(t, in.addr, clock)
	code, body := admin.redeem(info.InviteToken, true)
	wantStatus(t, "admin redeem", code, 201, body)
	code, body = admin.do("POST", "/v1/admin/invites", []byte(`{"expires_in":3600}`))
	wantStatus(t, "招待", code, 201, body)
	var inv struct{ Token string }
	_ = json.Unmarshal(body, &inv)
	member := newActor(t, in.addr, clock)
	code, body = member.redeem(inv.Token, false)
	wantStatus(t, "member redeem", code, 201, body)
	sig, _ := json.Marshal(map[string]string{"approval_sig": randB64(t, 64)})
	code, body = admin.do("POST", "/v1/admin/members/"+member.memberID+"/approve", sig)
	wantStatus(t, "承認", code, 200, body)
	code, body = member.do("GET", "/v1/me", nil)
	wantStatus(t, "me", code, 200, body)
	if mm, _ := jsonMap(t, body)["member"].(map[string]any); mm == nil || mm["status"] != "active" {
		t.Fatalf("me: %s", body)
	}

	// 同期: PUT v1 → v2 → 古い base は 409 → 履歴 → DELETE(base はクエリ)→ sync
	put := func(path string, base int, blob string) (int, []byte) {
		b, _ := json.Marshal(map[string]any{"base_version": base, "blob": blob})
		return member.do("PUT", path, b)
	}
	keep, gone := newUUID(t), newUUID(t)
	keepPath := "/v1/vaults/" + member.vID + "/items/" + keep
	gonePath := "/v1/vaults/" + member.vID + "/items/" + gone
	code, body = put(keepPath, 0, randB64(t, 40))
	wantStatus(t, "keep v1", code, 200, body)
	code, body = put(keepPath, 1, randB64(t, 40))
	wantStatus(t, "keep v2", code, 200, body)
	code, body = put(keepPath, 1, randB64(t, 40))
	wantStatus(t, "古い base", code, 409, body)
	code, body = put(gonePath, 0, randB64(t, 40))
	wantStatus(t, "gone v1", code, 200, body)
	code, body = member.do("DELETE", gonePath+"?base_version=1", nil)
	wantStatus(t, "delete", code, 200, body)
	code, body = member.do("GET", keepPath+"/versions", nil)
	wantStatus(t, "versions", code, 200, body)
	var vl struct {
		Versions []struct{ Version int }
	}
	_ = json.Unmarshal(body, &vl)
	if len(vl.Versions) != 2 || vl.Versions[0].Version != 2 {
		t.Fatalf("履歴は降順 2 件: %s", body)
	}
	code, body = member.do("GET", "/v1/sync?since=0", nil)
	wantStatus(t, "sync", code, 200, body)
	headBefore := jsonMap(t, body)["head_seq"]
	// 一般メンバーは管理 API を使えない
	code, body = member.do("GET", "/v1/admin/status", nil)
	wantStatus(t, "member は status を見られない", code, 403, body)

	// 無効化: member の端末を失効 → 以後 401 device_revoked
	code, body = admin.do("POST", "/v1/admin/devices/"+member.deviceID+"/revoke", nil)
	wantStatus(t, "revoke", code, 200, body)
	code, body = member.do("GET", "/v1/sync?since=0", nil)
	wantStatus(t, "revoke 後", code, 401, body)
	code, body = admin.do("GET", "/v1/admin/status", nil)
	wantStatus(t, "admin status", code, 200, body)

	// バックアップ: サーバーを止め、同じ DB を開いて age 暗号化バックアップを作る
	in.stop()
	st, err := store.Open(ctx, filepath.Join(dir, ops.DBFileName), store.Options{Clock: clock})
	if err != nil {
		t.Fatal(err)
	}
	id, _ := age.GenerateX25519Identity()
	res, err := ops.RunBackup(ctx, st, clock, ops.BackupConfig{DataDir: dir, Dir: t.TempDir(), Retention: ops.RetentionConfig{Daily: 1}}, id.Recipient().String())
	st.Close()
	if err != nil {
		t.Fatal(err)
	}
	keyFile := filepath.Join(t.TempDir(), "id.txt")
	if err := os.WriteFile(keyFile, []byte(id.String()+"\n"), 0o600); err != nil {
		t.Fatal(err)
	}

	// リストア: 別のディレクトリへ復元(復元の系統が 1 つ進む)→ 復元後の鍵が元と同じ(指紋が保たれる)
	dst := filepath.Join(t.TempDir(), "restored")
	var out bytes.Buffer
	if err := runRestore([]string{"--identity", keyFile, "--in", res.Path, "--data-dir", dst}, &out); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(out.String(), "restore_epoch : 1") {
		t.Fatal(out.String())
	}
	for _, f := range []string{"cert.pem", "key.pem"} {
		a, _ := os.ReadFile(filepath.Join(dir, f))
		b, _ := os.ReadFile(filepath.Join(dst, f))
		if len(a) == 0 || !bytes.Equal(a, b) {
			t.Fatalf("%s が復元されていない", f)
		}
	}
	in = startWithClock(t, dst, clock)
	defer in.stop()
	admin.addr, member.addr = in.addr, in.addr

	// 復元後: 状態が保たれている(sync の内容・失効・管理者の操作)
	code, body = admin.do("GET", "/v1/admin/status", nil)
	wantStatus(t, "復元後の status", code, 200, body)
	r, _ := jsonMap(t, body)["restore"].(map[string]any)
	if r == nil || r["restore_id"] == nil || r["base_restore_id"] == nil {
		t.Fatalf("復元の状態: %s", body)
	}
	code, body = member.do("GET", "/v1/sync?since=0", nil)
	wantStatus(t, "復元後の失効", code, 401, body)
	code, body = admin.do("GET", "/v1/sync?since=0", nil)
	wantStatus(t, "復元後の admin sync", code, 200, body)
	if jsonMap(t, body)["head_seq"] != headBefore {
		t.Fatalf("head_seq が変わった: %s", body)
	}
	code, body = admin.do("GET", "/v1/restore-declaration", nil)
	wantStatus(t, "宣言前", code, 404, body)

	// 復元の宣言: 管理者が登録 → GET で取れる
	h := jsonMap(t, mustGetHello(t, admin, in.addr))
	good, _ := json.Marshal(map[string]any{"server_id": h["server_id"], "restore_id": r["restore_id"], "base_restore_id": r["base_restore_id"],
		"head_seq": r["head_seq"], "declared_at": 1000, "sig": randB64(t, 64)})
	code, body = admin.do("POST", "/v1/admin/restore-declaration", good)
	wantStatus(t, "宣言", code, 200, body)
	code, body = admin.do("GET", "/v1/restore-declaration", nil)
	wantStatus(t, "宣言の取得", code, 200, body)
	if jsonMap(t, body)["restore_id"] != r["restore_id"] {
		t.Fatalf("宣言: %s", body)
	}
}

func mustGetHello(t *testing.T, a *actor, addr string) []byte {
	t.Helper()
	resp, err := a.client.Get("https://" + addr + "/v1/hello")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var buf bytes.Buffer
	_, _ = buf.ReadFrom(resp.Body)
	return buf.Bytes()
}

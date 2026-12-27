package api

// T20: 平文の不在とログの規約の検査(FR-001 の 4 条件、NFR-002 / NFR-012)。
//
// クライアントが作る形(暗号化済み)で、既知のダミー平文を実際の API に一通り流し、その後で
// DB ファイル(本体 / -wal / -shm)・サーバーのログ・age 暗号化バックアップ(復号後の DB も)・平文スナップショットの
// 一時ディレクトリに、ダミー平文が raw / Base64 / hex のいずれでも現れないことを確かめる。
// 検査が空振りでないことを示す陽性対照(保存されるはずの暗号文・公開鍵が DB にあること、検出器が各形式を拾えること)を含む。
// 暗号はテスト側(標準 crypto と x/crypto の chacha20poly1305)で作る。サーバー本体に暗号処理は無い(ARCH §3.3)。

import (
	"archive/tar"
	"bytes"
	"context"
	"crypto/ecdh"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"io/fs"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"filippo.io/age"
	"golang.org/x/crypto/chacha20poly1305"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/ops"
	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

// ---- 漏えい検出器 ----

type leakSecret struct {
	label string
	raw   []byte
}

// variants は secret の検出対象の表現(raw / hex 小大 / Base64 標準・URL の 3 アラインメント)を返す。
// Base64 は埋め込み位置で文字列が変わるため、先頭 0・1・2 バイトの接頭辞を付けて符号化し、
// 接頭辞や末尾の端数に依存する文字を落とした中央部分で照合する。
func variants(secret []byte) map[string][]byte {
	out := map[string][]byte{
		"raw": secret,
		"hex": []byte(hex.EncodeToString(secret)),
		"HEX": []byte(strings.ToUpper(hex.EncodeToString(secret))),
	}
	skip := [3]int{0, 2, 3}
	for off := 0; off < 3; off++ {
		enc := base64.StdEncoding.EncodeToString(append(make([]byte, off), secret...))
		if len(enc)-skip[off]-3 < 8 {
			continue // 短すぎて Base64 の部分一致が誤検知になる
		}
		mid := enc[skip[off] : len(enc)-3]
		out[fmt.Sprintf("b64@%d", off)] = []byte(mid)
		out[fmt.Sprintf("b64url@%d", off)] = []byte(strings.NewReplacer("+", "-", "/", "_").Replace(mid))
	}
	return out
}

// findLeaks は hay に secrets のいずれかの表現が含まれていれば説明を返す。
func findLeaks(hay []byte, secrets []leakSecret) []string {
	var hits []string
	for _, s := range secrets {
		for form, v := range variants(s.raw) {
			if len(v) > 0 && bytes.Contains(hay, v) {
				hits = append(hits, fmt.Sprintf("%s(%s)", s.label, form))
			}
		}
	}
	return hits
}

func TestLeakDetectorFindsEveryForm(t *testing.T) {
	secret := leakSecret{"s", []byte("NOLEAK-detector-self-test-値-0123456789")}
	forms := map[string][]byte{
		"raw": secret.raw,
		"hex": []byte(hex.EncodeToString(secret.raw)),
		"HEX": []byte(strings.ToUpper(hex.EncodeToString(secret.raw))),
	}
	for off := 0; off < 3; off++ { // 任意のバイト列に埋め込まれた Base64(3 通りのアラインメント)
		forms[fmt.Sprintf("b64@%d", off)] = []byte(base64.StdEncoding.EncodeToString(append([]byte("xyz"[:off]), append(secret.raw, "tail!"...)...)))
		forms[fmt.Sprintf("b64url@%d", off)] = []byte(base64.URLEncoding.EncodeToString(append([]byte("xyz"[:off]), append(secret.raw, "tail!"...)...)))
		forms[fmt.Sprintf("b64raw@%d", off)] = []byte(base64.RawStdEncoding.EncodeToString(append([]byte("xyz"[:off]), secret.raw...)))
	}
	for name, f := range forms {
		hay := append(append([]byte("前置き-\x00\x01-"), f...), "-後置き"...)
		if len(findLeaks(hay, []leakSecret{secret})) == 0 {
			t.Errorf("%s を検出できない", name)
		}
	}
	if hits := findLeaks([]byte("無関係なデータ"), []leakSecret{secret}); len(hits) != 0 {
		t.Errorf("誤検知: %v", hits)
	}
}

// ---- クライアント側の暗号(テスト用。サーバー本体には無い) ----

// seal は XChaCha20-Poly1305 で nonce(24) || 暗号文 を返す(長さは平文 + 40)。
func seal(t *testing.T, key, pt []byte) []byte {
	t.Helper()
	aead, err := chacha20poly1305.NewX(key)
	if err != nil {
		t.Fatal(err)
	}
	nonce := make([]byte, aead.NonceSize())
	rand.Read(nonce)
	return aead.Seal(nonce, nonce, pt, nil)
}

// sealedVK は個人金庫の鍵(32 バイト)を公開鍵 80 バイトの封筒(一時公開鍵 32 + AEAD 48)に包む(sealed box 相当の長さ)。
func sealedVK(t *testing.T, vk []byte) []byte {
	t.Helper()
	recip, _ := ecdh.X25519().GenerateKey(rand.Reader)
	eph, _ := ecdh.X25519().GenerateKey(rand.Reader)
	shared, err := eph.ECDH(recip.PublicKey())
	if err != nil {
		t.Fatal(err)
	}
	key := sha256.Sum256(shared)
	aead, _ := chacha20poly1305.NewX(key[:])
	return append(eph.PublicKey().Bytes(), aead.Seal(nil, make([]byte, aead.NonceSize()), vk, nil)...)
}

func kdf(label, secret string) []byte {
	h := sha256.Sum256([]byte("gk-noleak-test|" + label + "|" + secret))
	return h[:]
}

// ---- ダミー平文(ここで決める) ----

const (
	plMasterPW     = "NOLEAK-マスターパスワード-correct-horse-battery-7f3a9"
	plMasterPW2    = "NOLEAK-新マスターパスワード-staple-8c21d"
	plMasterPW3    = "NOLEAK-再設定マスターパスワード-gamma-3e90b"
	plSecretKey    = "A3-NOLEAKSK-4F9K2M-8QXZ7R-W5TPN-C6H2D"
	plRecovery     = "RC-NOLEAK-7QWER-T2YUI-9OPAS-D4FGH"
	plRecovery2    = "RC-NOLEAK2-ZXCVB-N8MQW-E3RTY-U6IOP"
	plMemberPW     = "NOLEAK-メンバーのパスワード-lima-5b7d1"
	plMemberSK     = "A3-NOLEAKMB-2B7C4D-9ZXQ1-L8MNP-T5RWY"
	plMemberRC     = "RC-NOLEAKMB-5HJKL-Q3ZXC-V7BNM-A9SDF"
	plVaultName    = "NOLEAK家族の共有金庫"
	plSharedVault  = "NOLEAK夫婦だけの共有の保管庫"
	plSharedItem   = "NOLEAK共有のアイテムの秘密"
	plSharedVault2 = "NOLEAK作り直した後の保管庫の名前"
	plItemName     = "NOLEAK銀行ログイン"
	plItemURL      = "https://nolealk-bank.example.invalid/login?user=nolealk"
	plItemUser     = "taro.nolealk@example.invalid"
	plItemPass     = "P@ssw0rd-NOLEAK-9d41c-ほげ"
	plItemName2    = "NOLEAK更新後のアイテム名"
	plItemPass2    = "P@ssw0rd-NOLEAK-rotated-77e2a"
	plItemNote     = "NOLEAKメモ: 暗証番号は 4729"
	plItemName3    = "NOLEAK削除予定のカード"
	plItemPass3    = "NOLEAK-card-1234-5678-9012"
	plMemberItem   = "NOLEAKメンバー用Wi-Fi パスワード wifi-NOLEAK-5566"
)

type itemPlain struct{ Name, URL, Username, Password, Note string }

func sealItem(t *testing.T, vk []byte, it itemPlain) []byte {
	t.Helper()
	b, _ := json.Marshal(it)
	return seal(t, vk, b)
}

// syncBuf はログ出力を溜めるバッファ(ハンドラは直列に書くが、念のためロックする)。
type syncBuf struct {
	mu sync.Mutex
	b  bytes.Buffer
}

func (s *syncBuf) Write(p []byte) (int, error) { s.mu.Lock(); defer s.mu.Unlock(); return s.b.Write(p) }
func (s *syncBuf) Bytes() []byte {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]byte(nil), s.b.Bytes()...)
}

// ---- シナリオ ----

type noleakEnv struct {
	*t16Env
	dbPath string
	logs   *syncBuf
	reqs   *syncBuf // サーバーに届いた全リクエストの本文(クライアントが本当に暗号化して送ったことの確認用)
}

func newNoleakEnv(t *testing.T) *noleakEnv {
	t.Helper()
	clock := &onbClock{}
	clock.now.Store(1_800_000_000)
	dataDir := t.TempDir()
	// バックアップに入る証明書・鍵・server_secret(起動時に作られるものの代わり)
	if _, _, err := ops.LoadOrCreateCert(dataDir, "192.0.2.10", time.Now()); err != nil {
		t.Fatal(err)
	}
	if _, err := ops.LoadOrCreateServerSecret(dataDir); err != nil {
		t.Fatal(err)
	}
	dbPath := filepath.Join(dataDir, "gilkaxa.db")
	st, err := store.Open(context.Background(), dbPath, store.Options{Clock: clock})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { st.Close() })
	// 本番の規約ハンドラ(許可リスト)ではなく素の JSON ハンドラ(Debug)で捕まえる。
	// 呼び出し箇所そのものが秘密を渡していないことを、伏せ字に頼らず確かめるため。
	logs := &syncBuf{}
	logger := slog.New(slog.NewJSONHandler(logs, &slog.HandlerOptions{Level: slog.LevelDebug}))
	a := auth.New(auth.Config{Store: st, Clock: clock, Logger: logger, RateLimit: 1_000_000})
	od := OnboardingDeps{
		Members: service.NewMemberService(st, clock), Invites: service.NewInviteService(st, clock, rand.Reader),
		Auth: a, Clock: clock, RedeemLimiter: auth.NewRateLimiter(1000, time.Minute, clock),
	}
	secret := bytes.Repeat([]byte{7}, 32)
	ed := EnrollDeps{Enroll: service.NewEnrollService(st, clock), Auth: a, Secret: secret, Clock: clock, Limits: bigLimits}
	ds := service.NewDeviceService(st)
	h := NewRouter(Deps{Proto: 2, MinProto: 1, ServerID: "srv-noleak", ServerVersion: "0.0.0-test", Logger: logger},
		InvitesModule(od), AdminMembersModule(od), AdminDevicesModule(ds, a), AdminStatusModule(ds, a),
		AuthEnrollModule(ed), MeModule(ed),
		ItemsModule(service.NewItemService(st), a, logger), SyncModule(service.NewSyncService(st), a, logger),
		VaultsModule(service.NewVaultService(st, clock), a, logger), RosterModule(service.NewRosterService(st), a),
		FamilyRecoveryModule(FamilyRecoveryDeps{Svc: service.NewFamilyRecoveryService(st, clock), Auth: a, Secret: secret, Clock: clock,
			Limits: FamilyRecoveryLimits{StartApprover: Limit{N: 10000}, AuthFail: Limit{N: 10000}, CollectIP: Limit{N: 10000}, CompleteIP: Limit{N: 10000}, CompleteFail: Limit{N: 10000}}}))
	reqs := &syncBuf{}
	rec := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		reqs.Write(body)
		reqs.Write([]byte(r.URL.String() + "\n")) // 招待トークンは URL に載る
		r.Body = io.NopCloser(bytes.NewReader(body))
		h.ServeHTTP(w, r)
	})
	return &noleakEnv{
		t16Env: &t16Env{onbEnv: &onbEnv{t: t, clock: clock, st: st, h: rec}, secret: secret},
		dbPath: dbPath, logs: logs, reqs: reqs,
	}
}

// 暗号化済みの登録内容(クライアントが作る形)を a.body に入れる。戻り値は漏れてはいけない秘密と、保存されるはずの値。
type enrolled struct {
	m        *t16Member
	secrets  []leakSecret
	stored   map[string][]byte // 陽性対照: DB にあるはずの値
	personal []byte            // 個人秘密鍵(平文)
	vk       []byte            // 個人金庫の鍵
	vaultID  string
}

func (e *noleakEnv) register(admin bool, pw, sk, rc, token string) *enrolled {
	t := e.t
	t.Helper()
	m := e.keyedActor(admin)
	en := &enrolled{m: m, stored: map[string][]byte{}}
	personalSK := make([]byte, 32)
	rand.Read(personalSK)
	vk := make([]byte, 32)
	rand.Read(vk)
	adminSeed := make([]byte, 32)
	rand.Read(adminSeed)
	en.personal, en.vk = personalSK, vk

	// パスワードと Secret Key から、暗号化鍵と認証鍵(Ed25519)を導出する(本物は Argon2id + HKDF)。
	wrapKey := kdf("wrap", pw+"|"+sk)
	m.authPriv = ed25519.NewKeyFromSeed(kdf("auth", pw+"|"+sk))
	m.recPriv = ed25519.NewKeyFromSeed(kdf("rc-auth", rc))
	rcKey := kdf("rc-wrap", rc)

	b := m.body
	b["account_auth_pk"] = b64s(m.authPriv.Public().(ed25519.PublicKey))
	b["recovery_auth_pk"] = b64s(m.recPriv.Public().(ed25519.PublicKey))
	b["e_wrap_personal_sk"] = b64s(seal(t, wrapKey, personalSK))
	if admin {
		b["admin_sign_wrap"] = b64s(seal(t, wrapKey, adminSeed))
		b["recovery_wrap"] = b64s(seal(t, rcKey, append(append([]byte(nil), personalSK...), adminSeed...)))
	} else {
		b["recovery_wrap"] = b64s(seal(t, rcKey, personalSK))
	}
	en.vaultID = m.body["personal_vault"].(map[string]any)["id"].(string)
	b["personal_vault"] = map[string]any{
		"id":         en.vaultID,
		"meta_blob":  b64s(seal(t, vk, []byte(`{"name":"`+plVaultName+`"}`))),
		"wrapped_vk": b64s(sealedVK(t, vk)),
	}

	en.secrets = []leakSecret{
		{"パスワード " + pw[:12], []byte(pw)}, {"SK " + sk[:12], []byte(sk)}, {"RC " + rc[:12], []byte(rc)},
		{"個人秘密鍵", personalSK}, {"金庫鍵 VK", vk}, {"管理者署名鍵の種", adminSeed},
		{"認証鍵の種", m.authPriv.Seed()}, {"RC 認証鍵の種", m.recPriv.Seed()}, {"端末署名鍵の種", m.priv.Seed()},
		{"wrap 鍵", wrapKey}, {"RC wrap 鍵", rcKey},
	}
	if token != "" {
		en.secrets = append(en.secrets, leakSecret{"招待トークン", []byte(token)})
	}
	for k, v := range map[string]string{"account_auth_pk": "account_auth_pk", "recovery_auth_pk": "recovery_auth_pk",
		"e_wrap_personal_sk": "e_wrap_personal_sk", "recovery_wrap": "recovery_wrap", "kdf_salt": "kdf_salt"} {
		raw, _ := base64.StdEncoding.DecodeString(b[v].(string))
		en.stored[k] = raw
	}
	pv := b["personal_vault"].(map[string]any)
	for _, k := range []string{"meta_blob", "wrapped_vk"} {
		raw, _ := base64.StdEncoding.DecodeString(pv[k].(string))
		en.stored["vault."+k] = raw
	}
	dev := b["device"].(map[string]any)
	pk, _ := base64.StdEncoding.DecodeString(dev["sign_pk"].(string))
	en.stored["device.sign_pk"] = pk
	rec := e.redeem(m.onbActor, token, onbReq{})
	wantStatus(t, rec, 201, "")
	return en
}

func (e *noleakEnv) itemPut(en *enrolled, itemID string, base int64, it itemPlain) []byte {
	e.t.Helper()
	blob := sealItem(e.t, en.vk, it)
	body, _ := json.Marshal(map[string]any{"base_version": base, "blob": b64s(blob)})
	rec := e.send(en.m.priv, en.m.deviceID, "PUT", "/v1/vaults/"+en.vaultID+"/items/"+itemID, body, onbReq{})
	wantStatus(e.t, rec, 200, "")
	return blob
}

func (e *noleakEnv) itemDelete(en *enrolled, itemID string, base int64) {
	e.t.Helper()
	rec := e.send(en.m.priv, en.m.deviceID, "DELETE", fmt.Sprintf("/v1/vaults/%s/items/%s?base_version=%d", en.vaultID, itemID, base), nil, onbReq{})
	wantStatus(e.t, rec, 200, "")
}

// dumpFiles は dir 直下の全ファイル(再帰)の内容を連結して返す。名前は検査の説明用。
func dumpFiles(t *testing.T, dir string) (map[string][]byte, []byte) {
	t.Helper()
	files := map[string][]byte{}
	var all []byte
	err := filepath.WalkDir(dir, func(p string, d os.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if d.IsDir() {
			return nil
		}
		b, err := os.ReadFile(p)
		if err != nil {
			return err
		}
		files[p] = b
		all = append(all, b...)
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	return files, all
}

func TestNoPlaintextInDBLogsBackupsAndTemp(t *testing.T) {
	ctx := context.Background()
	// 暗号化中の一時ファイルを含め、取りこぼしが無いようプロセスの一時領域をテスト専用にする。
	tmp := t.TempDir()
	t.Setenv("TMPDIR", tmp)

	e := newNoleakEnv(t)
	if _, err := ops.EnsureServerID(ctx, e.st, 1); err != nil { // 起動時に main がやる meta(server_id)の用意
		t.Fatal(err)
	}

	// 1. 管理者の登録(redeem。初回招待)
	boot, issued, err := ops.IssueBootstrapInvite(ctx, e.st, e.clock.Now(), rand.Reader)
	if err != nil || !issued {
		t.Fatalf("bootstrap: %v %v", issued, err)
	}
	admin := e.register(true, plMasterPW, plSecretKey, plRecovery, boot)
	// 2. メンバーの招待 → redeem → 承認
	memTok := e.memberInvite(admin.m.onbActor)
	member := e.register(false, plMemberPW, plMemberSK, plMemberRC, memTok)
	wantStatus(t, e.signed(admin.m.onbActor, "/v1/admin/members/"+member.m.memberID+"/approve", map[string]string{"approval_sig": rb64(64)}), 200, "")

	// 3. アイテムの PUT(新規・更新)と DELETE
	item1, item2, mItem := t17ItemID(1), t17ItemID(2), t17ItemID(3)
	blob1v1 := e.itemPut(admin, item1, 0, itemPlain{plItemName, plItemURL, plItemUser, plItemPass, plItemNote})
	blob1v2 := e.itemPut(admin, item1, 1, itemPlain{plItemName2, plItemURL, plItemUser, plItemPass2, plItemNote})
	e.itemPut(admin, item2, 0, itemPlain{Name: plItemName3, Password: plItemPass3})
	e.itemDelete(admin, item2, 1)
	blobM := e.itemPut(member, mItem, 0, itemPlain{Name: plMemberItem, Password: plMemberItem})

	// 3b. 共有の保管庫(ADR-020): メンバーが作り、名前(meta)もアイテムも暗号文だけを送る。管理者は選ばれていない。
	p2 := onbReq{proto: 2}
	sharedVault, sharedItem := "aaaaaaaa-0000-4000-8000-0000000000f1", t17ItemID(4)
	sharedVK := make([]byte, 32)
	rand.Read(sharedVK)
	sharedMeta := seal(t, sharedVK, []byte(`{"name":"`+plSharedVault+`"}`))
	sharedWrap := make([]byte, WrappedVKV2Len) // 送り主つきの包み(crypto_box)の代わり。長さだけ同じ
	rand.Read(sharedWrap)
	mkVault, _ := json.Marshal(map[string]any{"id": sharedVault, "meta_blob": b64s(sharedMeta), "wrapped_vk": b64s(sharedWrap)})
	wantStatus(t, e.send(member.m.priv, member.m.deviceID, "POST", "/v1/vaults", mkVault, p2), 201, "")
	sharedBlob := sealItem(t, sharedVK, itemPlain{Name: plSharedItem, Password: plSharedItem})
	putShared, _ := json.Marshal(map[string]any{"base_version": 0, "blob": b64s(sharedBlob), "key_generation": 1})
	wantStatus(t, e.send(member.m.priv, member.m.deviceID, "PUT", "/v1/vaults/"+sharedVault+"/items/"+sharedItem, putShared, p2), 200, "")
	// 選ばれていない人(管理者を含む)は、共有の保管庫の版も包みも、他人の個人の保管庫も取れない
	for _, path := range []string{"/v1/vaults/" + sharedVault + "/items", "/v1/vaults/" + sharedVault + "/items/" + sharedItem + "/versions",
		"/v1/vaults/" + member.vaultID + "/items", "/v1/vaults/" + member.vaultID + "/items/" + mItem + "/versions"} {
		wantStatus(t, e.send(admin.m.priv, admin.m.deviceID, "GET", path, nil, p2), 403, "not_member")
	}
	adminSync := e.send(admin.m.priv, admin.m.deviceID, "GET", "/v1/sync?since=0&limit=1000", nil, p2)
	wantStatus(t, adminSync, 200, "")
	for name, v := range map[string][]byte{"共有の保管庫の meta": sharedMeta, "共有の保管庫の包み": sharedWrap, "共有のアイテム": sharedBlob,
		"メンバーの個人のアイテム": blobM, "メンバーの個人の保管庫の包み": member.stored["vault.wrapped_vk"]} {
		if strings.Contains(adminSync.Body.String(), b64s(v)) {
			t.Fatalf("管理者の同期に %s が含まれる", name)
		}
	}
	if strings.Contains(adminSync.Body.String(), sharedVault) || strings.Contains(adminSync.Body.String(), member.vaultID) {
		t.Fatal("管理者の同期に他人の保管庫の ID が含まれる")
	}
	// 作った本人には届く(検査が空振りでない)。版 1 の端末には共有の保管庫を見せない
	memberSync := e.send(member.m.priv, member.m.deviceID, "GET", "/v1/sync?since=0&limit=1000", nil, p2)
	if memberSync.Code != 200 || !strings.Contains(memberSync.Body.String(), b64s(sharedBlob)) || !strings.Contains(memberSync.Body.String(), b64s(sharedWrap)) {
		t.Fatalf("作った本人の同期に共有の保管庫が無い: %d", memberSync.Code)
	}
	if old := e.send(member.m.priv, member.m.deviceID, "GET", "/v1/sync?since=0&limit=1000", nil, onbReq{}); old.Code != 200 || strings.Contains(old.Body.String(), sharedVault) {
		t.Fatalf("版 1 の同期に共有の保管庫が出た: %d", old.Code)
	}

	// 3c. 鍵の作り直し(新しい世代の鍵で封じ直した保管庫名を送る)と、名簿(公開鍵・状態・表示名だけ。秘密は入らない)
	sharedVK2 := make([]byte, 32)
	rand.Read(sharedVK2)
	sharedMeta2 := seal(t, sharedVK2, []byte(`{"name":"`+plSharedVault2+`"}`))
	sharedWrap2 := make([]byte, WrappedVKV2Len)
	rand.Read(sharedWrap2)
	rotateBody, _ := json.Marshal(map[string]any{"from_generation": 1, "meta_blob": b64s(sharedMeta2),
		"key_wraps": []map[string]string{{"member_id": member.m.memberID, "wrapped_vk": b64s(sharedWrap2)}}})
	wantStatus(t, e.send(member.m.priv, member.m.deviceID, "POST", "/v1/vaults/"+sharedVault+"/rotate", rotateBody, p2), 200, "")
	wantStatus(t, e.send(admin.m.priv, admin.m.deviceID, "PUT", "/v1/admin/roster",
		[]byte(t121RosterOf(t, e.st, 1, 1, admin.m.memberID, member.m.memberID)), p2), 200, "")
	wantStatus(t, e.send(member.m.priv, member.m.deviceID, "GET", "/v1/members", nil, p2), 200, "")

	// 4. 同期
	rec := e.send(admin.m.priv, admin.m.deviceID, "GET", "/v1/sync?since=0", nil, onbReq{})
	if rec.Code != 200 {
		t.Fatalf("sync: %d %s\nlogs: %s", rec.Code, rec.Body.String(), e.logs.Bytes())
	}
	if !strings.Contains(rec.Body.String(), b64s(blob1v2)) {
		t.Fatalf("sync が暗号文をそのまま返していない: %s", rec.Body.String())
	}

	// 5. 新端末の登録 → 復旧(新しい資格情報)→ 資格情報の変更(復旧コードの再発行つき)
	wantStatus(t, e.enroll(member.m, e.newDev(), member.m.authPriv), 200, "")
	newAuthSeed := kdf("auth", plMasterPW2)
	nc := newCreds{salt: rb64(16), pub: ed25519.NewKeyFromSeed(newAuthSeed).Public().(ed25519.PublicKey), priv: ed25519.NewKeyFromSeed(newAuthSeed)}
	nc.ewrap = b64s(seal(t, kdf("wrap", plMasterPW2), member.personal))
	wantStatus(t, e.recoverWith(member.m, e.newDev(), nc, member.m.recPriv), 200, "")

	nc3Seed := kdf("auth", plMasterPW3)
	nc3 := newCreds{salt: rb64(16), pub: ed25519.NewKeyFromSeed(nc3Seed).Public().(ed25519.PublicKey), priv: ed25519.NewKeyFromSeed(nc3Seed)}
	nc3.ewrap = b64s(seal(t, kdf("wrap", plMasterPW3), member.personal))
	rc2Priv := ed25519.NewKeyFromSeed(kdf("rc-auth", plRecovery2))
	recBody := map[string]string{
		"recovery_wrap":    b64s(seal(t, kdf("rc-wrap", plRecovery2), member.personal)),
		"recovery_auth_pk": b64s(rc2Priv.Public().(ed25519.PublicKey)),
	}
	wantStatus(t, e.put(member.m, credChangeBody(member.m, member.m.deviceID, &nc3, recBody, nc.priv)), 200, "")
	wantStatus(t, e.signed(admin.m.onbActor, "/v1/admin/status", nil), 405, "") // 経路の存在確認(GET 専用)
	wantStatus(t, e.send(admin.m.priv, admin.m.deviceID, "GET", "/v1/admin/status", nil, onbReq{}), 200, "")

	// 5b. 家族リカバリー(ADR-004 改訂): 設定 → 要求の開始 → 状態 → 48 時間後の受け取り。
	// サーバーの断片(平文で届く)は server_secret 由来の鍵で封じて保存し、DB・ログ・バックアップに平文を残さない。
	// 設定・状態・同期・管理状態の応答には、断片・封筒・資格情報を出さない(出るのは承認者自身の断片と、受け取りの封だけ)。
	frShareSrv := make([]byte, 32) // サーバーの断片(平文)
	rand.Read(frShareSrv)
	frApproverShare, frHandoff, frWrap := make([]byte, recoveryApproverShareLen), make([]byte, recoveryHandoffShareLen), make([]byte, 72)
	rand.Read(frApproverShare) // 承認者宛ての封(暗号文)
	rand.Read(frHandoff)       // 新しい端末宛ての封(暗号文)
	rand.Read(frWrap)          // 封筒(RS で封じた個人秘密鍵。暗号文)
	frAuthSeed := kdf("fr-auth", plMemberRC)
	frAuthPK := ed25519.NewKeyFromSeed(frAuthSeed).Public().(ed25519.PublicKey)
	frEph, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	frCfg := map[string]any{"version": 1, "approver_member_id": admin.m.memberID, "share_srv": b64s(frShareSrv),
		"approver_share": b64s(frApproverShare), "family_wrap": b64s(frWrap), "family_auth_pk": b64s(frAuthPK)}
	frCfg["current_auth_sig"] = b64s(ed25519.Sign(nc3.priv, auth.FamilyConfigMessage(member.m.memberID, member.m.deviceID, 1, admin.m.memberID,
		b64s(frShareSrv), b64s(frApproverShare), b64s(frWrap), b64s(frAuthPK))))
	frCfgBody, _ := json.Marshal(frCfg)
	const frReqID = "dddddddd-0000-4000-8000-0000000000c1"
	frStart, _ := json.Marshal(map[string]any{"id": frReqID, "member_id": member.m.memberID,
		"ephemeral_pk": b64s(frEph.PublicKey().Bytes()), "handoff_share": b64s(frHandoff)})
	var frResponses [][]byte // 受け取り以外の応答(断片・封筒が出てはいけない)
	frCall := func(en *enrolled, method, path string, body []byte, want int) *httptest.ResponseRecorder {
		t.Helper()
		rec := e.send(en.m.priv, en.m.deviceID, method, path, body, p2)
		wantStatus(t, rec, want, "")
		frResponses = append(frResponses, rec.Body.Bytes())
		return rec
	}
	frCall(member, "PUT", "/v1/recovery/config", frCfgBody, 200)
	// 陽性対照: 預かった暗号文は DB にあり、サーバーの断片の平文は無い(設定は後の家族の削除で消えるので、ここで確かめる)
	_, frLive := dumpFiles(t, filepath.Dir(e.dbPath))
	for name, v := range map[string][]byte{"承認者宛ての封": frApproverShare, "封筒": frWrap, "family_auth_pk": frAuthPK} {
		if !bytes.Contains(frLive, v) {
			t.Errorf("陽性対照: 家族リカバリーの %s が DB に無い", name)
		}
	}
	if hits := findLeaks(frLive, []leakSecret{{"サーバーの断片", frShareSrv}}); len(hits) != 0 {
		t.Errorf("設定の直後の DB にサーバーの断片が平文: %v", hits)
	}
	frCall(member, "GET", "/v1/recovery/config", nil, 200)
	approverView := e.send(admin.m.priv, admin.m.deviceID, "GET", "/v1/recovery/config", nil, p2)
	wantStatus(t, approverView, 200, "")
	if !strings.Contains(approverView.Body.String(), b64s(frApproverShare)) { // 承認者は自分宛ての封だけを受け取る
		t.Fatal("承認者の設定の応答に、自分宛ての封が無い")
	}
	for name, v := range map[string][]byte{"サーバーの断片": frShareSrv, "封筒": frWrap} {
		if strings.Contains(approverView.Body.String(), b64s(v)) {
			t.Fatalf("承認者の設定の応答に %s が含まれる", name)
		}
	}
	frCall(admin, "POST", "/v1/recovery/requests", frStart, 201)
	frCall(member, "GET", "/v1/recovery/status", nil, 200)
	frCall(admin, "GET", "/v1/recovery/status", nil, 200)
	frCall(member, "GET", "/v1/sync?since=0&limit=1000", nil, 200)
	frCall(admin, "GET", "/v1/admin/status", nil, 200)
	e.clock.advance(48 * time.Hour)
	collectReq := httptest.NewRequest("POST", "/v1/recovery/requests/"+frReqID+"/collect", nil)
	collectReq.Header.Set(auth.HeaderProto, "2")
	collected := httptest.NewRecorder()
	e.h.ServeHTTP(collected, collectReq)
	wantStatus(t, collected, 200, "")
	// 受け取りは、新しい端末宛ての封と封筒を返す(陽性対照)。サーバーの断片は一時公開鍵宛てに封じてあり、平文では出ない
	if !strings.Contains(collected.Body.String(), b64s(frHandoff)) || !strings.Contains(collected.Body.String(), b64s(frWrap)) {
		t.Fatalf("受け取りの応答に封・封筒が無い: %s", collected.Body.String())
	}
	frCall(member, "GET", "/v1/recovery/status", nil, 200)
	frPlain := []leakSecret{{"サーバーの断片", frShareSrv}, {"K_fr_auth の種", frAuthSeed}, {"要求の一時秘密鍵", frEph.Bytes()}}
	if hits := findLeaks(collected.Body.Bytes(), frPlain); len(hits) != 0 {
		t.Errorf("受け取りの応答に平文: %v", hits)
	}
	for _, body := range frResponses {
		for name, v := range map[string][]byte{"サーバーの断片": frShareSrv, "承認者宛ての封": frApproverShare, "新しい端末宛ての封": frHandoff,
			"封筒": frWrap, "family_auth_pk": frAuthPK, "資格情報 e_wrap_personal_sk": mustB64(t, nc3.ewrap), "資格情報 recovery_wrap": mustB64(t, recBody["recovery_wrap"])} {
			if bytes.Contains(body, []byte(b64s(v))) {
				t.Errorf("家族リカバリーの応答に %s が含まれる: %s", name, body)
			}
		}
	}

	// 6. 家族の削除(名簿つき。最後に行う。以後そのメンバーの要求は 403)
	disableBody := `{"roster":` + t121RosterOf(t, e.st, 2, 2, admin.m.memberID, member.m.memberID+":disabled") + `}`
	wantStatus(t, e.send(admin.m.priv, admin.m.deviceID, "POST", "/v1/admin/members/"+member.m.memberID+"/disable", []byte(disableBody), p2), 200, "")
	wantStatus(t, e.send(member.m.priv, member.m.deviceID, "GET", "/v1/sync?since=0", nil, p2), 403, "member_disabled")

	// 漏れてはいけない秘密の全体(登録時の導出値 + 後から作った値)
	secrets := append(append([]leakSecret(nil), admin.secrets...), member.secrets...)
	secrets = append(secrets,
		leakSecret{"新パスワード", []byte(plMasterPW2)}, leakSecret{"再設定パスワード", []byte(plMasterPW3)},
		leakSecret{"新 RC", []byte(plRecovery2)}, leakSecret{"新認証鍵の種", newAuthSeed}, leakSecret{"再設定認証鍵の種", nc3Seed},
		leakSecret{"新 RC 認証鍵の種", rc2Priv.Seed()},
		leakSecret{"新 wrap 鍵", kdf("wrap", plMasterPW2)}, leakSecret{"再設定 wrap 鍵", kdf("wrap", plMasterPW3)},
		leakSecret{"新 RC wrap 鍵", kdf("rc-wrap", plRecovery2)},
	)
	secrets = append(secrets, leakSecret{"共有の保管庫の鍵 VK", sharedVK}, leakSecret{"作り直した共有の保管庫の鍵 VK", sharedVK2},
		leakSecret{"平文 作り直した保管庫名", []byte(plSharedVault2)})
	// 家族リカバリー: サーバーの断片は平文で届く(仕様)ので、リクエストの検査(forReq)からは除く。DB・ログ・バックアップには残さない
	secrets = append(secrets, leakSecret{"K_fr_auth の種", frAuthSeed}, leakSecret{"要求の一時秘密鍵", frEph.Bytes()},
		leakSecret{"家族リカバリーのサーバーの断片", frShareSrv})
	for _, s := range []string{plVaultName, plItemName, plItemURL, plItemUser, plItemPass, plItemNote,
		plItemName2, plItemPass2, plItemName3, plItemPass3, plMemberItem, plSharedVault, plSharedItem} {
		secrets = append(secrets, leakSecret{"平文 " + s[:10], []byte(s)})
	}

	// 検査の前提: クライアントは本当に暗号化して送っている(サーバーに届いた全リクエストに平文が無い)
	// (招待トークンだけは redeem の URL に載る仕様なので除く。サーバーは保存せず(ハッシュのみ)ログにも出さない。)
	var forReq []leakSecret
	for _, s := range secrets {
		if s.label != "招待トークン" && s.label != "家族リカバリーのサーバーの断片" {
			forReq = append(forReq, s)
		}
	}
	if hits := findLeaks(e.reqs.Bytes(), forReq); len(hits) != 0 {
		t.Fatalf("テスト側の暗号化が不十分(リクエストに平文): %v", hits)
	}

	// 6. バックアップ(age 暗号化)。保存先は検査対象にする。
	ident, _ := age.GenerateX25519Identity()
	backupDir := filepath.Join(tmp, "backups")
	res, err := ops.RunBackup(ctx, e.st, e.clock, ops.BackupConfig{Dir: backupDir}, ident.Recipient().String())
	if err != nil {
		t.Fatalf("RunBackup: %v", err)
	}

	// --- 検査 A: DB ファイル(本体 / -wal / -shm。稼働中の状態) ---
	dbDir := filepath.Dir(e.dbPath)
	files, live := dumpFiles(t, dbDir)
	for _, suffix := range []string{"", "-wal", "-shm"} {
		if _, ok := files[e.dbPath+suffix]; !ok {
			t.Errorf("DB の %q が無い(WAL 稼働中の検査になっていない)", "gilkaxa.db"+suffix)
		}
	}
	if hits := findLeaks(live, secrets); len(hits) != 0 {
		t.Errorf("DB(本体・wal・shm)に平文: %v", hits)
	}
	// 陽性対照: 実際に保存されるはずの暗号文・公開鍵が DB にある(検査が空振りでない)
	pos := map[string][]byte{"item1 v1 blob": blob1v1, "item1 v2 blob": blob1v2, "member item blob": blobM,
		// 共有の保管庫の meta は作り直しで置き換わり、メンバー宛ての包みは家族の削除で消える(届いたことは上の同期で確かめた)
		"作り直した共有の保管庫の meta": sharedMeta2, "共有のアイテム": sharedBlob}
	for who, en := range map[string]*enrolled{"admin": admin, "member": member} {
		for k, v := range en.stored {
			pos[who+"."+k] = v
		}
	}
	pos["member.e_wrap_personal_sk(最新)"] = mustB64(t, nc3.ewrap)
	pos["member.account_auth_pk(最新)"] = nc3.pub
	pos["member.recovery_wrap(最新)"] = mustB64(t, recBody["recovery_wrap"])
	pos["member.recovery_auth_pk(最新)"] = rc2Priv.Public().(ed25519.PublicKey)
	pos["member.kdf_salt(最新)"] = mustB64(t, nc3.salt)
	for name, v := range pos {
		if !bytes.Contains(live, v) {
			t.Errorf("陽性対照: %s が DB に無い(保存されていない or 検査が空振り)", name)
		}
	}

	// --- 検査 B: バックアップ(age 暗号化)と平文スナップショットの一時ディレクトリ ---
	bfiles, ball := dumpFiles(t, backupDir)
	if len(bfiles) != 1 || !strings.HasSuffix(res.Path, ".tar.age") {
		t.Errorf("バックアップ先のファイル: %d 個 %v(暗号化ファイル 1 個だけのはず)", len(bfiles), keys(bfiles))
	}
	ents, _ := os.ReadDir(backupDir)
	for _, ent := range ents {
		if strings.HasPrefix(ent.Name(), ".tmp-") || !strings.HasSuffix(ent.Name(), ".tar.age") {
			t.Errorf("平文スナップショットの一時物が残っている: %s", ent.Name())
		}
	}
	if hits := findLeaks(ball, secrets); len(hits) != 0 {
		t.Errorf("バックアップファイルに平文: %v", hits)
	}
	// バックアップには証明書の鍵と server_secret も入る(FR-012)。暗号化ファイルにそのバイト列が現れない。
	keyPEM, err := os.ReadFile(filepath.Join(filepath.Dir(e.dbPath), "key.pem"))
	if err != nil {
		t.Fatal(err)
	}
	srvSecret, err := os.ReadFile(filepath.Join(filepath.Dir(e.dbPath), ops.ServerSecretFile))
	if err != nil {
		t.Fatal(err)
	}
	keyLeaks := []leakSecret{{"TLS 秘密鍵(PEM)", keyPEM}, {"server_secret", srvSecret}}
	if hits := findLeaks(ball, keyLeaks); len(hits) != 0 {
		t.Errorf("バックアップファイルに TLS 秘密鍵 / server_secret が平文: %v", hits)
	}
	if bytes.Contains(ball, []byte("SQLite format 3")) {
		t.Error("バックアップが平文の SQLite のまま(age の暗号化が効いていない)")
	}
	// 陽性対照: 復号した DB には暗号文と公開鍵があり、平文は無い(中身を検査できている)
	f, err := os.Open(res.Path)
	if err != nil {
		t.Fatal(err)
	}
	dr, err := age.Decrypt(f, ident)
	if err != nil {
		t.Fatalf("バックアップを復号できない: %v", err)
	}
	// 復号結果は tar(DB・cert.pem・key.pem・server_secret)。陽性対照: 鍵と server_secret は復号した中身にある。
	tr := tar.NewReader(dr)
	entries := map[string][]byte{}
	for {
		h, err := tr.Next()
		if err == io.EOF {
			break
		}
		if err != nil {
			t.Fatalf("復号結果が tar として読めない: %v", err)
		}
		entries[h.Name], _ = io.ReadAll(tr)
	}
	f.Close()
	if len(entries) != 4 {
		t.Errorf("バックアップの中身 = %d 個(DB・cert.pem・key.pem・server_secret の 4 個のはず)", len(entries))
	}
	if !bytes.Equal(entries["key.pem"], keyPEM) || !bytes.Equal(entries[ops.ServerSecretFile], srvSecret) {
		t.Error("陽性対照: 復号した中身に TLS 秘密鍵 / server_secret が無い")
	}
	plainDB := entries["gilkaxa.db"]
	if !bytes.HasPrefix(plainDB, []byte("SQLite format 3")) {
		t.Fatal("復号結果が SQLite でない")
	}
	for name, v := range pos {
		if strings.HasPrefix(name, "member.") && !strings.Contains(name, "(最新)") && name != "member.device.sign_pk" &&
			!strings.HasPrefix(name, "member.vault.") {
			continue // 資格情報の登録時の値は、復旧・変更で置き換わるため VACUUM したバックアップには無い(WAL の旧ページには残り得る)
		}
		if !bytes.Contains(plainDB, v) {
			t.Errorf("陽性対照: %s が復号したバックアップに無い", name)
		}
	}
	if hits := findLeaks(plainDB, secrets); len(hits) != 0 {
		t.Errorf("復号したバックアップに平文: %v", hits)
	}
	// プロセスの一時領域(TMPDIR)にも、バックアップ以外の平文の残骸が無い
	if _, all := dumpFiles(t, tmp); len(findLeaks(all, secrets)) != 0 {
		t.Errorf("一時領域に平文: %v", findLeaks(all, secrets))
	}

	// --- 検査 C: サーバーのログ ---
	// ストアを閉じた状態で署名付きリクエストを送り、実コードのエラーログ(auth: store error)を出させる(ログの陽性対照)。
	e.st.Close()
	if rec := e.send(admin.m.priv, admin.m.deviceID, "GET", "/v1/sync?since=0", nil, onbReq{}); rec.Code < 500 {
		t.Fatalf("閉じたストアで 5xx にならない: %d", rec.Code)
	}
	logs := e.logs.Bytes()
	if !bytes.Contains(logs, []byte("auth: store error")) {
		t.Fatalf("陽性対照: エラーログが出ていない(ログの検査が空振り): %q", logs)
	}
	if hits := findLeaks(logs, secrets); len(hits) != 0 {
		t.Errorf("ログに平文: %v\n%s", hits, logs)
	}
	// 出たログの全キーが許可リストにあること(規約。ops/logging.go)
	for _, line := range bytes.Split(bytes.TrimSpace(logs), []byte("\n")) {
		var m map[string]any
		if err := json.Unmarshal(line, &m); err != nil {
			t.Fatalf("ログが JSON でない: %q", line)
		}
		for _, k := range flatKeys("", m) {
			if !ops.IsLogKeyAllowed(k) {
				t.Errorf("許可リストにないログキー %q: %s", k, line)
			}
		}
	}

	// --- 検査 A'(閉じた後の DB ファイル。チェックポイント後の本体) ---
	_, closed := dumpFiles(t, dbDir)
	if hits := findLeaks(closed, secrets); len(hits) != 0 {
		t.Errorf("閉じた後の DB に平文: %v", hits)
	}
	if !bytes.Contains(closed, blob1v2) {
		t.Error("陽性対照: 閉じた後の DB に暗号文が無い")
	}
}

func keys[V any](m map[string]V) []string {
	var out []string
	for k := range m {
		out = append(out, filepath.Base(k))
	}
	return out
}

// flatKeys は JSON オブジェクトのキーを "グループ.キー" の完全パスで列挙する(葉のみ)。
func flatKeys(prefix string, m map[string]any) []string {
	var out []string
	for k, v := range m {
		p := k
		if prefix != "" {
			p = prefix + "." + k
		}
		if sub, ok := v.(map[string]any); ok {
			out = append(out, flatKeys(p, sub)...)
		} else {
			out = append(out, p)
		}
	}
	return out
}

// 既存のログ呼び出し(設定ログ・バックアップ・削除ジョブ)が許可リストの範囲内であること。
// 実際の呼び出しは cmd/gilkaxad にあるため、ここでは規約ハンドラが想定の属性を落とさないことだけを確認する。
func TestLoggerKeepsExistingCallSiteKeys(t *testing.T) {
	for _, k := range []string{"err", "method", "endpoint", "server_id", "addr", "tls", "count", "created", "spki_sha256_base64",
		"dir", "interval", "file", "removed", "saved", "item_versions", "nonces", "ops_events", "config.public_host"} {
		if !ops.IsLogKeyAllowed(k) {
			t.Errorf("既存のログキー %q が許可リストにない", k)
		}
	}
}

// ---- 依存の検査(ARCH §3.3) ----

// サーバーに libsodium のバインディングや golang.org/x/crypto/nacl を入れない。go list -m all は
// モジュール単位(x/crypto 自体は age が使うため入る)なので、パッケージ単位の go list -deps で確かめる。
func TestNoNaClOrLibsodiumInDeps(t *testing.T) {
	if _, err := exec.LookPath("go"); err != nil {
		t.Skip("go コマンドが無い")
	}
	// -buildvcs=false: ./... に main パッケージが入ると git を呼ぶ。CI はリポジトリの持ち主(ランナー)と
	// コンテナの root が違い、git が拒否して exit 128 になる(依存の検査に VCS の情報は要らない)。
	for _, args := range [][]string{{"list", "-buildvcs=false", "-deps", "./..."}, {"list", "-buildvcs=false", "-deps", "-test", "./..."}} {
		cmd := exec.Command("go", args...)
		cmd.Dir = "../.." // server/(モジュールルート)
		out, err := cmd.CombinedOutput()
		if err != nil {
			t.Fatalf("go %s: %v\n%s", strings.Join(args, " "), err, out)
		}
		pkgs := strings.Fields(string(out))
		if len(pkgs) < 20 {
			t.Fatalf("依存が少なすぎる(検査が空振り): %d 個", len(pkgs))
		}
		var sawX bool
		for _, p := range pkgs {
			if strings.HasPrefix(p, "golang.org/x/crypto/") {
				sawX = true // 陽性対照: x/crypto 自体は(chacha20poly1305 など)入っている
			}
			lp := strings.ToLower(p)
			// nacl は、匿名の封(box と、box が中で使う secretbox)だけを許す。使ってよい場所は下の検査が確かめる
			if p == "golang.org/x/crypto/nacl/box" || p == "golang.org/x/crypto/nacl/secretbox" {
				continue
			}
			if strings.HasPrefix(p, "golang.org/x/crypto/nacl") || strings.Contains(lp, "libsodium") || strings.Contains(lp, "sodium") {
				t.Errorf("go %s: 禁止の依存 %s(ARCH §3.3)", strings.Join(args, " "), p)
			}
		}
		if !sawX {
			t.Errorf("go %s: x/crypto が見つからない(検査が空振り)", strings.Join(args, " "))
		}
	}
	naclSourceRule(t)
}

// naclSourceRule は、サーバーのソースで NaCl を使ってよい範囲を確かめる(2026-12-25 人間の決定 I-1):
//   - 本体(_test.go 以外)で golang.org/x/crypto/nacl/ を import してよいのは internal/auth/family_seal.go だけ
//   - そのファイルは封じるだけ(box.SealAnonymous)。開く側(Open 系)・鍵の生成・secretbox を書かない
//   - テストで開く側を使ってよいのは、封を開いて確かめる 2 つのテストファイルだけ
func naclSourceRule(t *testing.T) {
	t.Helper()
	naclImportPrefix := `"golang.org/x/crypto/` + `nacl/`
	const sealFile = "internal/auth/family_seal.go"
	allowedTests := map[string]bool{"internal/api/recovery_family_test.go": true, "internal/auth/family_recovery_test.go": true}
	root := "../.."
	sawSeal := false
	err := filepath.WalkDir(root, func(path string, d fs.DirEntry, err error) error {
		if err != nil || d.IsDir() || !strings.HasSuffix(path, ".go") {
			return err
		}
		rel, _ := filepath.Rel(root, path)
		rel = filepath.ToSlash(rel)
		raw, err := os.ReadFile(path)
		if err != nil {
			return err
		}
		// コメントを除いた行だけを見る(説明の文に Open などの語が出るため)
		var code []string
		imports := false
		for _, line := range strings.Split(string(raw), "\n") {
			c, _, _ := strings.Cut(line, "//")
			code = append(code, c)
			if strings.HasPrefix(strings.TrimSpace(c), naclImportPrefix) {
				imports = true
			}
		}
		src := strings.Join(code, "\n")
		switch {
		case rel == sealFile:
			sawSeal = true
			if !imports || strings.Count(src, "box.SealAnonymous(") != 1 ||
				strings.Count(src, "box.") != 1+strings.Count(src, "box.Overhead") {
				t.Errorf("%s: box は SealAnonymous(1 か所)と Overhead だけを使う", rel)
			}
			for _, banned := range []string{"Open", "secretbox", "GenerateKey", "Precompute"} {
				if strings.Contains(src, banned) {
					t.Errorf("%s: %q を書かない(サーバーは封じるだけ)", rel, banned)
				}
			}
		case imports && strings.HasSuffix(rel, "_test.go"):
			if !allowedTests[rel] {
				t.Errorf("%s: テストで NaCl を import してよいのは、封を開いて確かめるテストだけ", rel)
			}
		case imports:
			t.Errorf("%s: NaCl を import してよい本体のファイルは %s だけ(ARCH §3.3 の例外)", rel, sealFile)
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	if !sawSeal {
		t.Fatalf("%s が無い(検査が空振り)", sealFile)
	}
}

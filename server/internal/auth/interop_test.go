package auth

import (
	"bytes"
	"crypto/ed25519"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"testing"
)

// ---- 承認署名のベクタ(protocol/vectors/approve_signature.json。Kotlin の ApprovalMessage と同じ入力・期待値) ----

func approveMessage(memberID string, personalPK []byte) []byte {
	return append([]byte("GKX-APPROVE-v1\n"+memberID+"\n"), personalPK...)
}

func TestApproveSignatureVectors(t *testing.T) {
	var f struct {
		Vectors []struct {
			ID    string `json:"id"`
			Input struct {
				MemberID   string `json:"member_id"`
				PersonalPK string `json:"personal_pk_hex"`
				AdminSeed  string `json:"admin_sign_seed_hex"`
			} `json:"input"`
			Expected struct {
				MessageHex string `json:"message_hex"`
				AdminPK    string `json:"admin_sign_pk_hex"`
				SigHex     string `json:"signature_hex"`
				SigB64     string `json:"signature_b64"`
				Verifies   bool   `json:"signature_verifies"`
			} `json:"expected"`
		} `json:"vectors"`
	}
	readVectors(t, "approve_signature.json", &f)
	if len(f.Vectors) != 10 {
		t.Fatalf("ベクタ数 %d(10 件のはず)", len(f.Vectors))
	}
	pos := 0
	for _, v := range f.Vectors {
		t.Run(v.ID, func(t *testing.T) {
			pk, _ := hex.DecodeString(v.Input.PersonalPK)
			seed, _ := hex.DecodeString(v.Input.AdminSeed)
			adminPK, _ := hex.DecodeString(v.Expected.AdminPK)
			sig, _ := hex.DecodeString(v.Expected.SigHex)
			msg := approveMessage(v.Input.MemberID, pk)
			if hex.EncodeToString(msg) != v.Expected.MessageHex {
				t.Fatalf("署名対象が違う: %x", msg)
			}
			if got := ed25519.NewKeyFromSeed(seed).Public().(ed25519.PublicKey); !bytes.Equal(got, adminPK) {
				t.Fatal("管理者公開鍵が違う")
			}
			if base64.StdEncoding.EncodeToString(sig) != v.Expected.SigB64 {
				t.Fatal("signature_b64 が違う")
			}
			if got := VerifyRequest(adminPK, msg, sig); got != v.Expected.Verifies {
				t.Fatalf("検証結果 %v, want %v", got, v.Expected.Verifies)
			}
			if v.Expected.Verifies {
				pos++
				if !bytes.Equal(ed25519.Sign(ed25519.NewKeyFromSeed(seed), msg), sig) {
					t.Fatal("Ed25519 は決定論: 同じ種で署名し直すと一致するはず")
				}
			}
		})
	}
	if pos != 3 {
		t.Fatalf("正例 %d 件(3 件のはず)", pos)
	}
}

// ---- Kotlin ↔ Go の署名の相互確認(make interop-test が emit → Kotlin → verify の順に呼ぶ) ----
//
// GKX_INTEROP_DIR(書き込める作業ディレクトリ)と GKX_INTEROP_PHASE(emit / verify)が無いときは Skip する。
// 鍵・時刻・nonce はすべて固定(決定論)。Go は go_signatures.json を作り、Kotlin が検証する。
// Kotlin は kotlin_signatures.json を作り、verify フェーズで Go が検証する。

const (
	interopGoFile     = "go_signatures.json"
	interopKotlinFile = "kotlin_signatures.json"
)

type interopCase struct {
	ID   string `json:"id"`
	Kind string `json:"kind"` // request / enroll / approve
	// request
	Method   string `json:"method,omitempty"`
	Path     string `json:"path_and_query,omitempty"`
	BodyB64  string `json:"body_b64"`
	Ts       int64  `json:"ts,omitempty"`
	Nonce    string `json:"nonce_b64,omitempty"`
	Proto    int64  `json:"proto,omitempty"`
	DeviceID string `json:"device_id,omitempty"`
	CanonHex string `json:"canonical_hex,omitempty"`
	// request / enroll / approve で共通の署名者の公開鍵と署名
	SignerPKHex string `json:"signer_pk_hex"`
	SigB64      string `json:"signature_b64"`
	// enroll
	MemberID     string `json:"member_id,omitempty"`
	ChallengeB64 string `json:"challenge_b64,omitempty"`
	DevicePKB64  string `json:"device_sign_pk_b64,omitempty"`
	// approve
	PersonalPKHex string `json:"personal_pk_hex,omitempty"`
	// 署名対象の全バイト(両側が自前で組み立てた値と一致することを確かめる)
	MessageHex string `json:"message_hex"`
}

type interopFile struct {
	Producer string        `json:"producer"`
	Cases    []interopCase `json:"cases"`
}

func interopSeed(b byte) ed25519.PrivateKey {
	return ed25519.NewKeyFromSeed(bytes.Repeat([]byte{b}, 32))
}

func interopGoCases() []interopCase {
	b64 := base64.StdEncoding.EncodeToString
	dev := interopSeed(0x47)
	devPK := dev.Public().(ed25519.PublicKey)
	authKey := interopSeed(0x48)
	adminKey := interopSeed(0x49)
	const memberID = "11111111-2222-4333-8444-555555555555"
	const deviceID = "66666666-7777-4888-8999-aaaaaaaaaaaa"
	nonce := b64(bytes.Repeat([]byte{0x2a}, 16))
	var out []interopCase
	reqs := []struct {
		id, method, path string
		body             []byte
	}{
		{"go-get-sync", "GET", "/v1/sync?since=0&limit=200", nil},
		{"go-put-item", "PUT", "/v1/vaults/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee/items/ffffffff-0000-4111-8222-333333333333", []byte(`{"base_version":3,"blob":"` + b64([]byte("日本語の暗号文を模した値")) + `"}`)},
		{"go-delete-item", "DELETE", "/v1/vaults/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee/items/ffffffff-0000-4111-8222-333333333333?base_version=4", nil},
	}
	for i, r := range reqs {
		ts := int64(1795000000 + i)
		canon := Canonical(r.method, r.path, r.body, ts, nonce, 1)
		out = append(out, interopCase{
			ID: r.id, Kind: "request", Method: r.method, Path: r.path, BodyB64: b64(r.body), Ts: ts, Nonce: nonce, Proto: 1,
			DeviceID: deviceID, CanonHex: hex.EncodeToString(canon), SignerPKHex: hex.EncodeToString(devPK),
			SigB64: b64(ed25519.Sign(dev, canon)), MessageHex: hex.EncodeToString(canon),
		})
	}
	challenge := b64(bytes.Repeat([]byte{0x33}, 32))
	msg := EnrollMessage(memberID, challenge, deviceID, b64(devPK))
	out = append(out, interopCase{
		ID: "go-enroll", Kind: "enroll", MemberID: memberID, ChallengeB64: challenge, DeviceID: deviceID, DevicePKB64: b64(devPK),
		SignerPKHex: hex.EncodeToString(authKey.Public().(ed25519.PublicKey)), SigB64: b64(ed25519.Sign(authKey, msg)), MessageHex: hex.EncodeToString(msg),
	})
	ppk := make([]byte, 32)
	for i := range ppk {
		ppk[i] = byte(0x50 + i)
	}
	amsg := approveMessage(memberID, ppk)
	out = append(out, interopCase{
		ID: "go-approve", Kind: "approve", MemberID: memberID, PersonalPKHex: hex.EncodeToString(ppk),
		SignerPKHex: hex.EncodeToString(adminKey.Public().(ed25519.PublicKey)), SigB64: b64(ed25519.Sign(adminKey, amsg)), MessageHex: hex.EncodeToString(amsg),
	})
	return out
}

func interopDir(t *testing.T, phase string) string {
	t.Helper()
	dir := os.Getenv("GKX_INTEROP_DIR")
	if dir == "" || os.Getenv("GKX_INTEROP_PHASE") != phase {
		t.Skipf("相互運用の %s フェーズではない(make interop-test が GKX_INTEROP_DIR / GKX_INTEROP_PHASE=%s を渡す)", phase, phase)
	}
	return dir
}

func TestInteropEmit(t *testing.T) {
	dir := interopDir(t, "emit")
	raw, err := json.MarshalIndent(interopFile{Producer: "go", Cases: interopGoCases()}, "", "  ")
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, interopGoFile), raw, 0o644); err != nil {
		t.Fatal(err)
	}
}

// TestInteropVerify は Kotlin が作った署名を、サーバーの検証コード(Canonical / ParseHeaders / VerifyRequest / VerifyEnroll)で検証する。
func TestInteropVerify(t *testing.T) {
	dir := interopDir(t, "verify")
	raw, err := os.ReadFile(filepath.Join(dir, interopKotlinFile))
	if err != nil {
		t.Fatalf("Kotlin の出力が無い(Kotlin のテストが先に走るはず): %v", err)
	}
	var f interopFile
	if err := json.Unmarshal(raw, &f); err != nil {
		t.Fatal(err)
	}
	if f.Producer != "kotlin" || len(f.Cases) < 5 {
		t.Fatalf("producer=%q cases=%d", f.Producer, len(f.Cases))
	}
	kinds := map[string]int{}
	for _, c := range f.Cases {
		kinds[c.Kind]++
		t.Run(c.ID, func(t *testing.T) {
			pk, _ := hex.DecodeString(c.SignerPKHex)
			sig, err := base64.StdEncoding.Strict().DecodeString(c.SigB64)
			if err != nil {
				t.Fatal(err)
			}
			var msg []byte
			switch c.Kind {
			case "request":
				body, _ := base64.StdEncoding.DecodeString(c.BodyB64)
				msg = Canonical(c.Method, c.Path, body, c.Ts, c.Nonce, c.Proto)
				// サーバーが受け取るヘッダの形でも通ること
				h := http.Header{}
				h.Set(HeaderDevice, c.DeviceID)
				h.Set(HeaderTs, strconv.FormatInt(c.Ts, 10))
				h.Set(HeaderNonce, c.Nonce)
				h.Set(HeaderProto, strconv.FormatInt(c.Proto, 10))
				h.Set(HeaderSig, c.SigB64)
				ph, perr := ParseHeaders(h)
				if perr != nil || ph.DeviceID != c.DeviceID || ph.Ts != c.Ts || ph.Nonce != c.Nonce || !bytes.Equal(ph.Sig, sig) {
					t.Fatalf("ParseHeaders: %v %+v", perr, ph)
				}
			case "enroll":
				msg = EnrollMessage(c.MemberID, c.ChallengeB64, c.DeviceID, c.DevicePKB64)
				if !VerifyEnroll(pk, c.MemberID, c.ChallengeB64, c.DeviceID, c.DevicePKB64, sig) {
					t.Fatal("VerifyEnroll が失敗")
				}
			case "approve":
				ppk, _ := hex.DecodeString(c.PersonalPKHex)
				msg = approveMessage(c.MemberID, ppk)
			default:
				t.Fatalf("未知の kind %q", c.Kind)
			}
			if hex.EncodeToString(msg) != c.MessageHex {
				t.Fatalf("Go が組み立てた署名対象が Kotlin と違う:\n go=%x\n kt=%s", msg, c.MessageHex)
			}
			if !VerifyRequest(pk, msg, sig) {
				t.Fatal("Kotlin が作った署名を Go が検証できない")
			}
			// 1 ビット変えると失敗する(検証が素通りしていないこと)
			bad := append([]byte(nil), sig...)
			bad[0] ^= 1
			if VerifyRequest(pk, msg, bad) {
				t.Fatal("改ざんした署名が通った")
			}
		})
	}
	if kinds["request"] < 3 || kinds["enroll"] < 1 || kinds["approve"] < 1 {
		t.Fatalf("種別の不足: %v", kinds)
	}
}

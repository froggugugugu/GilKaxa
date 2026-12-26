package auth

import (
	"bytes"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"os"
	"testing"
)

// protocol/vectors/family_recovery_share.json の server_seal: サーバーの封の作り方が、端末(Kotlin)の開き方と同じ式であること。
func TestFamilyServerSealVectors(t *testing.T) {
	raw, err := os.ReadFile(vectorsDir + "family_recovery_share.json")
	if err != nil {
		t.Fatal(err)
	}
	var doc struct {
		Vectors []struct {
			ID    string `json:"id"`
			Mode  string `json:"mode"`
			Input struct {
				ShareSrv  string `json:"share_srv_hex"`
				EphSeed   string `json:"ephemeral_seed_hex"`
				ServerSK  string `json:"server_ephemeral_sk_hex"`
				MemberID  string `json:"member_id"`
				RequestID string `json:"request_id"`
			} `json:"input"`
			Expected struct {
				EphemeralPK string `json:"ephemeral_pk_hex"`
				Sealed      string `json:"sealed_hex"`
			} `json:"expected"`
		} `json:"vectors"`
	}
	if err := json.Unmarshal(raw, &doc); err != nil {
		t.Fatal(err)
	}
	h := func(s string) []byte {
		b, err := hex.DecodeString(s)
		if err != nil {
			t.Fatal(err)
		}
		return b
	}
	n := 0
	for _, v := range doc.Vectors {
		if v.Mode != "server_seal" {
			continue
		}
		n++
		// 乱数源からは、1 回限りの秘密鍵 32 バイトだけが読まれる(nonce は 2 つの公開鍵から決まる)
		rnd := bytes.NewReader(h(v.Input.ServerSK))
		got, err := SealFamilyServerShare(h(v.Input.ShareSrv), h(v.Expected.EphemeralPK), v.Input.MemberID, v.Input.RequestID, rnd)
		if err != nil || hex.EncodeToString(got) != v.Expected.Sealed || len(got) != FamilyServerSealLen {
			t.Fatalf("%s: sealed = %x, %v", v.ID, got, err)
		}
	}
	if n == 0 {
		t.Fatal("server_seal のベクタが無い")
	}
	// 不正な入力は封じない(位数の小さい点・長さ違い・ID の形)
	share := bytes.Repeat([]byte{1}, 32)
	mid, rid := "aaaaaaaa-0000-4000-8000-000000000001", "bbbbbbbb-0000-4000-8000-000000000001"
	good := h("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a") // RFC 7748 の公開鍵
	if _, err := SealFamilyServerShare(share, good, mid, rid, nil); err != nil {
		t.Fatalf("正しい入力: %v", err)
	}
	for name, f := range map[string]func() error{
		"位数の小さい点": func() error { _, err := SealFamilyServerShare(share, make([]byte, 32), mid, rid, nil); return err },
		"公開鍵が短い":  func() error { _, err := SealFamilyServerShare(share, good[:31], mid, rid, nil); return err },
		"断片が短い":   func() error { _, err := SealFamilyServerShare(share[:31], good, mid, rid, nil); return err },
		"ID の形":   func() error { _, err := SealFamilyServerShare(share, good, "x", rid, nil); return err },
	} {
		if err := f(); err == nil {
			t.Errorf("%s: 封じてしまった", name)
		}
	}
}

// protocol/vectors/family_recovery_complete.json の sign: 完了の署名対象と検証(負例は検証できない)。
func TestFamilyCompleteVectors(t *testing.T) {
	raw, err := os.ReadFile(vectorsDir + "family_recovery_complete.json")
	if err != nil {
		t.Fatal(err)
	}
	type creds struct {
		KDFSalt   string `json:"kdf_salt_b64"`
		KDFParams struct {
			Alg      string `json:"alg"`
			OpsLimit int64  `json:"opslimit"`
			MemLimit int64  `json:"memlimit"`
		} `json:"kdf_params"`
		AuthPK    string  `json:"account_auth_pk_b64"`
		EWrap     string  `json:"e_wrap_personal_sk_b64"`
		AdminSign *string `json:"admin_sign_wrap_b64"`
	}
	var doc struct {
		Vectors []struct {
			ID    string `json:"id"`
			Mode  string `json:"mode"`
			Input struct {
				MemberID    string `json:"member_id"`
				RequestID   string `json:"request_id"`
				DeviceID    string `json:"device_id"`
				DevicePK    string `json:"device_sign_pk_b64"`
				Credentials creds  `json:"credentials"`
				Recovery    struct {
					Wrap string `json:"recovery_wrap_b64"`
					PK   string `json:"recovery_auth_pk_b64"`
				} `json:"recovery"`
			} `json:"input"`
			Expected struct {
				Message  string `json:"message_utf8"`
				AuthPK   string `json:"family_auth_pk_hex"`
				Sig      string `json:"signature_b64"`
				Verifies bool   `json:"signature_verifies"`
			} `json:"expected"`
		} `json:"vectors"`
	}
	if err := json.Unmarshal(raw, &doc); err != nil {
		t.Fatal(err)
	}
	pos, neg := 0, 0
	for _, v := range doc.Vectors {
		if v.Mode != "sign" {
			continue
		}
		i, c := v.Input, v.Input.Credentials
		admin := ""
		if c.AdminSign != nil {
			admin = *c.AdminSign
		}
		cc := CredentialsCanonical(c.KDFSalt, c.KDFParams.Alg, c.KDFParams.OpsLimit, c.KDFParams.MemLimit, c.AuthPK, c.EWrap, admin)
		rc := RecoveryCanonical(i.Recovery.Wrap, i.Recovery.PK)
		if got := string(FamilyCompleteMessage(i.MemberID, i.RequestID, i.DeviceID, i.DevicePK, cc, rc)); got != v.Expected.Message {
			t.Fatalf("%s: 署名対象\n got %q\nwant %q", v.ID, got, v.Expected.Message)
		}
		pk, _ := hex.DecodeString(v.Expected.AuthPK)
		sig, _ := base64.StdEncoding.DecodeString(v.Expected.Sig)
		if got := VerifyFamilyComplete(pk, i.MemberID, i.RequestID, i.DeviceID, i.DevicePK, cc, rc, sig); got != v.Expected.Verifies {
			t.Fatalf("%s: 検証 = %v(期待 %v)", v.ID, got, v.Expected.Verifies)
		}
		if v.Expected.Verifies {
			pos++
		} else {
			neg++
		}
	}
	if pos < 2 || neg < 10 {
		t.Fatalf("正例 %d・負例 %d", pos, neg)
	}
}

// 保存する断片: 別の人・別の版・別の秘密・改ざんでは開かない。
func TestFamilyShareAtRest(t *testing.T) {
	secret, share := bytes.Repeat([]byte{7}, 32), bytes.Repeat([]byte{9}, 32)
	mid := "aaaaaaaa-0000-4000-8000-000000000001"
	enc, err := SealFamilyShareAtRest(secret, mid, 3, share, nil)
	if err != nil || len(enc) != FamilyShareAtRestLen || bytes.Contains(enc, share) {
		t.Fatalf("enc = %x, %v", enc, err)
	}
	if got, err := OpenFamilyShareAtRest(secret, mid, 3, enc); err != nil || !bytes.Equal(got, share) {
		t.Fatalf("開かない: %v", err)
	}
	enc2, _ := SealFamilyShareAtRest(secret, mid, 3, share, nil)
	if bytes.Equal(enc, enc2) {
		t.Fatal("nonce が使い回されている")
	}
	bad := append([]byte{}, enc...)
	bad[30] ^= 1
	for name, f := range map[string]func() ([]byte, error){
		"別の人": func() ([]byte, error) {
			return OpenFamilyShareAtRest(secret, "aaaaaaaa-0000-4000-8000-000000000002", 3, enc)
		},
		"別の版":  func() ([]byte, error) { return OpenFamilyShareAtRest(secret, mid, 4, enc) },
		"別の秘密": func() ([]byte, error) { return OpenFamilyShareAtRest(bytes.Repeat([]byte{8}, 32), mid, 3, enc) },
		"改ざん":  func() ([]byte, error) { return OpenFamilyShareAtRest(secret, mid, 3, bad) },
		"短い":   func() ([]byte, error) { return OpenFamilyShareAtRest(secret, mid, 3, enc[:40]) },
	} {
		if _, err := f(); err == nil {
			t.Errorf("%s: 開いてしまった", name)
		}
	}
	if _, err := SealFamilyShareAtRest(secret, mid, 3, share[:31], nil); err == nil {
		t.Error("短い断片を封じた")
	}
}

// 設定の変更(config_sign)と取り消し(undo_sign)の署名対象が、ベクタと一致する。負例の署名は検証できない。
func TestFamilyConfigAndUndoMessageVectors(t *testing.T) {
	raw, err := os.ReadFile(vectorsDir + "family_recovery_complete.json")
	if err != nil {
		t.Fatal(err)
	}
	var doc struct {
		Vectors []struct {
			ID    string `json:"id"`
			Mode  string `json:"mode"`
			Input struct {
				MemberID      string `json:"member_id"`
				DeviceID      string `json:"device_id"`
				RequestID     string `json:"request_id"`
				Version       int64  `json:"version"`
				ApproverID    string `json:"approver_member_id"`
				ShareSrv      string `json:"share_srv_b64"`
				ApproverShare string `json:"approver_share_b64"`
				FamilyWrap    string `json:"family_wrap_b64"`
				FamilyAuthPK  string `json:"family_auth_pk_b64"`
			} `json:"input"`
			Expected struct {
				Message   string `json:"message_utf8"`
				PK        string `json:"account_auth_pk_hex"`
				OldPK     string `json:"old_account_auth_pk_hex"`
				Signature string `json:"signature_hex"`
				Verifies  bool   `json:"signature_verifies"`
			} `json:"expected"`
		} `json:"vectors"`
	}
	if err := json.Unmarshal(raw, &doc); err != nil {
		t.Fatal(err)
	}
	h := func(s string) []byte {
		b, err := hex.DecodeString(s)
		if err != nil {
			t.Fatal(err)
		}
		return b
	}
	seen := map[string]int{}
	for _, v := range doc.Vectors {
		var msg []byte
		pk := v.Expected.PK
		switch i := v.Input; v.Mode {
		case "config_sign":
			msg = FamilyConfigMessage(i.MemberID, i.DeviceID, i.Version, i.ApproverID, i.ShareSrv, i.ApproverShare, i.FamilyWrap, i.FamilyAuthPK)
		case "undo_sign":
			msg, pk = FamilyUndoMessage(i.MemberID, i.RequestID, i.DeviceID), v.Expected.OldPK
		default:
			continue
		}
		seen[v.Mode]++
		if string(msg) != v.Expected.Message {
			t.Errorf("%s: 署名対象 = %q(期待 %q)", v.ID, msg, v.Expected.Message)
		}
		if got := VerifyRequest(h(pk), msg, h(v.Expected.Signature)); got != v.Expected.Verifies {
			t.Errorf("%s: 検証 = %v(期待 %v)", v.ID, got, v.Expected.Verifies)
		}
	}
	if seen["config_sign"] < 5 || seen["undo_sign"] < 3 {
		t.Fatalf("ベクタが足りない: %v", seen)
	}
}

package auth

import (
	"encoding/hex"
	"encoding/json"
	"os"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

type vecCreds struct {
	KDFSalt   string `json:"kdf_salt_b64"`
	KDFParams struct {
		Alg      string `json:"alg"`
		OpsLimit int64  `json:"opslimit"`
		MemLimit int64  `json:"memlimit"`
	} `json:"kdf_params"`
	AccountAuthPK string  `json:"account_auth_pk_b64"`
	EWrap         string  `json:"e_wrap_personal_sk_b64"`
	AdminSignWrap *string `json:"admin_sign_wrap_b64"`
}

func (c *vecCreds) canonical() string {
	a := ""
	if c.AdminSignWrap != nil {
		a = *c.AdminSignWrap
	}
	return CredentialsCanonical(c.KDFSalt, c.KDFParams.Alg, c.KDFParams.OpsLimit, c.KDFParams.MemLimit, c.AccountAuthPK, c.EWrap, a)
}

func readVectors(t *testing.T, name string, v any) {
	t.Helper()
	raw, err := os.ReadFile(vectorsDir + name)
	if err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal(raw, v); err != nil {
		t.Fatal(err)
	}
}

func TestRecoverVectors(t *testing.T) {
	var f struct {
		Vectors []struct {
			ID    string `json:"id"`
			Input struct {
				MemberID string   `json:"member_id"`
				Chal     string   `json:"challenge_b64"`
				DeviceID string   `json:"device_id"`
				DevicePK string   `json:"device_sign_pk_b64"`
				Creds    vecCreds `json:"credentials"`
			} `json:"input"`
			Expected struct {
				Canon    string `json:"credentials_canonical_utf8"`
				Message  string `json:"message_utf8"`
				PKHex    string `json:"recovery_auth_pk_hex"`
				SigHex   string `json:"signature_hex"`
				Verifies bool   `json:"signature_verifies"`
			} `json:"expected"`
		} `json:"vectors"`
	}
	readVectors(t, "recover_signature.json", &f)
	if len(f.Vectors) < 10 {
		t.Fatalf("ベクタ数 %d", len(f.Vectors))
	}
	for _, v := range f.Vectors {
		t.Run(v.ID, func(t *testing.T) {
			i := v.Input
			canon := i.Creds.canonical()
			if canon != v.Expected.Canon {
				t.Fatalf("canonical 不一致: %q", canon)
			}
			if got := string(RecoverMessage(i.MemberID, i.Chal, i.DeviceID, i.DevicePK, canon)); got != v.Expected.Message {
				t.Fatalf("message 不一致: %q", got)
			}
			pk, _ := hex.DecodeString(v.Expected.PKHex)
			sig, _ := hex.DecodeString(v.Expected.SigHex)
			if got := VerifyRecover(pk, i.MemberID, i.Chal, i.DeviceID, i.DevicePK, canon, sig); got != v.Expected.Verifies {
				t.Fatalf("VerifyRecover = %v, want %v", got, v.Expected.Verifies)
			}
		})
	}
}

func TestCredentialsChangeVectors(t *testing.T) {
	var f struct {
		Vectors []struct {
			ID    string `json:"id"`
			Input struct {
				MemberID string    `json:"member_id"`
				DeviceID string    `json:"device_id"`
				Creds    *vecCreds `json:"credentials"`
				Recovery *struct {
					Wrap string `json:"recovery_wrap_b64"`
					PK   string `json:"recovery_auth_pk_b64"`
				} `json:"recovery"`
			} `json:"input"`
			Expected struct {
				CredsCanon string `json:"credentials_canonical_utf8"`
				RecCanon   string `json:"recovery_canonical_utf8"`
				Message    string `json:"message_utf8"`
				PKHex      string `json:"current_auth_pk_hex"`
				SigHex     string `json:"signature_hex"`
				Verifies   bool   `json:"signature_verifies"`
			} `json:"expected"`
		} `json:"vectors"`
	}
	readVectors(t, "credentials_change.json", &f)
	pos, neg := 0, 0
	for _, v := range f.Vectors {
		t.Run(v.ID, func(t *testing.T) {
			i := v.Input
			cc, rc := "", ""
			if i.Creds != nil {
				cc = i.Creds.canonical()
			}
			if i.Recovery != nil {
				rc = RecoveryCanonical(i.Recovery.Wrap, i.Recovery.PK)
			}
			if cc != v.Expected.CredsCanon || rc != v.Expected.RecCanon {
				t.Fatalf("canonical 不一致: %q %q", cc, rc)
			}
			if got := string(CredChangeMessage(i.MemberID, i.DeviceID, cc, rc)); got != v.Expected.Message {
				t.Fatalf("message 不一致: %q", got)
			}
			pk, _ := hex.DecodeString(v.Expected.PKHex)
			sig, _ := hex.DecodeString(v.Expected.SigHex)
			if got := VerifyCredChange(pk, i.MemberID, i.DeviceID, cc, rc, sig); got != v.Expected.Verifies {
				t.Fatalf("VerifyCredChange = %v, want %v", got, v.Expected.Verifies)
			}
		})
		if v.Expected.Verifies {
			pos++
		} else {
			neg++
		}
	}
	if pos < 4 || neg < 10 {
		t.Fatalf("正例 %d 負例 %d", pos, neg)
	}
}

func TestFakeVectors(t *testing.T) {
	var f struct {
		Vectors []struct {
			ID    string `json:"id"`
			Input struct {
				Secret   string `json:"server_secret_hex"`
				MemberID string `json:"member_id"`
			} `json:"input"`
			Expected struct {
				Salt string `json:"kdf_salt_hex"`
				Wrap string `json:"fake_recovery_wrap_hex"`
				Len  int    `json:"fake_recovery_wrap_length"`
			} `json:"expected"`
		} `json:"vectors"`
	}
	readVectors(t, "auth_challenge.json", &f)
	lens := map[int]bool{}
	for _, v := range f.Vectors {
		t.Run(v.ID, func(t *testing.T) {
			secret, _ := hex.DecodeString(v.Input.Secret)
			if got := hex.EncodeToString(FakeSalt(secret, v.Input.MemberID)); got != v.Expected.Salt {
				t.Fatalf("偽ソルト: %s", got)
			}
			w := FakeRecoveryWrap(secret, v.Input.MemberID)
			if hex.EncodeToString(w) != v.Expected.Wrap || len(w) != v.Expected.Len {
				t.Fatalf("偽 recovery_wrap: %x", w)
			}
			lens[len(w)] = true
		})
	}
	if !lens[72] || !lens[104] {
		t.Fatalf("72 と 104 の両方を確認できていない: %v", lens)
	}
}

func TestFailureLimiter(t *testing.T) {
	now := time.Unix(1000, 0)
	clock := clockFn(func() time.Time { return now })
	f := NewFailureLimiter(2, time.Minute, clock)
	r1, ok, _ := f.Reserve("a")
	if !ok {
		t.Fatal("最初は通る")
	}
	r1.Release() // 失敗でなかったので返す
	r1.Release() // 二重 Release は無害
	if _, ok, _ := f.Reserve("a"); !ok {
		t.Fatal("返した枠は再び使える")
	}
	if _, ok, _ := f.Reserve("a"); !ok { // 失敗として消費したまま
		t.Fatal("2 枠目は通る")
	}
	if _, ok, wait := f.Reserve("a"); ok || wait != time.Minute {
		t.Fatalf("上限後は拒否: %v %v", ok, wait)
	}
	if _, ok, _ := f.Reserve("b"); !ok {
		t.Fatal("他のキーは通る")
	}
	now = now.Add(61 * time.Second)
	r, ok, _ := f.Reserve("a")
	if !ok {
		t.Fatal("窓の後は復帰")
	}
	r.Release()
}

// 同時に N 件の要求が来ても、失敗として消費できる枠は limit までで超えない。
func TestFailureLimiterConcurrent(t *testing.T) {
	const limit, n = 5, 200
	f := NewFailureLimiter(limit, time.Minute, nil)
	var granted atomic.Int32
	var wg sync.WaitGroup
	start := make(chan struct{})
	for i := 0; i < n; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			<-start
			if _, ok, _ := f.Reserve("k"); ok {
				granted.Add(1) // Release しない = 失敗
			}
		}()
	}
	close(start)
	wg.Wait()
	if g := granted.Load(); g != limit {
		t.Fatalf("取れた枠 = %d, want %d", g, limit)
	}
}

type clockFn func() time.Time

func (f clockFn) Now() time.Time { return f() }

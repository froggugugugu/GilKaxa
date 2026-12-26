package ops

import (
	"crypto/tls"
	"crypto/x509"
	"encoding/pem"
	"os"
	"path/filepath"
	"runtime"
	"testing"
	"time"
)

// テスト専用の固定証明書(testdata/README.txt 参照)と、openssl で独立に算出した期待値。
const testVectorFingerprint = "/fuCZxpHjPV9v/OF0dtr/ehydRLDihcXjfzUhtakNRQ="

func TestSPKIFingerprintMatchesVector(t *testing.T) {
	pemBytes, err := os.ReadFile("testdata/cert_testvector.pem")
	if err != nil {
		t.Fatal(err)
	}
	blk, _ := pem.Decode(pemBytes)
	got, err := SPKIFingerprint(blk.Bytes)
	if err != nil {
		t.Fatal(err)
	}
	if got != testVectorFingerprint {
		t.Fatalf("指紋 %s != 期待 %s", got, testVectorFingerprint)
	}
}

func TestLoadOrCreateCertReuses(t *testing.T) {
	dir := t.TempDir()
	now := time.Now()
	c1, created, err := LoadOrCreateCert(dir, "gk.tailnet.ts.net", now)
	if err != nil || !created {
		t.Fatalf("初回は作成: created=%v err=%v", created, err)
	}
	c2, created, err := LoadOrCreateCert(dir, "gk.tailnet.ts.net", now)
	if err != nil || created {
		t.Fatalf("2 回目は再利用: created=%v err=%v", created, err)
	}
	f1, _ := CertFingerprint(c1)
	f2, _ := CertFingerprint(c2)
	if f1 == "" || f1 != f2 {
		t.Fatalf("指紋が一致しない: %q %q", f1, f2)
	}
	leaf, _ := x509.ParseCertificate(c1.Certificate[0])
	if len(leaf.DNSNames) != 1 || leaf.DNSNames[0] != "gk.tailnet.ts.net" || leaf.PublicKeyAlgorithm != x509.ECDSA {
		t.Fatalf("SAN / 鍵種別: %v %v", leaf.DNSNames, leaf.PublicKeyAlgorithm)
	}
	if runtime.GOOS != "windows" {
		st, err := os.Stat(filepath.Join(dir, "key.pem"))
		if err != nil || st.Mode().Perm() != 0o600 {
			t.Fatalf("鍵の権限: %v %v", st, err)
		}
	}
}

func TestLoadOrCreateCertIPSAN(t *testing.T) {
	c, _, err := LoadOrCreateCert(t.TempDir(), "100.64.0.1", time.Now())
	if err != nil {
		t.Fatal(err)
	}
	leaf, _ := x509.ParseCertificate(c.Certificate[0])
	if len(leaf.IPAddresses) != 1 || len(leaf.DNSNames) != 0 {
		t.Fatalf("IP SAN: %v %v", leaf.IPAddresses, leaf.DNSNames)
	}
}

func TestLoadOrCreateCertRefusesHalfState(t *testing.T) {
	dir := t.TempDir()
	if _, _, err := LoadOrCreateCert(dir, "h", time.Now()); err != nil {
		t.Fatal(err)
	}
	if err := os.Remove(filepath.Join(dir, "cert.pem")); err != nil {
		t.Fatal(err)
	}
	if _, _, err := LoadOrCreateCert(dir, "h", time.Now()); err == nil {
		t.Fatal("片方だけの状態は再生成せずエラーにするべき")
	}
}

func TestServerTLSConfigMinTLS13(t *testing.T) {
	c, _, err := LoadOrCreateCert(t.TempDir(), "h", time.Now())
	if err != nil {
		t.Fatal(err)
	}
	if ServerTLSConfig(c).MinVersion != tls.VersionTLS13 {
		t.Fatal("TLS 1.3 以上であるべき")
	}
}

package ops

import (
	"bytes"
	"net/url"
	"strings"
	"testing"
)

func TestPayloadAdminInvite(t *testing.T) {
	p := ConnectInfo{URL: "https://gk.ts.net/", Fingerprint: testVectorFingerprint, ServerID: "abcd", InviteToken: "tok_-1", InviteRole: "admin"}.Payload()
	u, err := url.Parse(p)
	if err != nil || u.Scheme != "gkx" || u.Host != "invite" {
		t.Fatalf("payload: %q %v", p, err)
	}
	q := u.Query()
	want := map[string]string{"v": "1", "u": "https://gk.ts.net/", "fp": testVectorFingerprint, "sid": "abcd", "t": "tok_-1", "r": "admin"}
	for k, v := range want {
		if q.Get(k) != v {
			t.Errorf("%s = %q, want %q", k, q.Get(k), v)
		}
	}
}

func TestPayloadWithoutInvite(t *testing.T) {
	q, _ := url.Parse(ConnectInfo{URL: "https://h/", Fingerprint: "fp", ServerID: "s"}.Payload())
	if q.Query().Has("t") || q.Query().Has("r") {
		t.Fatal("招待なしなら t / r は付かない")
	}
}

func TestServerURL(t *testing.T) {
	if ServerURL("h") != "https://h/" {
		t.Fatal("ServerURL")
	}
}

func TestRenderQR(t *testing.T) {
	var b bytes.Buffer
	p := ConnectInfo{URL: "https://gk.ts.net/", Fingerprint: testVectorFingerprint, ServerID: "0123456789abcdef0123456789abcdef", InviteToken: strings.Repeat("A", 43), InviteRole: "admin"}.Payload()
	if err := RenderQR(&b, p); err != nil {
		t.Fatal(err)
	}
	lines := strings.Split(strings.TrimRight(b.String(), "\n"), "\n")
	if len(lines) < 15 || !strings.Contains(b.String(), "█") {
		t.Fatalf("QR らしくない出力: %d 行", len(lines))
	}
}

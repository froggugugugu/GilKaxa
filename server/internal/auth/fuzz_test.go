package auth

import (
	"net/http"
	"strconv"
	"testing"
)

// FuzzParseHeaders はヘッダ解析がどんな入力でも panic せず、受理した値が正規形に往復することを確かめる。
func FuzzParseHeaders(f *testing.F) {
	f.Add("3f5952a5-ffb5-49f8-afb5-c2f1e8415e7e", "1796000000", "CY8M7SUfN/8PLa8PmPbchw==",
		"ArlTpTL20JIR4s8MPZOxliPqEnfLky7NPIqCswVeVFWQ7GBbHRxVfWkuXctsjOof+vo5Ik8ocSj+Ua/XL+U0Dw==", "1")
	f.Add("", "", "", "", "")
	f.Add("X", "-1", "====", "\x00", "99999999999999999999")
	f.Fuzz(func(t *testing.T, dev, ts, nonce, sig, proto string) {
		h := http.Header{}
		h.Set(HeaderDevice, dev)
		h.Set(HeaderTs, ts)
		h.Set(HeaderNonce, nonce)
		h.Set(HeaderSig, sig)
		h.Set(HeaderProto, proto)
		got, err := ParseHeaders(h)
		if err != nil {
			if err.Status != 401 || err.Code != CodeMissingHeaders {
				t.Fatalf("err = %+v", err)
			}
			return
		}
		if got.DeviceID != dev || got.Nonce != nonce || strconv.FormatInt(got.Ts, 10) != ts ||
			strconv.FormatInt(got.Proto, 10) != proto || len(got.Sig) != 64 || got.Proto < 0 {
			t.Fatalf("往復しない: %+v", got)
		}
		// canonical の組み立ても panic しない
		_ = Canonical("GET", "/", nil, got.Ts, got.Nonce, got.Proto)
	})
}

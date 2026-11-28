package api

import (
	"encoding/base64"
	"encoding/json"
	"testing"
)

// FuzzPutItemRequest は PUT の本文の解析が、どんな入力でも panic せず、
// 受理した値が「base_version >= 0・blob 非空・再エンコードで元の文字列に戻る」を満たすことを確かめる。
func FuzzPutItemRequest(f *testing.F) {
	f.Add([]byte(`{"base_version":0,"blob":"AAECAw=="}`))
	f.Add([]byte(`{"base_version":3,"blob":"` + base64.StdEncoding.EncodeToString(make([]byte, 40)) + `","extra":[1,2,{"a":null}]}`))
	f.Add([]byte(`{"base_version":-1,"blob":"AA=="}`))
	f.Add([]byte(`{"base_version":1e3,"blob":""}`))
	f.Add([]byte(`{"base_version":9223372036854775808,"blob":"AA=="}`))
	f.Add([]byte(`{"blob":"AA==\n","base_version":1} {}`))
	f.Add([]byte(`[]`))
	f.Add([]byte(``))
	f.Add([]byte("\x00\xff{"))
	f.Fuzz(func(t *testing.T, body []byte) {
		base, blob, err := ParsePutItemRequest(body)
		if err != nil {
			if base != 0 || blob != nil {
				t.Fatalf("エラー時に値が残った: %d %v", base, blob)
			}
			return
		}
		if base < 0 || len(blob) == 0 {
			t.Fatalf("不正な値を受理: base=%d len=%d", base, len(blob))
		}
		var req struct {
			Blob string `json:"blob"`
		}
		if err := json.Unmarshal(body, &req); err == nil && base64.StdEncoding.EncodeToString(blob) != req.Blob {
			t.Fatalf("blob が往復しない: %q", req.Blob)
		}
	})
}

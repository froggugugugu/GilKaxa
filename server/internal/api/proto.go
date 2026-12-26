package api

import (
	"net/http"
	"strconv"
)

// ProtoHeader は規約バージョンのヘッダ(付録 B.2)。
const ProtoHeader = "X-GK-Proto"

type protoErrorResponse struct {
	Error    errorBody `json:"error"`
	Proto    int       `json:"proto"`
	MinProto int       `json:"min_proto"`
}

// requestProto は要求の X-GK-Proto を返す。checkProto を通った要求(GET /v1/hello 以外)でだけ使う。読めなければ 0。
func requestProto(r *http.Request) int {
	n, err := strconv.Atoi(r.Header.Get(ProtoHeader))
	if err != nil {
		return 0
	}
	return n
}

// checkProto は X-GK-Proto が [MinProto, Proto] に入るか判定する。
// 範囲外は unsupported_proto、欠落・空・非整数は invalid_proto で、どちらも 426 + proto / min_proto。
// 通らなければ応答を書いて false を返す。
func checkProto(w http.ResponseWriter, r *http.Request, d Deps) bool {
	v, present := r.Header[http.CanonicalHeaderKey(ProtoHeader)]
	var body *errorBody
	if !present || len(v) != 1 {
		body = &errorBody{Code: "invalid_proto", Message: "X-GK-Proto header is missing or invalid"}
	} else if n, err := strconv.ParseInt(v[0], 10, 32); err != nil || v[0] != strconv.FormatInt(n, 10) || n < 0 {
		body = &errorBody{Code: "invalid_proto", Message: "X-GK-Proto header is missing or invalid"}
	} else if int(n) < d.MinProto || int(n) > d.Proto {
		body = &errorBody{Code: "unsupported_proto", Message: "unsupported protocol version"}
	}
	if body == nil {
		return true
	}
	WriteJSON(w, http.StatusUpgradeRequired, protoErrorResponse{Error: *body, Proto: d.Proto, MinProto: d.MinProto})
	return false
}

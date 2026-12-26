package store

import "crypto/sha256"

// HashInviteToken は招待トークン文字列(パスの値そのまま)の SHA-256 を返す。invite.token_hash と照合する形式。
// 照合は store が DB の値と行うので、ハッシュの定義も store に置く(service / ops から共用する)。
func HashInviteToken(token string) []byte {
	h := sha256.Sum256([]byte(token))
	return h[:]
}

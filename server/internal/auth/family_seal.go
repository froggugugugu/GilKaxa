package auth

import (
	"crypto/rand"
	"io"

	"golang.org/x/crypto/nacl/box"
)

// サーバーの断片を、復旧の QR の一時公開鍵宛てに封じる(ADR-004 改訂。2026-12-25 人間の決定 I-1)。
//
// サーバーで NaCl の box を使ってよいのは、このファイルの「封じる」だけ(ARCH §3.3 の例外)。
// 開く側(box.Open / box.OpenAnonymous)は呼ばない: サーバーは、端末宛ての封を開く鍵を持たない。
// この範囲は internal/api の TestNoNaClOrLibsodiumInDeps が確かめる。

// FamilyServerSealLen は一時公開鍵宛ての封の長さ
// (1 回限りの公開鍵 32 ‖ 平文("GKX-FRSRV-v1" 12 ‖ member_id 16 ‖ request_id 16 ‖ share_srv 32)‖ MAC 16 = 124)。
const FamilyServerSealLen = 32 + len(familySealPrefix) + 16 + 16 + FamilyShareLen + box.Overhead

// SealFamilyServerShare はサーバーの断片を、一時公開鍵宛ての匿名の封にする(ベクタ family_recovery_share の server_seal)。
//
//	sealed = crypto_box_seal("GKX-FRSRV-v1" ‖ member_id(16B) ‖ request_id(16B) ‖ share, recipientPK)
//
// libsodium の crypto_box_seal と同じ形(x/crypto の box.SealAnonymous)。匿名の封には AD が無いので、
// 文脈(誰の・どの要求の断片か)は平文の先頭に入れ、開いた端末が確かめる。
// 一時秘密鍵を持つ新しい端末だけが開ける。rnd が nil なら crypto/rand(1 回限りの秘密鍵 32 バイトを読む)。
func SealFamilyServerShare(share, recipientPK []byte, memberID, requestID string, rnd io.Reader) ([]byte, error) {
	if rnd == nil {
		rnd = rand.Reader
	}
	mid, ok1 := uuidBytes(memberID)
	rid, ok2 := uuidBytes(requestID)
	// 位数の小さい点は断る(box は共有値がすべて 0 でも封じてしまい、誰にでも開く封になる)
	if len(share) != FamilyShareLen || !ok1 || !ok2 || !ValidFamilyEphemeralPK(recipientPK) {
		return nil, ErrFamilyShare
	}
	var rpk [32]byte
	copy(rpk[:], recipientPK)
	plain := make([]byte, 0, len(familySealPrefix)+16+16+FamilyShareLen)
	plain = append(append(append(append(plain, familySealPrefix...), mid...), rid...), share...)
	sealed, err := box.SealAnonymous(make([]byte, 0, FamilyServerSealLen), plain, &rpk, rnd)
	clear(plain)
	if err != nil {
		return nil, err
	}
	return sealed, nil
}

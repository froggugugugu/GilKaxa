package auth

import (
	"crypto/ecdh"
	"crypto/rand"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"io"

	"golang.org/x/crypto/blake2b"
	"golang.org/x/crypto/chacha20poly1305"
)

// 家族リカバリー(ADR-004 改訂)でサーバーが行う暗号の処理。形式の正は protocol/vectors/family_recovery_*.json。
// サーバーが扱うのは自分の断片(share_srv)だけで、復旧の秘密 RS・承認者の断片・封筒の中身には触れない。
// NaCl の box は使わない(ARCH §3.3)。X25519 は標準ライブラリ、BLAKE2b と XChaCha20-Poly1305 は golang.org/x/crypto。

const (
	// FamilyShareLen はサーバーの断片の長さ。
	FamilyShareLen = 32
	// FamilyShareAtRestLen は保存する断片の長さ(nonce 24 ‖ 暗号文 32 + 16)。
	FamilyShareAtRestLen = chacha20poly1305.NonceSizeX + FamilyShareLen + chacha20poly1305.Overhead
	// FamilyServerSealLen は一時公開鍵宛ての封の長さ(サーバーの 1 回限りの公開鍵 32 ‖ nonce 24 ‖ 暗号文 32 + 16)。
	FamilyServerSealLen = 32 + FamilyShareAtRestLen

	familyStorePrefix = "GKX-FRSTORE-v1"
	familySealPrefix  = "GKX-FRSRV-v1"
)

// ErrFamilyShare は断片を開けない・封じられない(鍵の不一致・改ざん・不正な公開鍵)。理由は区別しない。
var ErrFamilyShare = errors.New("auth: family recovery share unusable")

func familyStoreAD(memberID string, version int64) []byte {
	ad := append([]byte(familyStorePrefix), memberID...)
	return binary.BigEndian.AppendUint64(ad, uint64(version)) // #nosec G115 -- 版は 1 以上(呼び出し側が確かめる)
}

func familyStoreAEAD(secret []byte) (interface {
	Seal(dst, nonce, plaintext, additionalData []byte) []byte
	Open(dst, nonce, ciphertext, additionalData []byte) ([]byte, error)
}, error) {
	h, err := blake2b.New256(secret)
	if err != nil {
		return nil, err
	}
	h.Write([]byte(familyStorePrefix))
	return chacha20poly1305.NewX(h.Sum(nil))
}

// SealFamilyShareAtRest はサーバーの断片を、server_secret から導いた鍵で封じる(DB に置く形)。
// 鍵 = BLAKE2b-256(key = secret, "GKX-FRSTORE-v1")、AD = "GKX-FRSTORE-v1" ‖ member_id ‖ 設定の版(u64 BE)。
// 別の人・別の版の行へ移し替えた断片は開かない。rnd が nil なら crypto/rand。
func SealFamilyShareAtRest(secret []byte, memberID string, version int64, share []byte, rnd io.Reader) ([]byte, error) {
	if len(share) != FamilyShareLen {
		return nil, ErrFamilyShare
	}
	if rnd == nil {
		rnd = rand.Reader
	}
	aead, err := familyStoreAEAD(secret)
	if err != nil {
		return nil, err
	}
	nonce := make([]byte, chacha20poly1305.NonceSizeX)
	if _, err := io.ReadFull(rnd, nonce); err != nil {
		return nil, err
	}
	return aead.Seal(nonce, nonce, share, familyStoreAD(memberID, version)), nil
}

// OpenFamilyShareAtRest は SealFamilyShareAtRest の逆。開けなければ ErrFamilyShare。
func OpenFamilyShareAtRest(secret []byte, memberID string, version int64, sealed []byte) ([]byte, error) {
	if len(sealed) != FamilyShareAtRestLen {
		return nil, ErrFamilyShare
	}
	aead, err := familyStoreAEAD(secret)
	if err != nil {
		return nil, err
	}
	n := chacha20poly1305.NonceSizeX
	share, err := aead.Open(nil, sealed[:n], sealed[n:], familyStoreAD(memberID, version))
	if err != nil {
		return nil, ErrFamilyShare
	}
	return share, nil
}

// uuidBytes は小文字ハイフン区切りの UUID を 16 バイトにする。
func uuidBytes(u string) ([]byte, bool) {
	if !IsLowerUUID(u) {
		return nil, false
	}
	b, err := hex.DecodeString(u[0:8] + u[9:13] + u[14:18] + u[19:23] + u[24:])
	return b, err == nil
}

// SealFamilyServerShare はサーバーの断片を、復旧の QR の一時公開鍵宛てに封じる(ベクタ family_recovery_share の server_seal)。
//
//	epk    = 1 回限りの X25519 の鍵の公開鍵
//	shared = X25519(1 回限りの秘密鍵, recipientPK)
//	key    = BLAKE2b-256(key = shared, "GKX-FRSRV-v1" ‖ epk ‖ recipientPK)
//	sealed = epk(32) ‖ nonce(24) ‖ XChaCha20-Poly1305(key, nonce, ad = "GKX-FRSRV-v1" ‖ member_id(16B) ‖ request_id(16B), share)
//
// 一時秘密鍵を持つ新しい端末だけが開ける。rnd が nil なら crypto/rand(1 回限りの鍵 32 バイト、続けて nonce 24 バイトを読む)。
func SealFamilyServerShare(share, recipientPK []byte, memberID, requestID string, rnd io.Reader) ([]byte, error) {
	if rnd == nil {
		rnd = rand.Reader
	}
	mid, ok1 := uuidBytes(memberID)
	rid, ok2 := uuidBytes(requestID)
	if len(share) != FamilyShareLen || !ok1 || !ok2 {
		return nil, ErrFamilyShare
	}
	rpk, err := ecdh.X25519().NewPublicKey(recipientPK)
	if err != nil {
		return nil, ErrFamilyShare
	}
	seed := make([]byte, 32)
	nonce := make([]byte, chacha20poly1305.NonceSizeX)
	if _, err := io.ReadFull(rnd, seed); err != nil {
		return nil, err
	}
	if _, err := io.ReadFull(rnd, nonce); err != nil {
		return nil, err
	}
	esk, err := ecdh.X25519().NewPrivateKey(seed)
	if err != nil {
		return nil, ErrFamilyShare
	}
	shared, err := esk.ECDH(rpk) // 位数の小さい点(共有値がすべて 0)はここで拒否される
	if err != nil {
		return nil, ErrFamilyShare
	}
	epk := esk.PublicKey().Bytes()
	h, err := blake2b.New256(shared)
	if err != nil {
		return nil, err
	}
	h.Write([]byte(familySealPrefix))
	h.Write(epk)
	h.Write(recipientPK)
	aead, err := chacha20poly1305.NewX(h.Sum(nil))
	if err != nil {
		return nil, err
	}
	ad := append(append([]byte(familySealPrefix), mid...), rid...)
	out := append(append(make([]byte, 0, FamilyServerSealLen), epk...), nonce...)
	return aead.Seal(out, nonce, share, ad), nil
}

// FamilyCompleteMessage は家族リカバリーの完了の署名対象(ベクタ family_recovery_complete):
// "GKX-FRCOMPLETE-v1\n" ‖ member_id ‖ "\n" ‖ request_id ‖ "\n" ‖ device_id ‖ "\n" ‖ device_sign_pk_b64 ‖ "\n" ‖
// sha256hex(credentials canonical) ‖ "\n" ‖ sha256hex(recovery canonical)。
func FamilyCompleteMessage(memberID, requestID, deviceID, deviceSignPKB64, credentialsCanonical, recoveryCanonical string) []byte {
	return []byte("GKX-FRCOMPLETE-v1\n" + memberID + "\n" + requestID + "\n" + deviceID + "\n" + deviceSignPKB64 + "\n" +
		sha256Hex(credentialsCanonical) + "\n" + sha256Hex(recoveryCanonical))
}

// VerifyFamilyComplete は family_auth_pk(RS から導く K_fr_auth の公開鍵)で完了の署名を検証する。
func VerifyFamilyComplete(familyAuthPK []byte, memberID, requestID, deviceID, deviceSignPKB64, credentialsCanonical, recoveryCanonical string, sig []byte) bool {
	return VerifyRequest(familyAuthPK, FamilyCompleteMessage(memberID, requestID, deviceID, deviceSignPKB64, credentialsCanonical, recoveryCanonical), sig)
}

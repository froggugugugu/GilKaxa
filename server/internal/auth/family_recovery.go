package auth

import (
	"crypto/ecdh"
	"crypto/rand"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"io"
	"strconv"

	"golang.org/x/crypto/blake2b"
	"golang.org/x/crypto/chacha20poly1305"
)

// 家族リカバリー(ADR-004 改訂)でサーバーが行う暗号の処理。形式の正は protocol/vectors/family_recovery_*.json。
// サーバーが扱うのは自分の断片(share_srv)だけで、復旧の秘密 RS・承認者の断片・封筒の中身には触れない。
// 保存する断片の封は BLAKE2b と XChaCha20-Poly1305(golang.org/x/crypto)。一時公開鍵宛ての封(匿名の封)だけは family_seal.go に分けてある。

const (
	// FamilyShareLen はサーバーの断片の長さ。
	FamilyShareLen = 32
	// FamilyShareAtRestLen は保存する断片の長さ(nonce 24 ‖ 暗号文 32 + 16)。
	FamilyShareAtRestLen = chacha20poly1305.NonceSizeX + FamilyShareLen + chacha20poly1305.Overhead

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

// ValidFamilyEphemeralPK は、復旧の QR の一時公開鍵として使える X25519 の公開鍵かを返す。
// 長さが違う鍵と、位数の小さい点(誰が相手でも共有値がすべて 0 になり、封が誰にでも開く)を断る。
// 要求を始めるときに確かめる(48 時間たってから封に失敗させない)。
func ValidFamilyEphemeralPK(pk []byte) bool {
	rpk, err := ecdh.X25519().NewPublicKey(pk)
	if err != nil {
		return false
	}
	// 固定の秘密鍵との共有値を計算してみる(標準ライブラリは共有値がすべて 0 ならエラーにする。位数の小さい点は秘密鍵によらず 0 になる)。
	probe, err := ecdh.X25519().NewPrivateKey(make([]byte, 32))
	if err != nil {
		return false
	}
	_, err = probe.ECDH(rpk)
	return err == nil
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

// FamilyConfigMessage は PUT /v1/recovery/config の current_auth_sig の署名対象(ベクタ family_recovery_complete の config_sign):
// "GKX-FRCONFIG-v1\n" ‖ member_id ‖ "\n" ‖ device_id ‖ "\n" ‖ 版(10 進)‖ "\n" ‖ approver_member_id ‖ "\n" ‖
// sha256hex(share_srv ‖ "\n" ‖ approver_share ‖ "\n" ‖ family_wrap ‖ "\n" ‖ family_auth_pk)(4 つは送られた Base64 の文字列のまま)。
// 設定の内容をすべて束縛する(署名を別の承認者・別の断片・別の封筒・別の family_auth_pk の設定に使い回せない)。
func FamilyConfigMessage(memberID, deviceID string, version int64, approverID, shareSrvB64, approverShareB64, familyWrapB64, familyAuthPKB64 string) []byte {
	return []byte("GKX-FRCONFIG-v1\n" + memberID + "\n" + deviceID + "\n" + strconv.FormatInt(version, 10) + "\n" + approverID + "\n" +
		sha256Hex(shareSrvB64+"\n"+approverShareB64+"\n"+familyWrapB64+"\n"+familyAuthPKB64))
}

// FamilyUndoMessage は POST /v1/recovery/undo の old_auth_sig の署名対象(ベクタ family_recovery_complete の undo_sign):
// "GKX-FRUNDO-v1\n" ‖ member_id ‖ "\n" ‖ request_id ‖ "\n" ‖ device_id。復旧の前の account_auth 鍵で署名する。
func FamilyUndoMessage(memberID, requestID, deviceID string) []byte {
	return []byte("GKX-FRUNDO-v1\n" + memberID + "\n" + requestID + "\n" + deviceID)
}

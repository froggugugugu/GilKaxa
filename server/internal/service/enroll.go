package service

import (
	"context"
	"crypto/rand"
	"encoding/json"
	"errors"
	"io"
	"time"

	"gilkaxa/server/internal/store"
)

// T16(新端末登録・復旧・資格情報の変更)が返すエラー。
var (
	// ErrAuthFailed は認証の失敗(未知のメンバー・署名不正・チャレンジの期限切れ / 使用済み / 用途違いのいずれか)。
	// 存在と理由を区別させないため 1 種類にする(API は 401 bad_signature)。
	ErrAuthFailed = errors.New("service: authentication failed")
	// ErrMemberDisabled は署名が正しいメンバーが使えない状態(API は 403 member_disabled)。
	ErrMemberDisabled = errors.New("service: member disabled")
	// ErrCurrentAuthInvalid は PUT /v1/me/credentials の現在のパスワードの証明が不正(API は 403 current_auth_invalid)。
	ErrCurrentAuthInvalid = errors.New("service: current auth proof invalid")
)

// ChallengeTTL は認証チャレンジの有効期間(120 秒、使い捨て)。
const ChallengeTTL = 120 * time.Second

// EnrollService は新端末登録(FR-014)・復旧(FR-009)・資格情報の変更を担う。署名の検証は呼び出し側が渡す関数で行い
// (暗号をサービス層に持ち込まない)、検証・チャレンジの消費・書き込みは 1 トランザクションで行う。
type EnrollService struct {
	st    *store.Store
	clock store.Clock
	rand  io.Reader
}

// NewEnrollService は EnrollService を作る。clock が nil なら実時計。
func NewEnrollService(st *store.Store, clock store.Clock) *EnrollService {
	if clock == nil {
		clock = store.SystemClock
	}
	return &EnrollService{st: st, clock: clock, rand: rand.Reader}
}

// WithRand は乱数源を差し替える(テスト用)。
func (s *EnrollService) WithRand(r io.Reader) *EnrollService { s.rand = r; return s }

// VerifyFunc は検証対象のメンバー(トランザクション内で読んだ現在の行)に対して署名を検証する。
type VerifyFunc func(m store.Member) bool

// IssuedChallenge は発行したチャレンジ。Member は Known=true のときだけ有効。
type IssuedChallenge struct {
	Challenge []byte
	ExpiresAt int64
	Known     bool
	Member    store.Member
}

// IssueChallenge は用途 purpose(store.ChallengeEnroll / store.ChallengeRecover)のチャレンジを作る。
// 既知のメンバーには保存して返す。未知のメンバーには(保存せず)同じ形で返す(Known=false。偽の値は呼び出し側が作る)。
func (s *EnrollService) IssueChallenge(ctx context.Context, purpose, memberID string) (IssuedChallenge, error) {
	ch := make([]byte, 32)
	if _, err := io.ReadFull(s.rand, ch); err != nil {
		return IssuedChallenge{}, err
	}
	out := IssuedChallenge{Challenge: ch, ExpiresAt: s.clock.Now().Add(ChallengeTTL).Unix()}
	err := s.st.Update(ctx, func(q *store.Queries) error {
		m, err := q.GetMember(ctx, memberID)
		if errors.Is(err, store.ErrNotFound) {
			return nil
		} else if err != nil {
			return err
		}
		out.Known, out.Member = true, m
		return q.InsertAuthChallenge(ctx, purpose, ch, memberID, out.ExpiresAt)
	})
	return out, err
}

// EnrollInput は enroll-device の検証済み入力。
type EnrollInput struct {
	MemberID     string
	Challenge    []byte
	DeviceID     string
	DeviceName   string
	DeviceSignPK []byte
}

// Enroll は account_auth 署名(verify)とチャレンジ(用途 enroll)が正しいときだけ端末を登録し、登録後のメンバーを返す。
// 未知のメンバー・署名不正・チャレンジの不正はすべて ErrAuthFailed。署名が正しくメンバーが active でなければ ErrMemberDisabled。
// 端末 ID の衝突は ErrIDConflict。
func (s *EnrollService) Enroll(ctx context.Context, in EnrollInput, verify VerifyFunc) (store.Member, error) {
	var out store.Member
	err := s.st.Update(ctx, func(q *store.Queries) error {
		m, err := q.GetMember(ctx, in.MemberID)
		if errors.Is(err, store.ErrNotFound) {
			return ErrAuthFailed
		} else if err != nil {
			return err
		}
		if !verify(m) {
			return ErrAuthFailed
		}
		if ok, err := q.ConsumeAuthChallenge(ctx, store.ChallengeEnroll, in.Challenge, m.ID); err != nil {
			return err
		} else if !ok {
			return ErrAuthFailed
		}
		if m.Status != "active" {
			return ErrMemberDisabled
		}
		if err := q.InsertDevice(ctx, store.Device{ID: in.DeviceID, MemberID: m.ID, SignPK: in.DeviceSignPK, Name: in.DeviceName, Status: "active"}); err != nil {
			return err
		}
		if err := q.InsertOpsEvent(ctx, "device_enrolled", "member_id="+m.ID+" device_id="+in.DeviceID); err != nil {
			return err
		}
		out = m
		return nil
	})
	return out, mapStoreErr(err)
}

// NewCredentials はパスワード由来の資格情報(検証済みの形式)。AdminSignWrap は管理者のとき必須、member のとき禁止。
type NewCredentials struct {
	KDFSalt       []byte
	KDFParams     KDFParams
	AccountAuthPK []byte
	EWrap         []byte
	AdminSignWrap []byte
}

// NewRecovery は復旧コードの作り直しの内容(検証済みの形式)。
type NewRecovery struct {
	RecoveryWrap   []byte
	RecoveryAuthPK []byte
}

// applyCredentials は役割の整合を検査して資格情報を置き換える(*InputError)。
func applyCredentials(ctx context.Context, q *store.Queries, m store.Member, c NewCredentials) error {
	switch {
	case m.Role == "admin" && len(c.AdminSignWrap) == 0:
		return badInput("admin_sign_wrap is required for an admin")
	case m.Role != "admin" && len(c.AdminSignWrap) != 0:
		return badInput("admin_sign_wrap is not allowed for a member")
	}
	params, err := json.Marshal(c.KDFParams)
	if err != nil {
		return err
	}
	return q.UpdateCredentials(ctx, m.ID, c.KDFSalt, string(params), c.AccountAuthPK, c.EWrap, c.AdminSignWrap)
}

// RecoverInput は recover の検証済み入力。
type RecoverInput struct {
	EnrollInput
	Credentials NewCredentials
}

// Recover は復旧署名(verify。recovery_auth_pk による)とチャレンジ(用途 recover)が正しいときだけ、同じトランザクションで
// (1)端末の登録、(2)資格情報の置き換え、(3)チャレンジの消費、(4)ops_event(member_recovered)の記録を行い、更新後のメンバーを返す。
// recovery_wrap / recovery_auth_pk は変えない。失敗の種類は Enroll と同じ(役割と admin_sign_wrap の不整合は署名が正しいときだけ *InputError)。
// 復旧に管理者の承認は要らない(人間の決定)。
func (s *EnrollService) Recover(ctx context.Context, in RecoverInput, verify VerifyFunc) (store.Member, error) {
	var out store.Member
	err := s.st.Update(ctx, func(q *store.Queries) error {
		m, err := q.GetMember(ctx, in.MemberID)
		if errors.Is(err, store.ErrNotFound) {
			return ErrAuthFailed
		} else if err != nil {
			return err
		}
		if !verify(m) {
			return ErrAuthFailed
		}
		if ok, err := q.ConsumeAuthChallenge(ctx, store.ChallengeRecover, in.Challenge, m.ID); err != nil {
			return err
		} else if !ok {
			return ErrAuthFailed
		}
		if m.Status == "disabled" {
			return ErrMemberDisabled
		}
		if err := applyCredentials(ctx, q, m, in.Credentials); err != nil {
			return err
		}
		if err := q.InsertDevice(ctx, store.Device{ID: in.DeviceID, MemberID: m.ID, SignPK: in.DeviceSignPK, Name: in.DeviceName, Status: "active"}); err != nil {
			return err
		}
		// detail は member_id と device_id だけ(秘密を含めない)。管理者の status の「直近の復旧」が読む。
		if err := q.InsertOpsEvent(ctx, OpsMemberRecovered, "member_id="+m.ID+" device_id="+in.DeviceID); err != nil {
			return err
		}
		out, err = q.GetMember(ctx, m.ID)
		return err
	})
	return out, mapStoreErr(err)
}

// UpdateCredentials は PUT /v1/me/credentials の本体。verify は現在の account_auth_pk による current_auth_sig の検証。
// 検証に失敗すれば ErrCurrentAuthInvalid。credentials / recovery のどちらか(または両方)を 1 トランザクションで置き換える。
// 役割と admin_sign_wrap・recovery_wrap の長さの不整合は *InputError(署名が正しいときだけ到達する)。
func (s *EnrollService) UpdateCredentials(ctx context.Context, memberID string, creds *NewCredentials, rec *NewRecovery, verify VerifyFunc) (store.Member, error) {
	var out store.Member
	err := s.st.Update(ctx, func(q *store.Queries) error {
		m, err := q.GetMember(ctx, memberID)
		if err != nil {
			return err
		}
		if !verify(m) {
			return ErrCurrentAuthInvalid
		}
		if rec != nil {
			want := recoveryWrapMemberLen
			if m.Role == "admin" {
				want = recoveryWrapAdminLen
			}
			if len(rec.RecoveryWrap) != want {
				return badInput("invalid recovery_wrap length")
			}
		}
		if creds != nil {
			if err := applyCredentials(ctx, q, m, *creds); err != nil {
				return err
			}
			if err := q.InsertOpsEvent(ctx, "credentials_changed", "member_id="+m.ID); err != nil {
				return err
			}
		}
		if rec != nil {
			if err := q.UpdateRecovery(ctx, m.ID, rec.RecoveryWrap, rec.RecoveryAuthPK); err != nil {
				return err
			}
			if err := q.InsertOpsEvent(ctx, "recovery_regenerated", "member_id="+m.ID); err != nil {
				return err
			}
		}
		out, err = q.GetMember(ctx, m.ID)
		return err
	})
	return out, mapStoreErr(err)
}

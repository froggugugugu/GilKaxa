package service

import (
	"context"
	"encoding/base64"
	"io"
	"time"

	"gilkaxa/server/internal/ops"
	"gilkaxa/server/internal/store"
)

// 招待の有効期間(OpenAPI CreateInviteRequest)。
const (
	DefaultInviteTTL = 24 * time.Hour
	MinInviteTTL     = 60 * time.Second
	MaxInviteTTL     = 7 * 24 * time.Hour
)

// InviteService は招待トークンの発行を担う。
type InviteService struct {
	st    *store.Store
	clock store.Clock
	rnd   io.Reader
}

// NewInviteService は InviteService を作る。clock が nil なら実時計、rnd が nil なら暗号論的乱数。
func NewInviteService(st *store.Store, clock store.Clock, rnd io.Reader) *InviteService {
	if clock == nil {
		clock = store.SystemClock
	}
	if rnd == nil {
		rnd = ops.NewRand()
	}
	return &InviteService{st: st, clock: clock, rnd: rnd}
}

// Create は管理者 actor が role=member の招待を 1 件発行し、平文トークン(Base64URL・パディングなし・
// 32 バイト乱数)と失効時刻を返す。DB には SHA-256 だけを保存する(ops.HashInviteToken と同じ形式)。
// expiresIn が 0 なら既定の 24 時間。範囲外は *InputError。
func (s *InviteService) Create(ctx context.Context, actor store.Member, expiresIn time.Duration) (token string, expiresAt int64, err error) {
	if actor.Role != "admin" {
		return "", 0, ErrNotAdmin
	}
	if expiresIn == 0 {
		expiresIn = DefaultInviteTTL
	}
	if expiresIn < MinInviteTTL || expiresIn > MaxInviteTTL {
		return "", 0, badInput("expires_in out of range")
	}
	raw := make([]byte, 32)
	if _, err := io.ReadFull(s.rnd, raw); err != nil {
		return "", 0, err
	}
	token = base64.RawURLEncoding.EncodeToString(raw)
	expiresAt = s.clock.Now().Add(expiresIn).Unix()
	by := actor.ID
	err = s.st.Update(ctx, func(q *store.Queries) error {
		return q.InsertInvite(ctx, store.Invite{
			TokenHash: ops.HashInviteToken(token),
			Role:      "member",
			CreatedBy: &by,
			ExpiresAt: expiresAt,
		})
	})
	if err != nil {
		return "", 0, err
	}
	return token, expiresAt, nil
}

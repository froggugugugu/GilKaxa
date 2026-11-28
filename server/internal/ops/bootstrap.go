package ops

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"time"

	"gilkaxa/server/internal/store"
)

// BootstrapInviteTTL は初代管理者の招待の有効期間【仮定】7 日(OpenAPI の expires_in 上限と同じ)。
const BootstrapInviteTTL = 7 * 24 * time.Hour

// EnsureServerID は meta 行を無ければ作り(server_id は初回にランダム生成)、保存済みの server_id を返す。
func EnsureServerID(ctx context.Context, st *store.Store, protoVersion int64) (string, error) {
	id, err := randomHex(16)
	if err != nil {
		return "", err
	}
	if err := st.Update(ctx, func(q *store.Queries) error { return q.EnsureMeta(ctx, id, protoVersion) }); err != nil {
		return "", fmt.Errorf("meta の初期化に失敗: %w", err)
	}
	m, err := st.R.GetMeta(ctx)
	if err != nil {
		return "", fmt.Errorf("meta の読込に失敗: %w", err)
	}
	return m.ServerID, nil
}

// IssueBootstrapInvite は管理者が居なくて未使用の admin 招待も無い時だけ、admin 招待を 1 件発行して
// 平文トークン(Base64URL・パディングなし・32 バイト乱数)を返す。DB には SHA-256 のみ保存する。
// 期限切れで未使用の admin 招待が残っていれば先に削除して発行し直す。
// 発行しなかった時は issued=false(トークンは空)。
func IssueBootstrapInvite(ctx context.Context, st *store.Store, now time.Time, rnd io.Reader) (token string, issued bool, err error) {
	if _, err := st.R.GetAdmin(ctx); err == nil {
		return "", false, nil
	} else if !errors.Is(err, store.ErrNotFound) {
		return "", false, err
	}
	raw := make([]byte, 32)
	if _, err := io.ReadFull(rnd, raw); err != nil {
		return "", false, err
	}
	token = base64.RawURLEncoding.EncodeToString(raw)
	err = st.Update(ctx, func(q *store.Queries) error {
		// 期限切れで未使用の admin 招待は失効させ、再発行できるようにする(管理者が居ない場合だけここに来る)。
		if _, err := q.DeleteExpiredUnusedAdminInvites(ctx, now.Unix()); err != nil {
			return err
		}
		return q.InsertInvite(ctx, store.Invite{
			TokenHash: HashInviteToken(token),
			Role:      "admin",
			ExpiresAt: now.Add(BootstrapInviteTTL).Unix(),
		})
	})
	if errors.Is(err, store.ErrAdminInviteOpen) {
		return "", false, nil // 未使用の admin 招待が既にある(平文は再表示できない)
	}
	if err != nil {
		return "", false, fmt.Errorf("初回の管理者招待の発行に失敗: %w", err)
	}
	return token, true, nil
}

// HashInviteToken は招待トークン文字列(パスの値そのまま)の SHA-256 を返す。invite.token_hash と照合する形式。
func HashInviteToken(token string) []byte {
	h := sha256.Sum256([]byte(token))
	return h[:]
}

// NewRand は暗号論的乱数源。
func NewRand() io.Reader { return rand.Reader }

func randomHex(n int) (string, error) {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	return hex.EncodeToString(b), nil
}

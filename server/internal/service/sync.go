package service

import (
	"context"
	"errors"
	"strconv"
	"strings"

	"gilkaxa/server/internal/store"
)

// 同期の件数の既定と上限(OpenAPI: default 200、maximum 1000)。
const (
	DefaultSyncLimit = 200
	MaxSyncLimit     = 1000
)

// SyncChange は同期の 1 変更。Kind に対応するフィールドだけが入る。
type SyncChange struct {
	Seq        int64
	Kind       string // vault / membership / key_wrap / item
	VaultID    string
	Vault      *store.Vault
	Membership *store.Membership
	// MembershipRemoved が true なら、Membership のメンバーは保管庫から外れた(Membership は外れる直前の値。ADR-020 判断 8)。
	MembershipRemoved bool
	KeyWrap           *store.KeyWrap
	Item              *store.ItemVersion
}

// SyncPage は GET /v1/sync の結果。
type SyncPage struct {
	Changes []SyncChange
	Cursor  int64
	HasMore bool
	HeadSeq int64
	Members []store.Member
	Restore RestoreState
	// RosterVersion は名簿の今の版(無ければ 0)。
	RosterVersion int64
	// RecoveryPending は家族の進行中の家族リカバリーの要求(本人と時刻だけ。ADR-004 改訂 判断 8)。
	RecoveryPending []RecoveryPending
	// FamilyRecoveredAt は呼び出し元のアカウントが最後に家族リカバリーで復旧された時刻(無ければ nil)。
	FamilyRecoveredAt *int64
	// FamilyRecoveryUndoneAt は、その復旧が取り消された時刻(取り消されていなければ nil)。
	FamilyRecoveryUndoneAt *int64
}

// ProtoSharing は共有の保管庫を扱える最小の規約バージョン(ADR-020 D-8)。これより小さい版の端末には個人の保管庫だけを見せる。
const ProtoSharing = 2

// SyncService は呼び出し元がメンバーの保管庫の変更を seq 順に返す(FR-004)。
type SyncService struct {
	st *store.Store
}

// NewSyncService は SyncService を作る。
func NewSyncService(st *store.Store) *SyncService { return &SyncService{st: st} }

// Pull は seq > since の変更を最大 limit 件返す(limit は 1〜MaxSyncLimit に収める)。
//   - 返すのは呼び出し元に membership がある保管庫の変更だけ。key_wrap は呼び出し元宛てのものだけ。
//   - Cursor は走査した最後の seq(変更が無ければ since)。HasMore の間は Cursor を次の since にして繰り返す。
//     他メンバー宛ての key_wrap や物理削除済みの版は出力から省くが、Cursor は進める。
//   - HeadSeq は変更の取得より後に読む(Cursor <= HeadSeq)。Members は全員分。
func (s *SyncService) Pull(ctx context.Context, memberID string, since int64, limit int) (SyncPage, error) {
	return s.PullFor(ctx, memberID, ProtoSharing, since, limit)
}

// PullFor は Pull を、要求の規約バージョン proto に合わせて行う(ADR-020 D-8 / 判断 8)。
//   - proto < ProtoSharing: 個人の保管庫の変更だけを返す(M1 の端末は鍵の世代・送り主つきの包みを扱えない)。
//   - proto >= ProtoSharing: 共有の保管庫も返す。保管庫から外れたことは、membership の変更(MembershipRemoved)として
//     外された本人(その 1 件だけ)と残りのメンバーに届ける。
func (s *SyncService) PullFor(ctx context.Context, memberID string, proto int, since int64, limit int) (SyncPage, error) {
	if limit < 1 {
		limit = DefaultSyncLimit
	}
	if limit > MaxSyncLimit {
		limit = MaxSyncLimit
	}
	// 変更・先頭の seq・メンバー・系統・名簿の版を、1 つの読み取りの取引(同じ時点の DB)で読む。
	// ばらばらに読むと、途中の書き込みで「変更には無いのに head_seq や名簿の版だけ進んだ」応答になる(セキュリティ監査 LOW-8)。
	var page SyncPage
	err := s.st.View(ctx, func(q *store.Queries) error {
		var err error
		page, err = s.pull(ctx, q, memberID, proto >= ProtoSharing, since, limit)
		return err
	})
	if err != nil {
		return SyncPage{}, err
	}
	return page, nil
}

func (s *SyncService) pull(ctx context.Context, q *store.Queries, memberID string, sharing bool, since int64, limit int) (SyncPage, error) {
	raw, err := q.ListChangesForMember(ctx, memberID, sharing, since, limit+1)
	if err != nil {
		return SyncPage{}, err
	}
	page := SyncPage{Cursor: since, Changes: []SyncChange{}}
	if len(raw) > limit {
		page.HasMore = true
		raw = raw[:limit]
	}
	for _, c := range raw {
		page.Cursor = c.Seq
		sc, ok, err := s.resolve(ctx, q, memberID, c)
		if err != nil {
			return SyncPage{}, err
		}
		if ok {
			page.Changes = append(page.Changes, sc)
		}
	}
	if page.HeadSeq, err = q.MaxSeq(ctx); err != nil {
		return SyncPage{}, err
	}
	if page.Members, err = q.ListMembers(ctx); err != nil {
		return SyncPage{}, err
	}
	if page.Restore, err = readRestore(ctx, q); err != nil {
		return SyncPage{}, err
	}
	if page.RosterVersion, err = q.RosterVersion(ctx); err != nil {
		return SyncPage{}, err
	}
	if page.RecoveryPending, _, err = pendingFamilyRecoveries(ctx, q, q.Now()); err != nil {
		return SyncPage{}, err
	}
	if page.FamilyRecoveredAt, page.FamilyRecoveryUndoneAt, err = q.FamilyRecoveryMarks(ctx, memberID); err != nil {
		return SyncPage{}, err
	}
	return page, nil
}

// resolve は change_log 行を実体に解決する。出力しない変更は ok=false。
func (s *SyncService) resolve(ctx context.Context, q *store.Queries, memberID string, c store.Change) (SyncChange, bool, error) {
	out := SyncChange{Seq: c.Seq, Kind: c.Kind, VaultID: c.VaultID}
	var err error
	switch c.Kind {
	case "vault":
		var v store.Vault
		if v, err = q.GetVault(ctx, c.VaultID); err == nil {
			out.Vault = &v
		}
	case "membership":
		// ref = "vault_id:member_id"
		parts := strings.Split(c.Ref, ":")
		if len(parts) != 2 {
			return out, false, nil
		}
		var m store.Membership
		if m, err = q.GetMembership(ctx, parts[0], parts[1]); err == nil {
			out.Membership = &m
		} else if errors.Is(err, store.ErrNotFound) {
			// 外れた記録があり、この変更がその 1 件なら「外れた」として届ける。それより古い変更は省く。
			var r store.MembershipRemoved
			if r, err = q.GetMembershipRemoved(ctx, parts[0], parts[1]); err == nil {
				if r.Seq != c.Seq {
					return out, false, nil
				}
				out.Membership = &store.Membership{VaultID: r.VaultID, MemberID: r.MemberID, Role: r.Role, KeyGeneration: r.KeyGeneration}
				out.MembershipRemoved = true
			}
		}
	case "key_wrap":
		// ref = "vault_id:member_id:generation"。他メンバー宛ては返さない。
		parts := strings.Split(c.Ref, ":")
		if len(parts) != 3 || parts[1] != memberID {
			return out, false, nil
		}
		gen, perr := strconv.ParseInt(parts[2], 10, 64)
		if perr != nil {
			return out, false, nil
		}
		var w store.KeyWrap
		if w, err = q.GetKeyWrap(ctx, parts[0], parts[1], gen); err == nil {
			out.KeyWrap = &w
		}
	case "item":
		// ref = "item_id:version"
		i := strings.LastIndexByte(c.Ref, ':')
		if i < 0 {
			return out, false, nil
		}
		ver, perr := strconv.ParseInt(c.Ref[i+1:], 10, 64)
		if perr != nil {
			return out, false, nil
		}
		var v store.ItemVersion
		if v, err = q.GetItemVersion(ctx, c.VaultID, c.Ref[:i], ver); err == nil {
			out.Item = &v
		}
	default:
		return out, false, nil
	}
	if errors.Is(err, store.ErrNotFound) {
		return out, false, nil // 物理削除済み(削除ジョブ)・取り消された変更
	}
	return out, err == nil, err
}

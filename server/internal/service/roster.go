package service

import (
	"context"
	"encoding/json"
	"errors"
	"unicode/utf8"

	"gilkaxa/server/internal/store"
)

// 名簿(管理者が署名したメンバーの一覧。ADR-020 判断 3)。
// サーバーは形と版の大小だけを確かめて保存する。署名は検証しない(検証は端末。サーバーは管理者の署名公開鍵を持たない)。

// ErrRosterNotFound は名簿がまだ 1 度も登録されていない(404)。
var ErrRosterNotFound = errors.New("service: roster not found")

// RosterConflictError は名簿の版が今の版以下(409 roster_version_conflict)。Current は今の版(無ければ 0)。
type RosterConflictError struct {
	Current int64
}

func (e *RosterConflictError) Error() string { return "service: roster version conflict" }

// 名簿の上限。家族の規模なので小さくてよい。
const (
	MaxRosterMembers = 200
	maxRosterName    = 100
)

// RosterMember は名簿の 1 人。PersonalPK は Base64 の文字列のまま持つ(署名対象が Base64 を連結するため。形は API 層が確かめる)。
type RosterMember struct {
	MemberID    string `json:"member_id"`
	PersonalPK  string `json:"personal_pk"`
	DisplayName string `json:"display_name"`
	Status      string `json:"status"`
}

// RosterInput は検証前の名簿(署名は Base64 復号後の 64 バイト)。
type RosterInput struct {
	Version int64
	Members []RosterMember
	Sig     []byte
}

// Roster は保存済みの名簿。
type Roster struct {
	Version  int64
	Members  []RosterMember
	Sig      []byte
	PostedAt int64
}

// validateRoster は名簿の形を確かめる: 版は 1 以上、人数は 1〜MaxRosterMembers、member_id は昇順で重複なし、
// 状態は active / disabled(承認待ちの人は入れない)、表示名は 1〜100 文字。
func validateRoster(in RosterInput) error {
	if in.Version < 1 {
		return badInput("invalid roster version")
	}
	if len(in.Sig) != 64 {
		return badInput("invalid roster signature")
	}
	if len(in.Members) < 1 || len(in.Members) > MaxRosterMembers {
		return badInput("invalid roster size")
	}
	prev := ""
	for _, m := range in.Members {
		if m.MemberID <= prev {
			return badInput("roster members must be sorted by member_id without duplicates")
		}
		prev = m.MemberID
		if m.Status != "active" && m.Status != "disabled" {
			return badInput("invalid roster member status")
		}
		if n := utf8.RuneCountInString(m.DisplayName); !utf8.ValidString(m.DisplayName) || n < 1 || n > maxRosterName {
			return badInput("invalid roster display_name")
		}
	}
	return nil
}

// putRoster は名簿を置き換える(トランザクション内で呼ぶ)。版が今の版以下なら *RosterConflictError。
func putRoster(ctx context.Context, q *store.Queries, in RosterInput, deviceID string) error {
	if err := validateRoster(in); err != nil {
		return err
	}
	cur, err := q.RosterVersion(ctx)
	if err != nil {
		return err
	}
	if in.Version <= cur {
		return &RosterConflictError{Current: cur}
	}
	members, err := json.Marshal(in.Members)
	if err != nil {
		return err
	}
	return q.PutRoster(ctx, store.Roster{Version: in.Version, Members: string(members), Sig: in.Sig, PostedByDevice: deviceID})
}

// RosterService は名簿の読み書き。
type RosterService struct{ st *store.Store }

// NewRosterService は RosterService を作る。
func NewRosterService(st *store.Store) *RosterService { return &RosterService{st: st} }

// Get は最新の名簿を返す。無ければ ErrRosterNotFound。認証済みのメンバーなら誰でも読める(検証は端末)。
func (s *RosterService) Get(ctx context.Context) (Roster, error) {
	r, err := s.st.R.GetRoster(ctx)
	if errors.Is(err, store.ErrNotFound) {
		return Roster{}, ErrRosterNotFound
	}
	if err != nil {
		return Roster{}, err
	}
	return rosterFromStore(r)
}

// Put は管理者 actor が名簿を新しい版に置き換え、保存した名簿を返す。管理者以外は ErrNotAdmin、形の不正は *InputError、
// 版が今の版以下なら *RosterConflictError。
func (s *RosterService) Put(ctx context.Context, actor store.Member, in RosterInput, deviceID string) (Roster, error) {
	if actor.Role != "admin" {
		return Roster{}, ErrNotAdmin
	}
	var out Roster
	err := s.st.Update(ctx, func(q *store.Queries) error {
		if err := putRoster(ctx, q, in, deviceID); err != nil {
			return err
		}
		r, err := q.GetRoster(ctx)
		if err != nil {
			return err
		}
		out, err = rosterFromStore(r)
		return err
	})
	return out, err
}

func rosterFromStore(r store.Roster) (Roster, error) {
	out := Roster{Version: r.Version, Sig: r.Sig, PostedAt: r.PostedAt}
	if err := json.Unmarshal([]byte(r.Members), &out.Members); err != nil {
		return Roster{}, err
	}
	return out, nil
}

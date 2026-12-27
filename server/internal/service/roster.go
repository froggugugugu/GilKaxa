package service

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"strconv"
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
	// MaxRosterVersionStep は 1 回の置き換えで版を進められる幅の上限。
	// 端末は受け入れた版より小さい名簿を拒むので、版を極端に大きくされると以後の名簿を出せなくなる。
	MaxRosterVersionStep = 1000
)

// OpsRosterReplaced は名簿の置き換えの ops_event.kind。detail は版と端末の ID だけ。
const OpsRosterReplaced = "roster_replaced"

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
// 署名は検証しないが、サーバーが知っている事実との食い違いは拒む(*InputError。セキュリティ監査 HIGH-1 / LOW-5 / LOW-6):
//   - 版は今の版 + MaxRosterVersionStep まで。
//   - 載せる人はメンバー表に居て、personal_pk と状態(active / disabled)がメンバー表と同じ。承認待ちの人は載せられない。
//   - 前の名簿に載っていた人を除けない(家族から削除した人は disabled で残す。受け入れ済みの世代の包みの送り主の
//     公開鍵を、残ったメンバーの端末が確かめられるようにするため)。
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
	if in.Version-cur > MaxRosterVersionStep {
		return badInput("roster version advances too far")
	}
	listed := map[string]bool{}
	for _, rm := range in.Members {
		m, err := q.GetMember(ctx, rm.MemberID)
		if errors.Is(err, store.ErrNotFound) {
			return badInput("roster member does not exist")
		} else if err != nil {
			return err
		}
		if rm.PersonalPK != base64.StdEncoding.EncodeToString(m.PersonalPK) {
			return badInput("roster personal_pk does not match the member")
		}
		if rm.Status != m.Status {
			return badInput("roster status does not match the member")
		}
		listed[rm.MemberID] = true
	}
	if cur > 0 {
		prev, err := q.GetRoster(ctx)
		if err != nil {
			return err
		}
		old, err := rosterFromStore(prev)
		if err != nil {
			return err
		}
		for _, om := range old.Members {
			if !listed[om.MemberID] {
				return badInput("roster must keep every member of the previous roster")
			}
		}
	}
	members, err := json.Marshal(in.Members)
	if err != nil {
		return err
	}
	if err := q.PutRoster(ctx, store.Roster{Version: in.Version, Members: string(members), Sig: in.Sig, PostedByDevice: deviceID}); err != nil {
		return err
	}
	return q.InsertOpsEvent(ctx, OpsRosterReplaced, "version="+strconv.FormatInt(in.Version, 10)+" device_id="+deviceID)
}

// rosterHas は名簿の入力に memberID が載っているかを返す(状態と公開鍵の照合は putRoster が行う)。
func rosterHas(in RosterInput, memberID string) bool {
	for _, m := range in.Members {
		if m.MemberID == memberID {
			return true
		}
	}
	return false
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

package service

import (
	"context"
	"errors"
	"time"

	"gilkaxa/server/internal/store"
)

// 家族リカバリー(FR-023。ADR-004 改訂)。サーバーは時計と 2 つの断片のうち 1 つを持つだけで、復旧の秘密 RS は持たない。
// 暗号の処理(断片の保存時の暗号化・一時公開鍵宛ての封・完了の署名の検証)は呼び出し側(api)が行い、
// このサービスは状態と時刻の規則だけを持つ(規則の正は protocol/vectors/family_recovery_state.json)。

const (
	// FamilyRecoveryWait は要求の開始(承認)から断片を渡すまでの待機(判断 4)。
	FamilyRecoveryWait = store.RecoveryWait
	// FamilyRecoveryCollectWindow は待機が明けてから失効するまでの期間。
	FamilyRecoveryCollectWindow = store.RecoveryCollectWindow
	// FamilyRecoveryHistory は状態の一覧に出す期間(終わった要求を含む)。
	FamilyRecoveryHistory = 30 * 24 * time.Hour

	// RecoveryReady は「48 時間が過ぎ、受け取れる」。保存はせず、保存された状態(waiting)と時刻から決める。
	RecoveryReady = "ready"

	// OpsFamilyRecoveryRequested / OpsMemberFamilyRecovered は ops_event の種類(detail は ID だけ。秘密を含めない)。
	OpsFamilyRecoveryRequested = "family_recovery_requested"
	// OpsFamilyRecoveryCollected は断片を初めて渡した記録(渡った事実は、要求が止められても残す)。
	OpsFamilyRecoveryCollected = "family_recovery_collected"
	OpsMemberFamilyRecovered   = store.OpsKindMemberFamilyRecovered

	familyWrapMemberLen = 72
	familyWrapAdminLen  = 104
)

// 家族リカバリーのサービスが返すエラー。
var (
	// ErrNotApprover は、呼び出し元がその本人の承認者ではない(設定の無い本人・居ない本人も同じ。403 not_approver)。
	ErrNotApprover = errors.New("service: not the approver")
	// ErrRecoveryRequestExists は同じ本人への進行中の要求がある(409 recovery_request_exists)。
	ErrRecoveryRequestExists = errors.New("service: recovery request already exists")
	// ErrRecoveryRequestNotFound は要求が無い、または呼び出し元が本人でも承認者でもない(404)。
	ErrRecoveryRequestNotFound = errors.New("service: recovery request not found")
	// ErrRecoveryRequestClosed は完了・失効した要求への停止(409 recovery_request_closed)。
	ErrRecoveryRequestClosed = errors.New("service: recovery request closed")
	// ErrRecoveryNotAvailable は断片を渡せない(無い・48 時間より前・停止・失効・完了。理由は区別しない。404 recovery_not_available)。
	ErrRecoveryNotAvailable = errors.New("service: recovery not available")
)

// RecoveryConfigConflictError は設定の版が今の版以下(409 recovery_config_version_conflict)。Current は今の版。
type RecoveryConfigConflictError struct{ Current int64 }

func (e *RecoveryConfigConflictError) Error() string {
	return "service: recovery config version conflict"
}

// FamilyRecoveryService は家族リカバリーの設定と要求を扱う。
type FamilyRecoveryService struct {
	st    *store.Store
	clock store.Clock
}

// NewFamilyRecoveryService は FamilyRecoveryService を作る。clock が nil なら実時計。
func NewFamilyRecoveryService(st *store.Store, clock store.Clock) *FamilyRecoveryService {
	if clock == nil {
		clock = store.SystemClock
	}
	return &FamilyRecoveryService{st: st, clock: clock}
}

// RecoveryEffectiveState は、保存された状態と時刻から、表示と判定に使う状態を決める。
// 終わった状態はそのまま。待機が明けてから 7 日で expired。collected はそのまま。48 時間が過ぎた waiting は ready。
func RecoveryEffectiveState(r store.RecoveryRequest, now int64) string {
	switch r.State {
	case store.RecoveryWaiting, store.RecoveryCollected:
	default:
		return r.State
	}
	available := r.RequestedAt + int64(FamilyRecoveryWait/time.Second)
	switch {
	case now >= available+int64(FamilyRecoveryCollectWindow/time.Second):
		return store.RecoveryExpired
	case r.State == store.RecoveryCollected:
		return store.RecoveryCollected
	case now >= available:
		return RecoveryReady
	}
	return store.RecoveryWaiting
}

func recoveryLive(state string) bool {
	return state == store.RecoveryWaiting || state == RecoveryReady || state == store.RecoveryCollected
}

func recoveryCollectable(state string) bool {
	return state == RecoveryReady || state == store.RecoveryCollected
}

// RecoveryRequestView は要求と、時刻から決めた状態。
type RecoveryRequestView struct {
	store.RecoveryRequest
	EffectiveState string
	AvailableAt    int64
	ExpiresAt      int64
}

func newRecoveryRequestView(r store.RecoveryRequest, now int64) RecoveryRequestView {
	avail := r.RequestedAt + int64(FamilyRecoveryWait/time.Second)
	return RecoveryRequestView{RecoveryRequest: r, EffectiveState: RecoveryEffectiveState(r, now),
		AvailableAt: avail, ExpiresAt: avail + int64(FamilyRecoveryCollectWindow/time.Second)}
}

func (s *FamilyRecoveryService) view(r store.RecoveryRequest) RecoveryRequestView {
	return newRecoveryRequestView(r, s.clock.Now().Unix())
}

// FamilyConfigView は GET /v1/recovery/config の内容。Config は未設定なら nil。Approver は Config の承認者(M2 は 1 人)。
type FamilyConfigView struct {
	Config      *store.RecoveryConfig
	Approver    string
	ApproverFor []store.RecoveryShare
}

func readFamilyConfig(ctx context.Context, q *store.Queries, memberID string) (FamilyConfigView, error) {
	var out FamilyConfigView
	c, err := q.GetRecoveryConfig(ctx, memberID)
	switch {
	case err == nil:
		shares, err := q.ListRecoveryShares(ctx, memberID)
		if err != nil {
			return out, err
		}
		if len(shares) > 0 { // 断片の無い設定は使えないので、未設定として見せる
			out.Config, out.Approver = &c, shares[0].ApproverMember
		}
	case !errors.Is(err, store.ErrNotFound):
		return out, err
	}
	out.ApproverFor, err = q.ListRecoverySharesByApprover(ctx, memberID)
	return out, err
}

// GetConfig は自分の設定と、自分が承認者になっている相手の一覧を返す。
func (s *FamilyRecoveryService) GetConfig(ctx context.Context, memberID string) (FamilyConfigView, error) {
	return readFamilyConfig(ctx, s.st.R, memberID)
}

// FamilyConfigInput は PUT /v1/recovery/config の検証済み入力。ShareSrvEnc は保存する形(呼び出し側が暗号化済み)。
type FamilyConfigInput struct {
	Version       int64
	ApproverID    string
	ShareSrvEnc   []byte
	ApproverShare []byte
	FamilyWrap    []byte
	FamilyAuthPK  []byte
}

// PutConfig は家族リカバリーを設定する・設定し直す。判定順は 権限 → 存在 → 状態。
//   - 本人が active でない: ErrMemberNotApproved。
//   - 承認者が自分自身・family_wrap の長さが役割と合わない: *InputError。
//   - 承認者が居ない: ErrMemberNotFound。active でない: ErrMemberNotActive。
//   - 版が今の版以下: *RecoveryConfigConflictError。
//
// 設定し直すと、古い断片を消し、本人への進行中の要求を失効させる(同じ取引)。
//
// verify は、今の account_auth_pk による current_auth_sig の検証(今のパスワードを知っている証明。解錠したままの端末を
// 手にしただけの相手に、承認者を自分へ替えさせない。M-1)。取引の中で読み直したメンバーで確かめ、合わなければ ErrCurrentAuthInvalid。
func (s *FamilyRecoveryService) PutConfig(ctx context.Context, actor store.Member, in FamilyConfigInput, verify VerifyFunc) (FamilyConfigView, error) {
	if actor.Status != "active" {
		return FamilyConfigView{}, ErrMemberNotApproved
	}
	want := familyWrapMemberLen
	if actor.Role == "admin" {
		want = familyWrapAdminLen
	}
	if in.ApproverID == actor.ID || len(in.FamilyWrap) != want || in.Version < 1 {
		return FamilyConfigView{}, badInput("invalid recovery config")
	}
	var out FamilyConfigView
	err := s.st.Update(ctx, func(q *store.Queries) error {
		// 取引の中で読み直した状態で確かめる(家族の削除と競合しても、削除された人の設定を残さない)
		me, err := q.GetMember(ctx, actor.ID)
		if err != nil {
			return err
		}
		if me.Status != "active" {
			return ErrMemberNotApproved
		}
		if (me.Role == "admin") != (actor.Role == "admin") {
			return badInput("invalid recovery config")
		}
		if !verify(me) {
			return ErrCurrentAuthInvalid
		}
		ap, err := q.GetMember(ctx, in.ApproverID)
		if errors.Is(err, store.ErrNotFound) {
			return ErrMemberNotFound
		} else if err != nil {
			return err
		}
		if ap.Status != "active" {
			return ErrMemberNotActive
		}
		if err := requireActiveInRoster(ctx, q, actor.ID, in.ApproverID); err != nil {
			return err
		}
		cur, err := q.GetRecoveryConfig(ctx, actor.ID)
		if err == nil && in.Version <= cur.Version {
			return &RecoveryConfigConflictError{Current: cur.Version}
		} else if err != nil && !errors.Is(err, store.ErrNotFound) {
			return err
		}
		if err := q.ExpireRecoveryRequestsForMember(ctx, actor.ID); err != nil {
			return err
		}
		if err := q.PutRecoveryConfig(ctx, store.RecoveryConfig{MemberID: actor.ID, Version: in.Version, FamilyWrap: in.FamilyWrap, FamilyAuthPK: in.FamilyAuthPK},
			[]store.RecoveryShare{{ApproverMember: in.ApproverID, ShareSrvEnc: in.ShareSrvEnc, ApproverShare: in.ApproverShare}}); err != nil {
			return err
		}
		if err := q.InsertOpsEvent(ctx, "family_recovery_configured", "member_id="+actor.ID); err != nil {
			return err
		}
		out, err = readFamilyConfig(ctx, q, actor.ID)
		return err
	})
	return out, err
}

// DeleteConfig は設定をやめる(未設定でも成功)。本人への進行中の要求を失効させる。
func (s *FamilyRecoveryService) DeleteConfig(ctx context.Context, memberID string) (FamilyConfigView, error) {
	var out FamilyConfigView
	err := s.st.Update(ctx, func(q *store.Queries) error {
		if err := dropFamilyRecovery(ctx, q, memberID); err != nil {
			return err
		}
		var err error
		out, err = readFamilyConfig(ctx, q, memberID)
		return err
	})
	return out, err
}

// ErrNotInRoster は、名簿がまだ無いか、本人か承認者が名簿に active で載っていない(409 not_in_roster)。
var ErrNotInRoster = errors.New("service: member not active in roster")

// requireActiveInRoster は、ids の全員が今の名簿に active で載っていることを確かめる(合わなければ ErrNotInRoster)。
// 新しい端末は、受け取った材料を名簿で確かめる(ADR-004 H-2)。名簿に載っていない組み合わせの設定・要求は、
// 48 時間待った後に端末で必ず失敗するので、サーバーが入口で断る。署名は確かめない(確かめるのは端末)。
func requireActiveInRoster(ctx context.Context, q *store.Queries, ids ...string) error {
	sr, err := q.GetRoster(ctx)
	if errors.Is(err, store.ErrNotFound) {
		return ErrNotInRoster
	} else if err != nil {
		return err
	}
	ros, err := rosterFromStore(sr)
	if err != nil {
		return err
	}
	active := map[string]bool{}
	for _, m := range ros.Members {
		active[m.MemberID] = m.Status == "active"
	}
	for _, id := range ids {
		if !active[id] {
			return ErrNotInRoster
		}
	}
	return nil
}

// dropFamilyRecovery は本人の設定と断片を消し、進行中の要求を失効させる。
func dropFamilyRecovery(ctx context.Context, q *store.Queries, memberID string) error {
	if err := q.ExpireRecoveryRequestsForMember(ctx, memberID); err != nil {
		return err
	}
	return q.DeleteRecoveryConfig(ctx, memberID)
}

// endRecoveryRequest は進行中の要求 r を止める・失効させる(state は cancelled / expired)。一時公開鍵と承認者の包みは消える。
// 断片がすでに渡っていた(collected)なら、本人の設定も同じ取引で消す: 新しい端末は RS を組み立てられる状態なので、
// 設定を残すと、同じ RS で次の要求を狙える。本人は設定し直す(新しい RS)。
func endRecoveryRequest(ctx context.Context, q *store.Queries, r store.RecoveryRequest, state string, device *string) error {
	if err := q.EndRecoveryRequest(ctx, r.ID, state, device); err != nil {
		return err
	}
	if r.State != store.RecoveryCollected {
		return nil
	}
	return dropFamilyRecovery(ctx, q, r.MemberID)
}

// expireRecoveryStartedBy は、端末 deviceID が始めた進行中の要求を失効させる(端末の無効化と同じ取引。
// 盗まれた・手放した承認者の端末が始めた要求を、端末を止めた後に生かしておかない)。失効させた件数を返す。
func expireRecoveryStartedBy(ctx context.Context, q *store.Queries, deviceID string) (int, error) {
	open, err := q.ListOpenRecoveryRequests(ctx)
	if err != nil {
		return 0, err
	}
	n := 0
	for _, r := range open {
		if r.StartedByDevice != deviceID {
			continue
		}
		if err := endRecoveryRequest(ctx, q, r, store.RecoveryExpired, nil); err != nil {
			return n, err
		}
		n++
	}
	return n, nil
}

// purgeFamilyRecoveryFor は、家族から外れるメンバーに関わる家族リカバリーを片付ける(家族の削除と同じ取引。判断 7)。
// 本人としての設定と要求を消し、承認者として預かっていた相手の設定も消す(承認者の居ない設定は使えない。相手は設定し直す)。
func purgeFamilyRecoveryFor(ctx context.Context, q *store.Queries, memberID string) error {
	if err := dropFamilyRecovery(ctx, q, memberID); err != nil {
		return err
	}
	held, err := q.ListRecoverySharesByApprover(ctx, memberID)
	if err != nil {
		return err
	}
	for _, sh := range held {
		if err := dropFamilyRecovery(ctx, q, sh.MemberID); err != nil {
			return err
		}
	}
	return nil
}

// StartRecoveryInput は POST /v1/recovery/requests の検証済み入力。
type StartRecoveryInput struct {
	ID           string
	MemberID     string
	DeviceID     string // 要求を始めた承認者の端末
	EphemeralPK  []byte
	HandoffShare []byte
}

// Start は復旧の要求を始める。始められるのは、その本人の承認者(active)だけ。
//   - 承認者でない・設定が無い・本人が居ない: ErrNotApprover(区別しない)。
//   - 同じ本人への進行中の要求がある: ErrRecoveryRequestExists。ID の重複: ErrIDConflict。
//
// 要求の時刻(サーバーの時計)を記録し、48 時間の待機を始める。
func (s *FamilyRecoveryService) Start(ctx context.Context, approver store.Member, in StartRecoveryInput) (RecoveryRequestView, error) {
	if approver.Status != "active" {
		return RecoveryRequestView{}, ErrNotApprover
	}
	// 時間で失効した要求を先に片付ける(断片が渡ったまま失効した要求の設定は、ここで消える)。
	// 別の取引にする(この後の開始が断られても、片付けは残す)。
	if err := s.st.Update(ctx, func(q *store.Queries) error {
		_, _, err := q.SweepRecoveryRequests(ctx, 0)
		return err
	}); err != nil {
		return RecoveryRequestView{}, err
	}
	var out store.RecoveryRequest
	err := s.st.Update(ctx, func(q *store.Queries) error {
		sh, err := q.GetRecoveryShare(ctx, in.MemberID, approver.ID)
		if errors.Is(err, store.ErrNotFound) {
			return ErrNotApprover
		} else if err != nil {
			return err
		}
		if err := requireActiveInRoster(ctx, q, in.MemberID, approver.ID); err != nil {
			return err
		}
		now := s.clock.Now().Unix()
		existing, err := q.ListRecoveryRequestsForMember(ctx, in.MemberID, 0)
		if err != nil {
			return err
		}
		for _, r := range existing {
			if recoveryLive(RecoveryEffectiveState(r, now)) {
				return ErrRecoveryRequestExists
			}
		}
		if err := q.InsertRecoveryRequest(ctx, store.RecoveryRequest{ID: in.ID, MemberID: in.MemberID, ApproverMember: approver.ID,
			ConfigVersion: sh.Version, EphemeralPK: in.EphemeralPK, HandoffShare: in.HandoffShare, StartedByDevice: in.DeviceID}); err != nil {
			return err
		}
		if err := q.InsertOpsEvent(ctx, OpsFamilyRecoveryRequested, "member_id="+in.MemberID+" approver_id="+approver.ID); err != nil {
			return err
		}
		out, err = q.GetRecoveryRequest(ctx, in.ID)
		return err
	})
	if errors.Is(err, store.ErrAlreadyExists) {
		return RecoveryRequestView{}, ErrIDConflict
	}
	if err != nil {
		return RecoveryRequestView{}, err
	}
	return s.view(out), nil
}

// RecoveryPending は家族の進行中の要求(本人と時刻だけ)。
type RecoveryPending struct {
	MemberID    string
	RequestedAt int64
	AvailableAt int64
}

// FamilyRecoveryStatus は GET /v1/recovery/status の内容。
type FamilyRecoveryStatus struct {
	Now      int64
	Incoming []RecoveryRequestView
	Approved []RecoveryRequestView
	Family   []RecoveryPending
	// Undos は、要求した端末が取り消せる完了(新しい順。無ければ空)。
	Undos []RecoveryUndoView
}

// RecoveryUndoView は取り消せる完了。KDFSalt / KDFParams は復旧の前の値(公開の値。前から有った端末が、
// 前のパスワードから前の account_auth 鍵を導くのに使う)。
type RecoveryUndoView struct {
	RequestID   string
	CompletedAt int64
	ExpiresAt   int64
	KDFSalt     []byte
	KDFParams   string
}

// Status は自分への要求・自分が始めた要求(直近 30 日)と、家族の進行中の要求、device が取り消せる完了を返す。
// watchOnly(無効化された端末。M-3)のときは、自分への進行中の要求と、device が取り消せる完了だけを返す。
func (s *FamilyRecoveryService) Status(ctx context.Context, memberID string, device store.Device, watchOnly bool) (FamilyRecoveryStatus, error) {
	now := s.clock.Now().Unix()
	out := FamilyRecoveryStatus{Now: now, Incoming: []RecoveryRequestView{}, Approved: []RecoveryRequestView{}, Family: []RecoveryPending{},
		Undos: []RecoveryUndoView{}}
	// 複数の表を読むので、1 つの読み取り取引で同じ時点を見る
	err := s.st.View(ctx, func(q *store.Queries) error {
		var err error
		out, err = s.status(ctx, q, out, memberID, device, watchOnly)
		return err
	})
	return out, err
}

func (s *FamilyRecoveryService) status(ctx context.Context, q *store.Queries, out FamilyRecoveryStatus, memberID string, device store.Device, watchOnly bool) (FamilyRecoveryStatus, error) {
	now := out.Now
	since := now - int64(FamilyRecoveryHistory/time.Second)
	in, err := q.ListRecoveryRequestsForMember(ctx, memberID, since)
	if err != nil {
		return out, err
	}
	for _, r := range in {
		if v := s.view(r); !watchOnly || recoveryLive(v.EffectiveState) {
			out.Incoming = append(out.Incoming, v)
		}
	}
	undos, err := q.ListRecoveryUndo(ctx, memberID)
	if err != nil {
		return out, err
	}
	for _, u := range undos {
		if deviceMayUndo(device, memberID, u) {
			out.Undos = append(out.Undos, RecoveryUndoView{RequestID: u.RequestID, CompletedAt: u.CompletedAt,
				ExpiresAt: u.CompletedAt + int64(store.RecoveryUndoWindow/time.Second), KDFSalt: u.KDFSalt, KDFParams: u.KDFParams})
		}
	}
	if watchOnly {
		return out, nil
	}
	ap, err := q.ListRecoveryRequestsByApprover(ctx, memberID, since)
	if err != nil {
		return out, err
	}
	for _, r := range ap {
		out.Approved = append(out.Approved, s.view(r))
	}
	out.Family, _, err = pendingFamilyRecoveries(ctx, q, now)
	return out, err
}

// pendingFamilyRecoveries は進行中の要求を、家族向けの形(本人と時刻だけ)と、管理者向けの形で返す。
func pendingFamilyRecoveries(ctx context.Context, q *store.Queries, now int64) ([]RecoveryPending, []store.RecoveryRequest, error) {
	open, err := q.ListOpenRecoveryRequests(ctx)
	if err != nil {
		return nil, nil, err
	}
	pend, live := []RecoveryPending{}, []store.RecoveryRequest{}
	for _, r := range open {
		if !recoveryLive(RecoveryEffectiveState(r, now)) {
			continue
		}
		pend = append(pend, RecoveryPending{MemberID: r.MemberID, RequestedAt: r.RequestedAt,
			AvailableAt: r.RequestedAt + int64(FamilyRecoveryWait/time.Second)})
		live = append(live, r)
	}
	return pend, live, nil
}

// Cancel は要求を止める。止められるのは本人・その要求の承認者・管理者(ADR-004 改訂の脅威の表:
// 「本人・家族・管理者の誰かが気づけば、止められる」。管理者は GET /v1/admin/status と通知メールで要求を知る)。
//   - 無い要求・上のどれでもない: ErrRecoveryRequestNotFound(区別しない)。
//   - 完了・失効: ErrRecoveryRequestClosed。停止済みは何も変えずに成功。
//
// 断片がすでに渡っていた要求を止めると、本人の設定も消える(endRecoveryRequest)。
//
// ownOnly(無効化された端末。M-3)のときは、自分のアカウントへの要求だけを止められる(承認者・管理者としては止められない)。
func (s *FamilyRecoveryService) Cancel(ctx context.Context, actor store.Member, deviceID, requestID string, ownOnly bool) (RecoveryRequestView, error) {
	var out store.RecoveryRequest
	err := s.st.Update(ctx, func(q *store.Queries) error {
		r, err := q.GetRecoveryRequest(ctx, requestID)
		allowed := err == nil && (r.MemberID == actor.ID || (!ownOnly && (r.ApproverMember == actor.ID || actor.Role == "admin")))
		if errors.Is(err, store.ErrNotFound) || (err == nil && !allowed) {
			return ErrRecoveryRequestNotFound
		} else if err != nil {
			return err
		}
		out = r
		switch eff := RecoveryEffectiveState(r, s.clock.Now().Unix()); {
		case eff == store.RecoveryCancelled:
			return nil
		case !recoveryLive(eff):
			return ErrRecoveryRequestClosed
		}
		if err := endRecoveryRequest(ctx, q, r, store.RecoveryCancelled, &deviceID); err != nil {
			return err
		}
		if err := q.InsertOpsEvent(ctx, "family_recovery_cancelled", "member_id="+r.MemberID+" by="+actor.ID); err != nil {
			return err
		}
		out, err = q.GetRecoveryRequest(ctx, r.ID)
		return err
	})
	if err != nil {
		return RecoveryRequestView{}, err
	}
	return s.view(out), nil
}

// RecoveryCollected は Collect が返す材料。ShareSrvEnc は保存された形(呼び出し側が開いて、一時公開鍵宛てに封じ直す)。
// Roster は管理者が署名した名簿(まだ登録されていなければ nil)。新しい端末が、承認者と本人の公開鍵を確かめるのに使う。
type RecoveryCollected struct {
	Request     store.RecoveryRequest
	ShareSrvEnc []byte
	FamilyWrap  []byte
	ApproverPK  []byte
	Roster      *Roster
}

// Collect は、48 時間が過ぎ・止められておらず・失効していない要求の断片と封筒を返し、要求を collected にする。
// それ以外(無い ID を含む)は、すべて ErrRecoveryNotAvailable。失効までは何度でも呼べる。
// seal は、返す材料から応答(一時公開鍵宛ての封)を作る処理。seal が失敗したら要求の状態を変えない
// (封じられなかった = 断片は渡っていないのに、渡したことにしない)。初めて渡したときだけ ops_event に記録する。
func (s *FamilyRecoveryService) Collect(ctx context.Context, requestID string, seal func(RecoveryCollected) error) error {
	return s.st.Update(ctx, func(q *store.Queries) error {
		r, cfg, sh, err := s.collectable(ctx, q, requestID)
		if err != nil {
			return err
		}
		ap, err := q.GetMember(ctx, r.ApproverMember)
		if err != nil {
			return err
		}
		out := RecoveryCollected{Request: r, ShareSrvEnc: sh.ShareSrvEnc, FamilyWrap: cfg.FamilyWrap, ApproverPK: ap.PersonalPK}
		if sr, err := q.GetRoster(ctx); err == nil {
			ros, err := rosterFromStore(sr)
			if err != nil {
				return err
			}
			out.Roster = &ros
		} else if !errors.Is(err, store.ErrNotFound) {
			return err
		}
		if err := seal(out); err != nil {
			return err
		}
		if r.State != store.RecoveryWaiting {
			return nil
		}
		if err := q.MarkRecoveryCollected(ctx, r.ID); err != nil {
			return err
		}
		return q.InsertOpsEvent(ctx, OpsFamilyRecoveryCollected, "member_id="+r.MemberID+" request_id="+r.ID)
	})
}

// collectable は、受け取れる状態の要求と、その設定・断片を返す。受け取れなければ ErrRecoveryNotAvailable。
func (s *FamilyRecoveryService) collectable(ctx context.Context, q *store.Queries, requestID string) (store.RecoveryRequest, store.RecoveryConfig, store.RecoveryShare, error) {
	var none store.RecoveryRequest
	r, err := q.GetRecoveryRequest(ctx, requestID)
	if errors.Is(err, store.ErrNotFound) {
		return none, store.RecoveryConfig{}, store.RecoveryShare{}, ErrRecoveryNotAvailable
	} else if err != nil {
		return none, store.RecoveryConfig{}, store.RecoveryShare{}, err
	}
	if !recoveryCollectable(RecoveryEffectiveState(r, s.clock.Now().Unix())) {
		return none, store.RecoveryConfig{}, store.RecoveryShare{}, ErrRecoveryNotAvailable
	}
	// 設定が消えた・設定し直された要求は、その時点で失効させてあるはず(二重の守り)。
	cfg, err := q.GetRecoveryConfig(ctx, r.MemberID)
	if err == nil && cfg.Version != r.ConfigVersion {
		err = store.ErrNotFound
	}
	var sh store.RecoveryShare
	if err == nil {
		sh, err = q.GetRecoveryShare(ctx, r.MemberID, r.ApproverMember)
	}
	if errors.Is(err, store.ErrNotFound) {
		return none, store.RecoveryConfig{}, store.RecoveryShare{}, ErrRecoveryNotAvailable
	}
	return r, cfg, sh, err
}

// CompleteRecoveryInput は POST /v1/recovery/requests/{id}/complete の検証済み入力。
type CompleteRecoveryInput struct {
	RequestID    string
	MemberID     string
	DeviceID     string
	DeviceSignPK []byte
	DeviceName   string
	Credentials  NewCredentials
	Recovery     NewRecovery
}

// Complete は家族リカバリーを完了する。verify は設定の family_auth_pk による完了の署名の検証。
// 要求が受け取れる状態(48 時間後・停止なし・失効なし)で、署名が正しいときだけ、同じ取引で
// (1)資格情報の置き換え、(2)復旧コードの置き換え、(3)端末の登録、(4)家族リカバリーの設定の削除、
// (5)要求を completed にする、(6)ops_event(member_family_recovered)の記録を行い、更新後のメンバーを返す。
// 置き換える前の資格情報と復旧コードは、取り消し(Undo)のために 30 日だけ退避する。
// 本人のほかの端末は無効にしない。個人の鍵の対は変えない。
// 無い要求・本人の不一致・受け取れない状態・署名の不正は、すべて ErrAuthFailed(区別しない)。
// 署名が正しいときだけ、無効のメンバーは ErrMemberDisabled、役割と長さの不整合は *InputError、端末 ID の重複は ErrIDConflict。
func (s *FamilyRecoveryService) Complete(ctx context.Context, in CompleteRecoveryInput, verify func(familyAuthPK []byte) bool) (store.Member, error) {
	var out store.Member
	err := s.st.Update(ctx, func(q *store.Queries) error {
		r, cfg, _, err := s.collectable(ctx, q, in.RequestID)
		if errors.Is(err, ErrRecoveryNotAvailable) || (err == nil && r.MemberID != in.MemberID) {
			return ErrAuthFailed
		} else if err != nil {
			return err
		}
		if !verify(cfg.FamilyAuthPK) {
			return ErrAuthFailed
		}
		m, err := q.GetMember(ctx, r.MemberID)
		if err != nil {
			return err
		}
		if m.Status == "disabled" {
			return ErrMemberDisabled
		}
		want := recoveryWrapMemberLen
		if m.Role == "admin" {
			want = recoveryWrapAdminLen
		}
		if len(in.Recovery.RecoveryWrap) != want {
			return badInput("invalid recovery_wrap length")
		}
		// 置き換える前の値を 30 日だけ退避する(取り消しのため。H-1)。
		if err := q.StashRecoveryUndo(ctx, store.RecoveryUndo{MemberID: m.ID, RequestID: r.ID, NewDeviceID: in.DeviceID,
			KDFSalt: m.KDFSalt, KDFParams: m.KDFParams, AccountAuthPK: m.AccountAuthPK, EWrapPersonalSK: m.EWrapPersonalSK,
			AdminSignWrap: m.AdminSignWrap, RecoveryWrap: m.RecoveryWrap, RecoveryAuthPK: m.RecoveryAuthPK}); err != nil {
			return err
		}
		if err := applyCredentials(ctx, q, m, in.Credentials); err != nil {
			return err
		}
		if err := q.UpdateRecovery(ctx, m.ID, in.Recovery.RecoveryWrap, in.Recovery.RecoveryAuthPK); err != nil {
			return err
		}
		if err := q.InsertDevice(ctx, store.Device{ID: in.DeviceID, MemberID: m.ID, SignPK: in.DeviceSignPK, Name: in.DeviceName, Status: "active"}); err != nil {
			return err
		}
		// 完了にしてから設定を消す(dropFamilyRecovery は進行中の要求だけを失効させるので、完了の記録は残る)。
		if err := q.EndRecoveryRequest(ctx, r.ID, store.RecoveryCompleted, &in.DeviceID); err != nil {
			return err
		}
		if err := dropFamilyRecovery(ctx, q, m.ID); err != nil {
			return err
		}
		if err := q.MarkFamilyRecovered(ctx, m.ID); err != nil {
			return err
		}
		if err := q.InsertOpsEvent(ctx, OpsMemberFamilyRecovered, "member_id="+m.ID+" device_id="+in.DeviceID); err != nil {
			return err
		}
		out, err = q.GetMember(ctx, m.ID)
		return err
	})
	if errors.Is(err, store.ErrAlreadyExists) {
		return out, ErrIDConflict
	}
	return out, err
}

// OpsMemberFamilyRecoveryUndone は家族リカバリーの取り消しの ops_event.kind(detail は member_id と、取り消した端末の device_id)。
const OpsMemberFamilyRecoveryUndone = "member_family_recovery_undone"

// ErrRecoveryUndoNotAvailable は、取り消せる完了が無い(無い・30 日を過ぎた・要求 ID が違う・復旧の後に登録された端末からの要求・
// 復旧の前に無効化された端末からの要求)。区別しない。
var ErrRecoveryUndoNotAvailable = errors.New("service: recovery undo not available")

// deviceMayUndo は、device が完了 u を取り消せる端末かを返す。条件は、本人の端末で、登録が完了より前
// (登録の時刻が分からない 0004 より前の端末は、前から有った端末として扱う)。無効化された端末は、無効化が完了の時か後のときだけ
// (乗っ取った相手が、管理者として本人の端末を無効にした場合。2026-12-25 人間の決定)。
func deviceMayUndo(device store.Device, memberID string, u store.RecoveryUndo) bool {
	if device.MemberID != memberID || u.MemberID != memberID {
		return false
	}
	if device.CreatedAt != nil && *device.CreatedAt >= u.CompletedAt {
		return false
	}
	if device.Status != "active" {
		return device.RevokedAt != nil && *device.RevokedAt >= u.CompletedAt
	}
	return true
}

// UndoResult は取り消しの結果。
type UndoResult struct {
	Member         store.Member
	RevokedDevices []string // 無効にした端末(完了で登録された端末と、その後に登録された端末)
}

// Undo は家族リカバリーの完了を取り消す(2026-12-25 人間の決定 H-1)。不正な復旧に気づいた本人が、資格情報を取り戻す道。
// 条件は、復旧の前から有効だった端末の署名(呼び出し側が認証済み。device)と、復旧の前の account_auth 鍵による署名(verify)の両方。
// 退避は完了ごとに積んであり、requestID で、どの完了を取り消すかを選ぶ(verify に渡すのは、その完了の直前の鍵)。
// 同じ取引で、(1)資格情報と復旧コードをその完了の前の値に戻す、(2)完了の時とその後に登録された端末を無効にする
// (その端末が始めた進行中の要求も失効する)、(3)家族リカバリーの設定を消す(同じ承認者がやり直せない。本人が設定し直す)、
// (4)その完了と、それより後の完了の退避を消す(それより前の退避は残す)、(5)ops_event を残す。
// device が無効化されていても、無効化がその完了の時か後なら通す(deviceMayUndo)。取り消しても、その端末の無効化は解かない。
//   - 取り消せる完了が無い・要求 ID が違う・device が復旧の時か後に登録された・復旧の前に無効化された: ErrRecoveryUndoNotAvailable。
//   - verify が合わない: ErrCurrentAuthInvalid。
func (s *FamilyRecoveryService) Undo(ctx context.Context, actor store.Member, device store.Device, requestID string, verify func(oldAccountAuthPK []byte) bool) (UndoResult, error) {
	var out UndoResult
	err := s.st.Update(ctx, func(q *store.Queries) error {
		u, err := q.GetRecoveryUndo(ctx, actor.ID, requestID)
		if errors.Is(err, store.ErrNotFound) {
			return ErrRecoveryUndoNotAvailable
		} else if err != nil {
			return err
		}
		if !deviceMayUndo(device, actor.ID, u) {
			return ErrRecoveryUndoNotAvailable
		}
		if !verify(u.AccountAuthPK) {
			return ErrCurrentAuthInvalid
		}
		if err := q.UpdateCredentials(ctx, actor.ID, u.KDFSalt, u.KDFParams, u.AccountAuthPK, u.EWrapPersonalSK, u.AdminSignWrap); err != nil {
			return err
		}
		if err := q.UpdateRecovery(ctx, actor.ID, u.RecoveryWrap, u.RecoveryAuthPK); err != nil {
			return err
		}
		if out.RevokedDevices, err = q.RevokeDevicesCreatedSince(ctx, actor.ID, u.CompletedAt); err != nil {
			return err
		}
		for _, id := range out.RevokedDevices {
			if _, err := expireRecoveryStartedBy(ctx, q, id); err != nil {
				return err
			}
		}
		if err := dropFamilyRecovery(ctx, q, actor.ID); err != nil {
			return err
		}
		if err := q.DeleteRecoveryUndoFrom(ctx, actor.ID, u.ID); err != nil {
			return err
		}
		if err := q.MarkFamilyRecoveryUndone(ctx, actor.ID); err != nil {
			return err
		}
		if err := q.InsertOpsEvent(ctx, OpsMemberFamilyRecoveryUndone, "member_id="+actor.ID+" device_id="+device.ID); err != nil {
			return err
		}
		out.Member, err = q.GetMember(ctx, actor.ID)
		return err
	})
	return out, err
}

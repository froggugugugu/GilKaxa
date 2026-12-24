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
	FamilyRecoveryWait = 48 * time.Hour
	// FamilyRecoveryCollectWindow は待機が明けてから失効するまでの期間。
	FamilyRecoveryCollectWindow = 7 * 24 * time.Hour
	// FamilyRecoveryHistory は状態の一覧に出す期間(終わった要求を含む)。
	FamilyRecoveryHistory = 30 * 24 * time.Hour

	// RecoveryReady は「48 時間が過ぎ、受け取れる」。保存はせず、保存された状態(waiting)と時刻から決める。
	RecoveryReady = "ready"

	// OpsFamilyRecoveryRequested / OpsMemberFamilyRecovered は ops_event の種類(detail は ID だけ。秘密を含めない)。
	OpsFamilyRecoveryRequested = "family_recovery_requested"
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
func (s *FamilyRecoveryService) PutConfig(ctx context.Context, actor store.Member, in FamilyConfigInput) (FamilyConfigView, error) {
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
		ap, err := q.GetMember(ctx, in.ApproverID)
		if errors.Is(err, store.ErrNotFound) {
			return ErrMemberNotFound
		} else if err != nil {
			return err
		}
		if ap.Status != "active" {
			return ErrMemberNotActive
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

// dropFamilyRecovery は本人の設定と断片を消し、進行中の要求を失効させる。
func dropFamilyRecovery(ctx context.Context, q *store.Queries, memberID string) error {
	if err := q.ExpireRecoveryRequestsForMember(ctx, memberID); err != nil {
		return err
	}
	return q.DeleteRecoveryConfig(ctx, memberID)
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
	var out store.RecoveryRequest
	err := s.st.Update(ctx, func(q *store.Queries) error {
		sh, err := q.GetRecoveryShare(ctx, in.MemberID, approver.ID)
		if errors.Is(err, store.ErrNotFound) {
			return ErrNotApprover
		} else if err != nil {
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
			ConfigVersion: sh.Version, EphemeralPK: in.EphemeralPK, HandoffShare: in.HandoffShare}); err != nil {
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
}

// Status は自分への要求・自分が始めた要求(直近 30 日)と、家族の進行中の要求を返す。
func (s *FamilyRecoveryService) Status(ctx context.Context, memberID string) (FamilyRecoveryStatus, error) {
	q := s.st.R
	now := s.clock.Now().Unix()
	since := now - int64(FamilyRecoveryHistory/time.Second)
	out := FamilyRecoveryStatus{Now: now, Incoming: []RecoveryRequestView{}, Approved: []RecoveryRequestView{}}
	in, err := q.ListRecoveryRequestsForMember(ctx, memberID, since)
	if err != nil {
		return out, err
	}
	for _, r := range in {
		out.Incoming = append(out.Incoming, s.view(r))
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

// Cancel は要求を止める。止められるのは本人か、その要求の承認者。
//   - 無い要求・どちらでもない: ErrRecoveryRequestNotFound(区別しない)。
//   - 完了・失効: ErrRecoveryRequestClosed。停止済みは何も変えずに成功。
func (s *FamilyRecoveryService) Cancel(ctx context.Context, actorID, deviceID, requestID string) (RecoveryRequestView, error) {
	var out store.RecoveryRequest
	err := s.st.Update(ctx, func(q *store.Queries) error {
		r, err := q.GetRecoveryRequest(ctx, requestID)
		if errors.Is(err, store.ErrNotFound) || (err == nil && r.MemberID != actorID && r.ApproverMember != actorID) {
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
		if err := q.SetRecoveryRequestState(ctx, r.ID, store.RecoveryCancelled, &deviceID); err != nil {
			return err
		}
		if err := q.InsertOpsEvent(ctx, "family_recovery_cancelled", "member_id="+r.MemberID+" by="+actorID); err != nil {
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
type RecoveryCollected struct {
	Request      store.RecoveryRequest
	ShareSrvEnc  []byte
	FamilyWrap   []byte
	ApproverPK   []byte
	ConfigExists bool
}

// Collect は、48 時間が過ぎ・止められておらず・失効していない要求の断片と封筒を返し、要求を collected にする。
// それ以外(無い ID を含む)は、すべて ErrRecoveryNotAvailable。失効までは何度でも呼べる。
func (s *FamilyRecoveryService) Collect(ctx context.Context, requestID string) (RecoveryCollected, error) {
	var out RecoveryCollected
	err := s.st.Update(ctx, func(q *store.Queries) error {
		r, cfg, sh, err := s.collectable(ctx, q, requestID)
		if err != nil {
			return err
		}
		ap, err := q.GetMember(ctx, r.ApproverMember)
		if err != nil {
			return err
		}
		if r.State == store.RecoveryWaiting {
			if err := q.SetRecoveryRequestState(ctx, r.ID, store.RecoveryCollected, nil); err != nil {
				return err
			}
			r.State = store.RecoveryCollected
		}
		out = RecoveryCollected{Request: r, ShareSrvEnc: sh.ShareSrvEnc, FamilyWrap: cfg.FamilyWrap, ApproverPK: ap.PersonalPK}
		return nil
	})
	return out, err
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
		if err := q.SetRecoveryRequestState(ctx, r.ID, store.RecoveryCompleted, &in.DeviceID); err != nil {
			return err
		}
		if err := dropFamilyRecovery(ctx, q, m.ID); err != nil {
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

package api

import (
	"crypto/ed25519"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"time"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

// 家族リカバリー(FR-023。ADR-004 改訂)の API。契約は protocol/openapi.yaml の /v1/recovery/*。
// このファイルが暗号の処理(断片の保存時の暗号化・一時公開鍵宛ての封・完了の署名の検証)を auth に頼み、
// 状態と時刻の規則は service に置く。秘密(断片・封筒・包み)はログに出さない。

const (
	recoveryApproverShareLen = 110
	recoveryHandoffShareLen  = 117
)

// FamilyRecoveryLimits は認証なしの 2 つの口と、要求の開始のレート制限(【仮定】。recover と同じ強さ)。0 値は既定値。
type FamilyRecoveryLimits struct {
	StartApprover Limit // start: 承認者(メンバー)単位で 5 回 / 1 時間(始めて止めてを繰り返す通知の嫌がらせを抑える)
	AuthFail      Limit // 設定の変更の current_auth_sig・取り消しの old_auth_sig の失敗: メンバー単位で 5 回 / 1 時間
	CollectIP     Limit // collect: IP 10 回 / 10 分
	CompleteIP    Limit // complete: IP 10 回 / 10 分
	CompleteFail  Limit // complete: 要求単位で失敗 5 回 / 1 時間
}

// FamilyRecoveryDeps は FamilyRecoveryModule の依存。
type FamilyRecoveryDeps struct {
	Svc  *service.FamilyRecoveryService
	Auth *auth.Authenticator
	// Secret はサーバーの断片を保存するときの鍵の元(ops.LoadOrCreateServerSecret)。
	Secret []byte
	// Clock が nil なら実時計(レート制限用)。Rand が nil なら crypto/rand。
	Clock  store.Clock
	Rand   io.Reader
	Limits FamilyRecoveryLimits
	// Notify は要求が始まったとき(FamilyRecoveryRequested)・完了したとき(FamilyRecoveryCompleted)・取り消されたとき(FamilyRecoveryUndone)に呼ぶ
	// (通知メール。nil なら何もしない)。内容(誰の要求か)は渡さない。
	Notify func(event string)
}

// Notify に渡す出来事。
const (
	FamilyRecoveryRequested = "requested"
	FamilyRecoveryCompleted = "completed"
	FamilyRecoveryUndone    = "undone"
)

type familyHandler struct {
	FamilyRecoveryDeps
	d                     Deps
	startApprover         *auth.RateLimiter
	collectIP, completeIP *auth.RateLimiter
	completeFail          *auth.FailureLimiter
	authFail              *auth.FailureLimiter
}

// FamilyRecoveryModule は /v1/recovery/* を登録する。collect と complete は署名ヘッダなし(認証は断片の封と本文の署名)。
// status と cancel は、無効化された本人の端末にも条件つきで許す(auth.RequireRecoveryWatch)。
// status と undo は、完了の後に無効化された本人の端末にも条件つきで許す(auth.RequireRecoveryUndo)。
func FamilyRecoveryModule(fd FamilyRecoveryDeps) Module {
	return func(mux *http.ServeMux, d Deps) {
		if fd.Clock == nil {
			fd.Clock = store.SystemClock
		}
		cf := fd.Limits.CompleteFail.or(5, time.Hour)
		af := fd.Limits.AuthFail.or(5, time.Hour)
		h := &familyHandler{FamilyRecoveryDeps: fd, d: d,
			startApprover: rateLimiterOf(fd.Limits.StartApprover.or(5, time.Hour), fd.Clock),
			collectIP:     rateLimiterOf(fd.Limits.CollectIP.or(10, 10*time.Minute), fd.Clock),
			completeIP:    rateLimiterOf(fd.Limits.CompleteIP.or(10, 10*time.Minute), fd.Clock),
			completeFail:  auth.NewFailureLimiter(cf.N, cf.Window, fd.Clock),
			authFail:      auth.NewFailureLimiter(af.N, af.Window, fd.Clock),
		}
		with := func(mw func(http.Handler) http.Handler, f func(http.ResponseWriter, *http.Request, auth.Principal)) http.Handler {
			return mw(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				p, ok := auth.FromContext(r.Context())
				if !ok {
					WriteError(w, http.StatusUnauthorized, "missing_auth_headers", "authentication required")
					return
				}
				f(w, r, p)
			}))
		}
		signed := func(f func(http.ResponseWriter, *http.Request, auth.Principal)) http.Handler {
			return with(fd.Auth.Require(), f)
		}
		// 無効化された本人の端末にも許す口(M-3 と、2026-12-25 人間の決定の「取り消し」)。status・cancel・undo の 3 つだけ。
		watch := func(f func(http.ResponseWriter, *http.Request, auth.Principal)) http.Handler {
			return with(fd.Auth.RequireRecoveryWatch(), f)
		}
		watchOrUndo := func(f func(http.ResponseWriter, *http.Request, auth.Principal)) http.Handler {
			return with(fd.Auth.RequireRecoveryWatchOrUndo(), f)
		}
		undoable := func(f func(http.ResponseWriter, *http.Request, auth.Principal)) http.Handler {
			return with(fd.Auth.RequireRecoveryUndo(), f)
		}
		mux.Handle("GET /v1/recovery/config", signed(h.getConfig))
		mux.Handle("PUT /v1/recovery/config", signed(h.putConfig))
		mux.Handle("DELETE /v1/recovery/config", signed(h.deleteConfig))
		mux.Handle("POST /v1/recovery/requests", signed(h.start))
		mux.Handle("GET /v1/recovery/status", watchOrUndo(h.status))
		mux.Handle("POST /v1/recovery/requests/{request_id}/cancel", watch(h.cancel))
		mux.Handle("POST /v1/recovery/undo", undoable(h.undo))
		mux.HandleFunc("POST /v1/recovery/requests/{request_id}/collect", h.collect)
		mux.HandleFunc("POST /v1/recovery/requests/{request_id}/complete", h.complete)
	}
}

func rateLimiterOf(l Limit, clock store.Clock) *auth.RateLimiter {
	return auth.NewRateLimiter(l.N, l.Window, clock)
}

// ---- JSON ----

type recoveryConfigJSON struct {
	MemberID   string `json:"member_id"`
	ApproverID string `json:"approver_member_id"`
	Version    int64  `json:"version"`
	CreatedAt  int64  `json:"created_at"`
}

type recoveryApproverForJSON struct {
	MemberID      string `json:"member_id"`
	Version       int64  `json:"version"`
	ApproverShare string `json:"approver_share"`
	CreatedAt     int64  `json:"created_at"`
}

type recoveryConfigViewJSON struct {
	Config        *recoveryConfigJSON       `json:"config"`
	ConfigVersion int64                     `json:"config_version"`
	ApproverFor   []recoveryApproverForJSON `json:"approver_for"`
}

func toRecoveryConfigJSON(v service.FamilyConfigView) *recoveryConfigJSON {
	if v.Config == nil {
		return nil
	}
	return &recoveryConfigJSON{MemberID: v.Config.MemberID, ApproverID: v.Approver, Version: v.Config.Version, CreatedAt: v.Config.CreatedAt}
}

func toRecoveryConfigViewJSON(v service.FamilyConfigView) recoveryConfigViewJSON {
	out := recoveryConfigViewJSON{Config: toRecoveryConfigJSON(v), ApproverFor: make([]recoveryApproverForJSON, 0, len(v.ApproverFor))}
	if v.Config != nil {
		out.ConfigVersion = v.Config.Version
	}
	for _, s := range v.ApproverFor {
		out.ApproverFor = append(out.ApproverFor, recoveryApproverForJSON{s.MemberID, s.Version, b64(s.ApproverShare), s.CreatedAt})
	}
	return out
}

// recoveryRequestJSON は OpenAPI の RecoveryRequest(秘密を含まない。一時公開鍵と包みは出さない)。
type recoveryRequestJSON struct {
	ID          string `json:"id"`
	MemberID    string `json:"member_id"`
	ApproverID  string `json:"approver_member_id"`
	State       string `json:"state"`
	RequestedAt int64  `json:"requested_at"`
	AvailableAt int64  `json:"available_at"`
	ExpiresAt   int64  `json:"expires_at"`
	UpdatedAt   int64  `json:"updated_at"`
	CollectedAt *int64 `json:"collected_at"` // 断片を初めて渡した時刻(渡していなければ null。要求が終わっても残る)
}

func toRecoveryRequestJSON(v service.RecoveryRequestView) recoveryRequestJSON {
	return recoveryRequestJSON{ID: v.ID, MemberID: v.MemberID, ApproverID: v.ApproverMember, State: v.EffectiveState,
		RequestedAt: v.RequestedAt, AvailableAt: v.AvailableAt, ExpiresAt: v.ExpiresAt, UpdatedAt: v.UpdatedAt, CollectedAt: v.CollectedAt}
}

type recoveryPendingJSON struct {
	MemberID    string `json:"member_id"`
	RequestedAt int64  `json:"requested_at"`
	AvailableAt int64  `json:"available_at"`
}

func toRecoveryPendingJSON(ps []service.RecoveryPending) []recoveryPendingJSON {
	out := make([]recoveryPendingJSON, 0, len(ps))
	for _, p := range ps {
		out = append(out, recoveryPendingJSON{p.MemberID, p.RequestedAt, p.AvailableAt})
	}
	return out
}

// ---- 設定 ----

func (h *familyHandler) getConfig(w http.ResponseWriter, r *http.Request, p auth.Principal) {
	v, err := h.Svc.GetConfig(r.Context(), p.Member.ID)
	if err != nil {
		h.fail(w, "get config", err)
		return
	}
	WriteJSON(w, http.StatusOK, toRecoveryConfigViewJSON(v))
}

type putRecoveryConfigRequest struct {
	Version       int64  `json:"version"`
	ApproverID    string `json:"approver_member_id"`
	ShareSrv      string `json:"share_srv"`
	ApproverShare string `json:"approver_share"`
	FamilyWrap    string `json:"family_wrap"`
	FamilyAuthPK  string `json:"family_auth_pk"`
	// CurrentAuthSig は今の account_auth 鍵による署名(今のパスワードを知っている証明)。署名対象は auth.FamilyConfigMessage。
	CurrentAuthSig string `json:"current_auth_sig"`
}

func (h *familyHandler) putConfig(w http.ResponseWriter, r *http.Request, p auth.Principal) {
	body, ok := ReadBody(w, r)
	if !ok {
		return
	}
	var req putRecoveryConfigRequest
	if err := json.Unmarshal(body, &req); err != nil {
		WriteError(w, http.StatusBadRequest, "bad_request", "malformed JSON body")
		return
	}
	share, ok1 := b64Fixed(req.ShareSrv, auth.FamilyShareLen)
	appr, ok2 := b64Fixed(req.ApproverShare, recoveryApproverShareLen)
	wrap, ok3 := b64Max(req.FamilyWrap, recoveryWrapAdminLen)
	pk, ok4 := b64Fixed(req.FamilyAuthPK, 32)
	sig, ok5 := b64Fixed(req.CurrentAuthSig, ed25519.SignatureSize)
	if !ok5 {
		WriteError(w, http.StatusBadRequest, "bad_request", "current_auth_sig is required")
		return
	}
	if !ok1 || !ok2 || !ok3 || !ok4 || req.Version < 1 || !auth.IsLowerUUID(req.ApproverID) ||
		(len(wrap) != recoveryWrapMemberLen && len(wrap) != recoveryWrapAdminLen) {
		WriteError(w, http.StatusBadRequest, "bad_request", "invalid recovery config")
		return
	}
	// サーバーの断片は、DB に入れる前に server_secret から導いた鍵で封じる(DB のファイルだけでは出ない)。
	enc, err := auth.SealFamilyShareAtRest(h.Secret, p.Member.ID, req.Version, share, h.Rand)
	if err != nil {
		h.fail(w, "put config", err)
		return
	}
	res, ok, wait := h.authFail.Reserve(p.Member.ID)
	if limited(w, ok, wait) {
		return
	}
	failed := false
	defer func() {
		if !failed {
			res.Release()
		}
	}()
	v, err := h.Svc.PutConfig(r.Context(), p.Member, service.FamilyConfigInput{Version: req.Version, ApproverID: req.ApproverID,
		ShareSrvEnc: enc, ApproverShare: appr, FamilyWrap: wrap, FamilyAuthPK: pk}, func(m store.Member) bool {
		return auth.VerifyRequest(m.AccountAuthPK, auth.FamilyConfigMessage(m.ID, p.Device.ID, req.Version, req.ApproverID,
			req.ShareSrv, req.ApproverShare, req.FamilyWrap, req.FamilyAuthPK), sig)
	})
	if err != nil {
		failed = errors.Is(err, service.ErrCurrentAuthInvalid)
		h.fail(w, "put config", err)
		return
	}
	WriteJSON(w, http.StatusOK, toRecoveryConfigJSON(v))
}

func (h *familyHandler) deleteConfig(w http.ResponseWriter, r *http.Request, p auth.Principal) {
	v, err := h.Svc.DeleteConfig(r.Context(), p.Member.ID)
	if err != nil {
		h.fail(w, "delete config", err)
		return
	}
	WriteJSON(w, http.StatusOK, toRecoveryConfigViewJSON(v))
}

// ---- 要求 ----

type startRecoveryRequest struct {
	ID           string `json:"id"`
	MemberID     string `json:"member_id"`
	EphemeralPK  string `json:"ephemeral_pk"`
	HandoffShare string `json:"handoff_share"`
}

func (h *familyHandler) start(w http.ResponseWriter, r *http.Request, p auth.Principal) {
	body, ok := ReadBody(w, r)
	if !ok {
		return
	}
	var req startRecoveryRequest
	if err := json.Unmarshal(body, &req); err != nil {
		WriteError(w, http.StatusBadRequest, "bad_request", "malformed JSON body")
		return
	}
	// 一時公開鍵と、その鍵宛ての包みが要る(形だけを確かめる。対面で QR を読んだことは、サーバーには確かめられない)。
	// 位数の小さい一時公開鍵は、48 時間後に封を作れないので、ここで断る。
	epk, ok1 := b64Fixed(req.EphemeralPK, 32)
	hand, ok2 := b64Fixed(req.HandoffShare, recoveryHandoffShareLen)
	if !ok1 || !ok2 || !auth.IsLowerUUID(req.ID) || !auth.IsLowerUUID(req.MemberID) || !auth.ValidFamilyEphemeralPK(epk) {
		WriteError(w, http.StatusBadRequest, "bad_request", "invalid recovery request")
		return
	}
	if rateLimited(w, h.startApprover, p.Member.ID) {
		return
	}
	v, err := h.Svc.Start(r.Context(), p.Member, service.StartRecoveryInput{ID: req.ID, MemberID: req.MemberID, DeviceID: p.Device.ID,
		EphemeralPK: epk, HandoffShare: hand})
	if err != nil {
		h.fail(w, "start", err)
		return
	}
	if h.Notify != nil {
		h.Notify(FamilyRecoveryRequested)
	}
	WriteJSON(w, http.StatusCreated, toRecoveryRequestJSON(v))
}

func (h *familyHandler) status(w http.ResponseWriter, r *http.Request, p auth.Principal) {
	// 無効化された端末(例外で通った)には、自分への進行中の要求と、その端末が取り消せる完了だけを見せる
	st, err := h.Svc.Status(r.Context(), p.Member.ID, p.Device, p.Device.Status != "active")
	if err != nil {
		h.fail(w, "status", err)
		return
	}
	list := func(vs []service.RecoveryRequestView) []recoveryRequestJSON {
		out := make([]recoveryRequestJSON, 0, len(vs))
		for _, v := range vs {
			out = append(out, toRecoveryRequestJSON(v))
		}
		return out
	}
	// undos は、この端末が取り消せる完了(新しい順)。undo はその先頭(いちばん新しい完了。無ければ null)
	undos := make([]map[string]any, 0, len(st.Undos))
	for _, u := range st.Undos {
		undos = append(undos, map[string]any{"request_id": u.RequestID, "completed_at": u.CompletedAt, "expires_at": u.ExpiresAt,
			"kdf_salt": b64(u.KDFSalt), "kdf_params": json.RawMessage(u.KDFParams)})
	}
	var undo any
	if len(undos) > 0 {
		undo = undos[0]
	}
	WriteJSON(w, http.StatusOK, map[string]any{"now": st.Now, "incoming": list(st.Incoming), "approved": list(st.Approved),
		"family": toRecoveryPendingJSON(st.Family), "undo": undo, "undos": undos})
}

type undoRecoveryRequest struct {
	RequestID  string `json:"request_id"`
	OldAuthSig string `json:"old_auth_sig"`
}

// undo は家族リカバリーの完了の取り消し(H-1)。端末署名(復旧の前から有効だった端末)に加えて、
// 復旧の前の account_auth 鍵による old_auth_sig を必須にする。取り消せない理由は区別しない(404)。
func (h *familyHandler) undo(w http.ResponseWriter, r *http.Request, p auth.Principal) {
	body, ok := ReadBody(w, r)
	if !ok {
		return
	}
	var req undoRecoveryRequest
	if err := json.Unmarshal(body, &req); err != nil {
		WriteError(w, http.StatusBadRequest, "bad_request", "malformed JSON body")
		return
	}
	sig, okSig := b64Fixed(req.OldAuthSig, ed25519.SignatureSize)
	if !okSig || !auth.IsLowerUUID(req.RequestID) {
		WriteError(w, http.StatusBadRequest, "bad_request", "invalid undo request")
		return
	}
	res, ok, wait := h.authFail.Reserve(p.Member.ID)
	if limited(w, ok, wait) {
		return
	}
	failed := false
	defer func() {
		if !failed {
			res.Release()
		}
	}()
	out, err := h.Svc.Undo(r.Context(), p.Member, p.Device, req.RequestID, func(oldAccountAuthPK []byte) bool {
		return auth.VerifyRequest(oldAccountAuthPK, auth.FamilyUndoMessage(p.Member.ID, req.RequestID, p.Device.ID), sig)
	})
	switch {
	case err == nil:
		if h.Notify != nil {
			h.Notify(FamilyRecoveryUndone)
		}
		ids := out.RevokedDevices
		if ids == nil {
			ids = []string{}
		}
		WriteJSON(w, http.StatusOK, map[string]any{"member": memberPublicT15(out.Member), "revoked_device_ids": ids})
	case errors.Is(err, service.ErrRecoveryUndoNotAvailable):
		WriteError(w, http.StatusNotFound, "recovery_undo_not_available", "no recovery to undo")
	default:
		failed = errors.Is(err, service.ErrCurrentAuthInvalid)
		h.fail(w, "undo", err)
	}
}

func (h *familyHandler) cancel(w http.ResponseWriter, r *http.Request, p auth.Principal) {
	id := r.PathValue("request_id")
	if !auth.IsLowerUUID(id) {
		WriteError(w, http.StatusBadRequest, "bad_request", "invalid request_id")
		return
	}
	// 無効化された端末(M-3 の例外で通った)は、自分のアカウントへの要求だけを止められる
	v, err := h.Svc.Cancel(r.Context(), p.Member, p.Device.ID, id, p.Device.Status != "active")
	if err != nil {
		h.fail(w, "cancel", err)
		return
	}
	WriteJSON(w, http.StatusOK, toRecoveryRequestJSON(v))
}

func recoveryNotAvailable(w http.ResponseWriter) {
	WriteError(w, http.StatusNotFound, "recovery_not_available", "recovery is not available")
}

// collect は 48 時間後の受け取り(認証なし)。断片は要求の一時公開鍵宛てに封じて返すので、一時秘密鍵を持たない者には開けない。
// 受け取れない理由(無い ID・48 時間より前・停止・失効・完了)は区別しない。
func (h *familyHandler) collect(w http.ResponseWriter, r *http.Request) {
	if rateLimited(w, h.collectIP, remoteIP(r)) {
		return
	}
	id := r.PathValue("request_id")
	if !auth.IsLowerUUID(id) {
		WriteError(w, http.StatusBadRequest, "bad_request", "invalid request_id")
		return
	}
	// 保存してある断片を開き、一時公開鍵宛てに封じる。封ができたときだけ、要求は collected になる(同じ取引)。
	var resp map[string]any
	err := h.Svc.Collect(r.Context(), id, func(c service.RecoveryCollected) error {
		share, err := auth.OpenFamilyShareAtRest(h.Secret, c.Request.MemberID, c.Request.ConfigVersion, c.ShareSrvEnc)
		if err != nil {
			return err
		}
		sealed, err := auth.SealFamilyServerShare(share, c.Request.EphemeralPK, c.Request.MemberID, c.Request.ID, h.Rand)
		if err != nil {
			return err
		}
		// roster は管理者が署名した名簿(無ければ null)。新しい端末は、接続 QR / キットの管理者署名公開鍵で検証してから、
		// 承認者と本人の公開鍵をこの名簿で確かめる(approver_personal_pk はサーバーの申告なので、それだけを信じない)。
		var roster any
		if c.Roster != nil {
			roster = toRosterJSON(*c.Roster)
		}
		resp = map[string]any{
			"member_id": c.Request.MemberID, "approver_member_id": c.Request.ApproverMember, "approver_personal_pk": b64(c.ApproverPK),
			"ephemeral_pk": b64(c.Request.EphemeralPK), "server_share": b64(sealed), "handoff_share": b64(c.Request.HandoffShare),
			"family_wrap": b64(c.FamilyWrap), "roster": roster,
		}
		return nil
	})
	switch {
	case errors.Is(err, service.ErrRecoveryNotAvailable):
		recoveryNotAvailable(w)
	case errors.Is(err, auth.ErrFamilyShare):
		// server_secret が変わったなど。断片は渡せない(外からは他の理由と区別しない)。要求の状態は変えていない。
		h.d.Logger.Error("api: family recovery share unusable", "endpoint", "collect", "err", err)
		recoveryNotAvailable(w)
	case err != nil:
		h.fail(w, "collect", err)
	default:
		WriteJSON(w, http.StatusOK, resp)
	}
}

type completeRecoveryRequest struct {
	MemberID    string           `json:"member_id"`
	Signature   string           `json:"signature"`
	Device      deviceInfoBody   `json:"device"`
	Credentials *credentialsBody `json:"credentials"`
	Recovery    *struct {
		RecoveryWrap   string `json:"recovery_wrap"`
		RecoveryAuthPK string `json:"recovery_auth_pk"`
	} `json:"recovery"`
}

// CompleteRecoveryBody は complete の本文の解析結果(形だけを確かめたもの。署名は未検証)。
type CompleteRecoveryBody struct {
	MemberID        string
	Signature       []byte
	DeviceID        string
	DeviceName      string
	DeviceSignPK    []byte
	DeviceSignPKB64 string // 署名対象に入れる Base64 の文字列(送られたまま)
	Credentials     service.NewCredentials
	CredsCanonical  string
	Recovery        service.NewRecovery
	RecCanonical    string
}

// ParseCompleteRecovery は complete の本文(認証なしで届く)を解析し、形を確かめる。
// チャレンジは使わない(要求 ID が 1 回限り)。端末と署名の形は recover と同じ規則。
func ParseCompleteRecovery(body []byte) (CompleteRecoveryBody, bool) {
	var req completeRecoveryRequest
	if err := json.Unmarshal(body, &req); err != nil {
		return CompleteRecoveryBody{}, false
	}
	sig, okSig := b64Fixed(req.Signature, ed25519.SignatureSize)
	devPK, okPK := b64Fixed(req.Device.SignPK, ed25519.PublicKeySize)
	if !auth.IsLowerUUID(req.MemberID) || !req.Device.valid() || !okSig || !okPK || req.Credentials == nil || req.Recovery == nil {
		return CompleteRecoveryBody{}, false
	}
	creds, credsCanon, ok := req.Credentials.parse()
	wrap, ok1 := b64Max(req.Recovery.RecoveryWrap, maxOpaqueBlobLen)
	rpk, ok2 := b64Fixed(req.Recovery.RecoveryAuthPK, 32)
	if !ok || !ok1 || !ok2 || (len(wrap) != recoveryWrapMemberLen && len(wrap) != recoveryWrapAdminLen) {
		return CompleteRecoveryBody{}, false
	}
	return CompleteRecoveryBody{MemberID: req.MemberID, Signature: sig, DeviceID: req.Device.ID, DeviceName: req.Device.Name,
		DeviceSignPK: devPK, DeviceSignPKB64: req.Device.SignPK, Credentials: creds, CredsCanonical: credsCanon,
		Recovery:     service.NewRecovery{RecoveryWrap: wrap, RecoveryAuthPK: rpk},
		RecCanonical: auth.RecoveryCanonical(req.Recovery.RecoveryWrap, req.Recovery.RecoveryAuthPK)}, true
}

// complete は家族リカバリーの完了(認証は本文の署名 = RS から導く K_fr_auth)。失敗は理由を区別せず 401 bad_signature。
func (h *familyHandler) complete(w http.ResponseWriter, r *http.Request) {
	if rateLimited(w, h.completeIP, remoteIP(r)) {
		return
	}
	id := r.PathValue("request_id")
	body, ok := ReadBody(w, r)
	if !ok {
		return
	}
	req, ok := ParseCompleteRecovery(body)
	if !ok || !auth.IsLowerUUID(id) {
		WriteError(w, http.StatusBadRequest, "bad_request", "invalid complete request")
		return
	}
	// 失敗が上限に達した要求は、正しい署名でも 429(無い要求 ID も同じ表で数えるので区別できない)。
	res, ok, wait := h.completeFail.Reserve(id)
	if limited(w, ok, wait) {
		return
	}
	failed := false
	defer func() {
		if !failed {
			res.Release()
		}
	}()
	in := service.CompleteRecoveryInput{RequestID: id, MemberID: req.MemberID, DeviceID: req.DeviceID, DeviceSignPK: req.DeviceSignPK,
		DeviceName: req.DeviceName, Credentials: req.Credentials, Recovery: req.Recovery}
	m, err := h.Svc.Complete(r.Context(), in, func(familyAuthPK []byte) bool {
		return auth.VerifyFamilyComplete(familyAuthPK, in.MemberID, id, in.DeviceID, req.DeviceSignPKB64, req.CredsCanonical, req.RecCanonical, req.Signature)
	})
	switch {
	case err == nil:
		if h.Notify != nil {
			h.Notify(FamilyRecoveryCompleted)
		}
		WriteJSON(w, http.StatusOK, map[string]any{"device_id": in.DeviceID, "member": memberPublicT15(m)})
	case errors.Is(err, service.ErrAuthFailed):
		failed = true
		authFail(w)
	default:
		h.fail(w, "complete", err)
	}
}

// fail はサービスのエラーを応答にする。
func (h *familyHandler) fail(w http.ResponseWriter, what string, err error) {
	var ie *service.InputError
	var cc *service.RecoveryConfigConflictError
	switch {
	case errors.As(err, &cc):
		WriteJSON(w, http.StatusConflict, rosterConflictResponse{
			Error:   errorBody{Code: "recovery_config_version_conflict", Message: "recovery config version is not newer than the current one"},
			Version: cc.Current,
		})
	case errors.Is(err, service.ErrCurrentAuthInvalid):
		WriteError(w, http.StatusForbidden, "current_auth_invalid", "current password proof is invalid")
	case errors.Is(err, service.ErrNotApprover):
		WriteError(w, http.StatusForbidden, "not_approver", "not the approver")
	case errors.Is(err, service.ErrMemberNotApproved):
		WriteError(w, http.StatusForbidden, "member_not_approved", "member not approved")
	case errors.Is(err, service.ErrMemberDisabled):
		WriteError(w, http.StatusForbidden, "member_disabled", "member disabled")
	case errors.Is(err, service.ErrMemberNotFound), errors.Is(err, service.ErrRecoveryRequestNotFound):
		WriteError(w, http.StatusNotFound, "not_found", "not found")
	case errors.Is(err, service.ErrMemberNotActive):
		WriteError(w, http.StatusConflict, "member_not_active", "member is not active")
	case errors.Is(err, service.ErrNotInRoster):
		WriteError(w, http.StatusConflict, "not_in_roster", "the member and the approver must be active in the roster")
	case errors.Is(err, service.ErrRecoveryRequestExists):
		WriteError(w, http.StatusConflict, "recovery_request_exists", "a recovery request already exists")
	case errors.Is(err, service.ErrRecoveryRequestClosed):
		WriteError(w, http.StatusConflict, "recovery_request_closed", "recovery request is closed")
	case errors.Is(err, service.ErrIDConflict):
		WriteError(w, http.StatusConflict, "already_exists", "id already exists")
	case errors.As(err, &ie):
		WriteError(w, http.StatusBadRequest, "bad_request", ie.Msg)
	default:
		h.d.Logger.Error("api: family recovery request failed", "endpoint", what, "err", err)
		WriteError(w, http.StatusInternalServerError, "internal", "internal error")
	}
}

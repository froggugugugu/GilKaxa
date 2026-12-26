package service

import (
	"context"
	"errors"

	"gilkaxa/server/internal/store"
)

// 復元の宣言のエラー。
var (
	// ErrRestoreMismatch は宣言の server_id / restore_id / base_restore_id / head_seq が meta と一致しない(409 restore_mismatch)。
	ErrRestoreMismatch = errors.New("service: restore declaration does not match")
	// ErrNotRestored は一度も復元していない(restore_epoch = 0。409 not_restored)。
	ErrNotRestored = errors.New("service: server has not been restored")
	// ErrNoRestoreDeclaration は現在の restore_id に宣言が無い(404)。
	ErrNoRestoreDeclaration = errors.New("service: no restore declaration")
)

// OpsRestoreDeclared は宣言の登録の ops_event.kind。detail は restore_id だけ。
const OpsRestoreDeclared = "restore_declared"

// RestoreDeclaration は API の入出力に使う宣言(ServerID は meta の値)。
type RestoreDeclaration struct {
	ServerID      string
	RestoreID     string
	BaseRestoreID string
	HeadSeq       int64
	DeclaredAt    int64
	Sig           []byte
}

// RestoreDeclarationService は宣言の登録と取得。サーバーは署名を検証しない(信頼の起点は端末)。
type RestoreDeclarationService struct{ st *store.Store }

// NewRestoreDeclarationService は RestoreDeclarationService を作る。
func NewRestoreDeclarationService(st *store.Store) *RestoreDeclarationService {
	return &RestoreDeclarationService{st: st}
}

// Get は現在の restore_id に対する宣言を返す。無ければ ErrNoRestoreDeclaration。
func (s *RestoreDeclarationService) Get(ctx context.Context) (RestoreDeclaration, error) {
	m, err := s.st.R.GetMeta(ctx)
	if errors.Is(err, store.ErrNotFound) {
		return RestoreDeclaration{}, ErrNoRestoreDeclaration
	}
	if err != nil {
		return RestoreDeclaration{}, err
	}
	d, err := s.st.R.GetRestoreDeclaration(ctx, m.RestoreID)
	if errors.Is(err, store.ErrNotFound) {
		return RestoreDeclaration{}, ErrNoRestoreDeclaration
	}
	if err != nil {
		return RestoreDeclaration{}, err
	}
	return RestoreDeclaration{ServerID: m.ServerID, RestoreID: d.RestoreID, BaseRestoreID: d.BaseRestoreID,
		HeadSeq: d.HeadSeq, DeclaredAt: d.DeclaredAt, Sig: d.Sig}, nil
}

// Post は宣言を保存する(同じ restore_id は置き換え)。管理者以外は ErrNotAdmin。
// epoch = 0 は ErrNotRestored、meta と一致しなければ ErrRestoreMismatch。検査と保存と ops_event は 1 トランザクション。
func (s *RestoreDeclarationService) Post(ctx context.Context, admin store.Member, deviceID string, d RestoreDeclaration) error {
	if admin.Role != "admin" {
		return ErrNotAdmin
	}
	return s.st.Update(ctx, func(q *store.Queries) error {
		m, err := q.GetMeta(ctx)
		if errors.Is(err, store.ErrNotFound) {
			return ErrNotRestored
		}
		if err != nil {
			return err
		}
		if m.RestoreEpoch == 0 {
			return ErrNotRestored
		}
		if m.RestoreBaseID == nil || m.RestoreHeadSeq == nil ||
			d.ServerID != m.ServerID || d.RestoreID != m.RestoreID ||
			d.BaseRestoreID != *m.RestoreBaseID || d.HeadSeq != *m.RestoreHeadSeq {
			return ErrRestoreMismatch
		}
		if err := q.PutRestoreDeclaration(ctx, store.RestoreDeclaration{RestoreID: d.RestoreID, BaseRestoreID: d.BaseRestoreID,
			HeadSeq: d.HeadSeq, DeclaredAt: d.DeclaredAt, Sig: d.Sig, PostedByDevice: deviceID}); err != nil {
			return err
		}
		return q.InsertOpsEvent(ctx, OpsRestoreDeclared, d.RestoreID)
	})
}

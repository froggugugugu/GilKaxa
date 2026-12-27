package service

import (
	"context"
	"errors"
	"strings"

	"gilkaxa/server/internal/store"
)

// T18(端末の無効化と管理状態)が返すエラー。
var (
	// ErrDeviceNotFound は対象の端末が無い(404)。
	ErrDeviceNotFound = errors.New("service: device not found")
	// ErrLastAdminDevice は管理者自身の最後の有効な端末を無効化しようとした(403 last_active_device)。
	// 管理者が締め出されないようにする【仮定】。
	ErrLastAdminDevice = errors.New("service: cannot revoke the last active device of the admin")
)

// DeviceService は端末の無効化と管理状態の読み取り(FR-011)。
type DeviceService struct {
	st *store.Store
}

// NewDeviceService は DeviceService を作る。
func NewDeviceService(st *store.Store) *DeviceService { return &DeviceService{st: st} }

// Revoke は管理者 admin が端末 deviceID を無効化し、無効化後の端末を返す。
//   - 端末が無ければ ErrDeviceNotFound。すでに無効なら何も変えず成功(冪等)。
//   - 対象が管理者本人の最後の有効な端末なら ErrLastAdminDevice(何も変えない)。
//     他メンバーの端末は、それが最後の 1 台でも無効化できる(紛失時の対処。本人はリカバリーで再登録する)。
//   - 判定と更新は 1 トランザクション。
func (s *DeviceService) Revoke(ctx context.Context, admin store.Member, deviceID string) (store.Device, error) {
	if admin.Role != "admin" {
		return store.Device{}, ErrNotAdmin
	}
	var out store.Device
	err := s.st.Update(ctx, func(q *store.Queries) error {
		d, err := q.GetDevice(ctx, deviceID)
		if errors.Is(err, store.ErrNotFound) {
			return ErrDeviceNotFound
		} else if err != nil {
			return err
		}
		if d.Status == "revoked" {
			out = d
			return nil
		}
		if d.MemberID == admin.ID {
			ds, err := q.ListDevices(ctx, admin.ID)
			if err != nil {
				return err
			}
			others := 0
			for _, x := range ds {
				if x.ID != d.ID && x.Status == "active" {
					others++
				}
			}
			if others == 0 {
				return ErrLastAdminDevice
			}
		}
		if err := q.RevokeDevice(ctx, d.ID); err != nil {
			return err
		}
		// この端末が始めた家族リカバリーの要求は、端末と一緒に止める(失効)。
		if _, err := expireRecoveryStartedBy(ctx, q, d.ID); err != nil {
			return err
		}
		if err := q.InsertOpsEvent(ctx, "device_revoked", ""); err != nil {
			return err
		}
		d.Status = "revoked"
		out = d
		return nil
	})
	return out, err
}

// StatusCheck は運用イベント 1 件(内容を含まない)。
type StatusCheck struct {
	TS     int64
	Kind   string
	OK     bool
	Detail string
}

// OpsMemberRecovered は復旧(recover の成功)の ops_event.kind。detail は "member_id=<uuid> device_id=<uuid>" だけ。
const OpsMemberRecovered = store.OpsKindMemberRecovered

// StatusRecovery は直近の復旧(管理者への通知。承認は要らない)。
type StatusRecovery struct {
	TS       int64
	MemberID string
	DeviceID string
	// UndoneAt は、その復旧が取り消された時刻(家族リカバリーだけ。取り消されていなければ nil)。
	UndoneAt *int64
}

// AdminStatus は GET /v1/admin/status の中身。暗号文・鍵の包みは取得すらしない(Members は store.Member のまま
// 返るので、API 層が公開フィールドだけに絞る)。
type AdminStatus struct {
	SchemaVersion int
	Checks        []StatusCheck
	LastBackup    *StatusCheck
	LastRecovery  *StatusRecovery
	// LastFamilyRecovery は直近の家族リカバリーの完了。RecoveryRequests は進行中の要求(時刻から決めた状態つき)。
	LastFamilyRecovery *StatusRecovery
	RecoveryRequests   []RecoveryRequestView
	Members            []store.Member
	Devices            []store.Device
	Restore            RestoreState
}

// MaxStatusChecks は checks に載せる運用イベントの最大件数。
const MaxStatusChecks = 50

// Status は管理状態を返す。admin 以外は ErrNotAdmin。
// 【仮定】ops_event の kind は self_check / backup(成功)と self_check_failed / backup_failed(失敗)。
func (s *DeviceService) Status(ctx context.Context, admin store.Member) (AdminStatus, error) {
	if admin.Role != "admin" {
		return AdminStatus{}, ErrNotAdmin
	}
	q := s.st.R
	var out AdminStatus
	var err error
	if out.SchemaVersion, err = q.SchemaVersion(ctx); err != nil {
		return out, err
	}
	if out.Restore, err = readRestore(ctx, q); err != nil {
		return out, err
	}
	evs, err := q.ListOpsEvents(ctx, 0, 1000)
	if err != nil {
		return out, err
	}
	out.Checks = []StatusCheck{}
	for _, e := range evs { // 新しい順
		if e.Kind == OpsMemberRecovered {
			if out.LastRecovery == nil {
				if r, ok := parseRecoveryDetail(e); ok {
					out.LastRecovery = &r
				}
			}
			continue
		}
		base, ok := strings.CutSuffix(e.Kind, "_failed")
		if base != "self_check" && base != "backup" {
			continue
		}
		c := StatusCheck{TS: e.TS, Kind: base, OK: !ok, Detail: e.Detail}
		if len(out.Checks) < MaxStatusChecks {
			out.Checks = append(out.Checks, c)
		}
		if base == "backup" && out.LastBackup == nil {
			cc := c
			out.LastBackup = &cc
		}
	}
	// 上の一覧(新しい順 1000 件)に入らないほど古くても、最後のバックアップと直近の復旧は出す
	// (保持期間の削除も、この 2 つの最新の 1 件は残す。ops.RunPurge)。
	if out.LastBackup == nil {
		e, ok, err := q.LatestOpsEvent(ctx, store.OpsKindBackup, store.OpsKindBackupFailed)
		if err != nil {
			return out, err
		}
		if ok {
			out.LastBackup = &StatusCheck{TS: e.TS, Kind: "backup", OK: e.Kind == store.OpsKindBackup, Detail: e.Detail}
		}
	}
	if out.LastRecovery == nil {
		e, ok, err := q.LatestOpsEvent(ctx, OpsMemberRecovered)
		if err != nil {
			return out, err
		}
		if r, parsed := parseRecoveryDetail(e); ok && parsed {
			out.LastRecovery = &r
		}
	}
	if e, ok, err := q.LatestOpsEvent(ctx, OpsMemberFamilyRecovered); err != nil {
		return out, err
	} else if r, parsed := parseRecoveryDetail(e); ok && parsed {
		// 取り消されていれば、その時刻を添える(本人の行の印。記録の後の取り消しだけ)
		if _, undone, err := q.FamilyRecoveryMarks(ctx, r.MemberID); err != nil && !errors.Is(err, store.ErrNotFound) {
			return out, err
		} else if undone != nil && *undone >= r.TS {
			r.UndoneAt = undone
		}
		out.LastFamilyRecovery = &r
	}
	now := q.Now()
	_, live, err := pendingFamilyRecoveries(ctx, q, now)
	if err != nil {
		return out, err
	}
	out.RecoveryRequests = make([]RecoveryRequestView, 0, len(live))
	for _, r := range live {
		out.RecoveryRequests = append(out.RecoveryRequests, newRecoveryRequestView(r, now))
	}
	if out.Members, err = q.ListMembers(ctx); err != nil {
		return out, err
	}
	out.Devices = []store.Device{}
	for _, m := range out.Members {
		ds, err := q.ListDevices(ctx, m.ID)
		if err != nil {
			return out, err
		}
		out.Devices = append(out.Devices, ds...)
	}
	return out, nil
}

// parseRecoveryDetail は "member_id=<uuid> device_id=<uuid>" を読む。形が違えば ok=false。
func parseRecoveryDetail(e store.OpsEvent) (StatusRecovery, bool) {
	rest, ok := strings.CutPrefix(e.Detail, "member_id=")
	if !ok {
		return StatusRecovery{}, false
	}
	mid, did, ok := strings.Cut(rest, " device_id=")
	if !ok || mid == "" || did == "" {
		return StatusRecovery{}, false
	}
	return StatusRecovery{TS: e.TS, MemberID: mid, DeviceID: did}, true
}

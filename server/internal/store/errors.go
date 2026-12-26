package store

import (
	"errors"
	"strings"

	"modernc.org/sqlite"
)

// サービス層が区別して扱うエラー。errors.Is で判定する。
var (
	// ErrNotFound は対象の行が無い。
	ErrNotFound = errors.New("store: not found")
	// ErrAlreadyExists は主キーなどの一意制約に違反した(下の 2 つ以外)。
	ErrAlreadyExists = errors.New("store: already exists")
	// ErrAdminExists は管理者が既に居る(member_single_admin、A-01)。
	ErrAdminExists = errors.New("store: admin member already exists")
	// ErrAdminInviteOpen は未使用の admin 招待が既に 1 件ある(invite_single_open_admin、A-01)。
	ErrAdminInviteOpen = errors.New("store: an unused admin invite already exists")
	// ErrForeignKey は参照先が無い。
	ErrForeignKey = errors.New("store: foreign key violation")
	// ErrCheckViolation は CHECK 制約に違反した。
	ErrCheckViolation = errors.New("store: check constraint violation")
	// ErrInviteUnusable は招待が無い・使用済み・期限切れのいずれか(区別しない)。
	ErrInviteUnusable = errors.New("store: invite not found, used or expired")
	// ErrNonceReused は同じ (device_id, nonce) が既にある(リプレイ)。
	ErrNonceReused = errors.New("store: nonce already used")
	// ErrVersionConflict は item の版が期待と合わない。VersionConflictError で現在の版を持つ。
	ErrVersionConflict = errors.New("store: item version conflict")
	// ErrSchemaTooNew は DB のスキーマ版がバイナリより新しい(ダウングレード拒否)。
	ErrSchemaTooNew = errors.New("store: db schema is newer than this binary")
)

// VersionConflictError は ErrVersionConflict の詳細。Current は保存済みの最新版(無ければ 0)。
type VersionConflictError struct {
	Current int64
}

func (e *VersionConflictError) Error() string { return ErrVersionConflict.Error() }
func (e *VersionConflictError) Unwrap() error { return ErrVersionConflict }

const (
	sqliteConstraintCheck      = 275
	sqliteConstraintForeignKey = 787
	sqliteConstraintPrimaryKey = 1555
	sqliteConstraintUnique     = 2067
)

// mapErr は SQLite の制約違反を区別できるエラー型へ変換する。それ以外はそのまま返す。
func mapErr(err error) error {
	if err == nil {
		return nil
	}
	var se *sqlite.Error
	if !errors.As(err, &se) {
		return err
	}
	switch se.Code() {
	case sqliteConstraintUnique, sqliteConstraintPrimaryKey:
		msg := se.Error()
		switch {
		case strings.Contains(msg, "member.role"):
			return errors.Join(ErrAdminExists, err)
		case strings.Contains(msg, "invite.role"):
			return errors.Join(ErrAdminInviteOpen, err)
		}
		return errors.Join(ErrAlreadyExists, err)
	case sqliteConstraintForeignKey:
		return errors.Join(ErrForeignKey, err)
	case sqliteConstraintCheck:
		return errors.Join(ErrCheckViolation, err)
	}
	return err
}

// Package service は gilkaxad の業務ロジック(ARCH §3: api → service → store)。
// このファイルは T17(同期・アイテム)の共通の型。
package service

import (
	"errors"

	"gilkaxa/server/internal/store"
)

// 同期・アイテムのサービスが返すエラー。errors.Is / errors.As で判定する。
var (
	// ErrVaultNotMember は保管庫が無い、または呼び出し元がそのメンバーではない(存在を区別しない。403 not_member)。
	ErrVaultNotMember = errors.New("service: not a member of the vault")
	// ErrViewerCannotWrite は role=viewer の書き込み(403 viewer_cannot_write。Q-04)。
	ErrViewerCannotWrite = errors.New("service: viewer cannot write")
	// ErrMemberNotApproved は承認前(pending)のメンバーの書き込み(403 member_not_approved)。
	ErrMemberNotApproved = errors.New("service: member not approved")
	// ErrItemNotFound はアイテムが無い(404)。
	ErrItemNotFound = errors.New("service: item not found")
	// ErrItemConflict は base_version が最新版と一致しない。*ItemConflictError で最新版を持つ(409)。
	ErrItemConflict = errors.New("service: item version conflict")
)

// StaleKeyGenerationError は、要求の鍵の世代が保管庫の今の世代と違う(409 stale_key_generation。ADR-020 判断 4)。
// Current は保管庫の今の世代。
type StaleKeyGenerationError struct {
	Current int64
}

func (e *StaleKeyGenerationError) Error() string { return "service: stale key generation" }

// ItemConflictError は ErrItemConflict の詳細。Latest は保存済みの最新版。
type ItemConflictError struct {
	Latest store.ItemVersion
}

func (e *ItemConflictError) Error() string { return ErrItemConflict.Error() }
func (e *ItemConflictError) Unwrap() error { return ErrItemConflict }

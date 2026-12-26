// Package store は gilkaxad の SQLite(WAL)・マイグレーション・クエリを持つ。
//
// 依存方向(ARCH §3): store は他の internal パッケージを import しない(特に internal/api)。
// 書き込みは 1 接続のプール(BEGIN IMMEDIATE)、読み取りは query_only の複数接続プール(S-5)。
package store

import (
	"context"
	"database/sql"
	"fmt"
	"net/url"
	"strings"
	"time"

	_ "modernc.org/sqlite" // 純 Go ドライバ(ADR-009)
)

// Clock は時刻の注入点(NFR-010)。
type Clock interface{ Now() time.Time }

// ClockFunc は関数を Clock にする。
type ClockFunc func() time.Time

// Now は Clock を実装する。
func (f ClockFunc) Now() time.Time { return f() }

// SystemClock は実時計。
var SystemClock Clock = ClockFunc(time.Now)

// Options は Open の設定。
type Options struct {
	// Clock が nil なら SystemClock。
	Clock Clock
	// ReadConns は読み取りプールの最大接続数。0 なら 4。
	ReadConns int
}

// Store は書き込みプールと読み取りプールを持つ。
type Store struct {
	w     *sql.DB
	r     *sql.DB
	path  string
	clock Clock

	// R は読み取り専用プール上のクエリ。書き込みメソッドを呼んでも query_only で失敗する。
	R *Queries
}

// Open は DB を開き(WAL)、未適用のマイグレーションを適用する。
// 既存 DB に適用する前には VACUUM INTO でバックアップを作る。DB の版がバイナリより新しければ ErrSchemaTooNew。
func Open(ctx context.Context, path string, opt Options) (*Store, error) {
	if opt.Clock == nil {
		opt.Clock = SystemClock
	}
	if opt.ReadConns <= 0 {
		opt.ReadConns = 4
	}
	w, err := sql.Open("sqlite", dsn(path, false))
	if err != nil {
		return nil, fmt.Errorf("store: open writer: %w", err)
	}
	w.SetMaxOpenConns(1)
	if err := w.PingContext(ctx); err != nil {
		_ = w.Close()
		return nil, fmt.Errorf("store: ping writer: %w", err)
	}
	if err := migrate(ctx, w, path, opt.Clock); err != nil {
		_ = w.Close()
		return nil, err
	}
	r, err := sql.Open("sqlite", dsn(path, true))
	if err != nil {
		_ = w.Close()
		return nil, fmt.Errorf("store: open reader: %w", err)
	}
	r.SetMaxOpenConns(opt.ReadConns)
	if err := r.PingContext(ctx); err != nil {
		_ = w.Close()
		_ = r.Close()
		return nil, fmt.Errorf("store: ping reader: %w", err)
	}
	return &Store{w: w, r: r, path: path, clock: opt.Clock, R: &Queries{x: r, clock: opt.Clock}}, nil
}

// Close は両プールを閉じる。
func (s *Store) Close() error {
	e1 := s.r.Close()
	e2 := s.w.Close()
	if e1 != nil {
		return e1
	}
	return e2
}

// Path は DB ファイルのパス。
func (s *Store) Path() string { return s.path }

// Update は書き込みプールで 1 トランザクション(BEGIN IMMEDIATE)を実行する。
// fn がエラーを返せばロールバック、nil ならコミット。
func (s *Store) Update(ctx context.Context, fn func(q *Queries) error) (err error) {
	tx, err := s.w.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	// fn の panic でもロールバックする(書き込みは 1 接続なので、残すと以後の書き込みが全て止まる)。コミット後の Rollback は無害。
	defer func() { _ = tx.Rollback() }()
	if err := fn(&Queries{x: tx, clock: s.clock}); err != nil {
		return err
	}
	return tx.Commit()
}

// View は読み取りプールで 1 トランザクションを実行する(WAL のスナップショット。fn の中の読み取りは同じ時点の DB を見る)。
// 複数の表を読んで 1 つの応答を組み立てるとき(同期)に使う。書き込みはできない(query_only)。
func (s *Store) View(ctx context.Context, fn func(q *Queries) error) error {
	tx, err := s.r.BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback() }()
	if err := fn(&Queries{x: tx, clock: s.clock}); err != nil {
		return err
	}
	return tx.Commit()
}

// Backup は VACUUM INTO で dest(存在しないパス)へ整合したコピーを作る。
// 書き込みプールの 1 接続を占有しないよう、専用の短命な接続で実行する(query_only の読み取りプールでは実行できない)。
func (s *Store) Backup(ctx context.Context, dest string) error {
	db, err := sql.Open("sqlite", dsn(s.path, false))
	if err != nil {
		return fmt.Errorf("store: backup: %w", err)
	}
	defer db.Close()
	db.SetMaxOpenConns(1)
	return vacuumInto(ctx, db, dest)
}

// Checkpoint は WAL を DB 本体へ書き戻して切り詰める(DB ファイルだけを別の場所へ置く前に使う)。
func (s *Store) Checkpoint(ctx context.Context) error {
	_, err := s.w.ExecContext(ctx, "PRAGMA wal_checkpoint(TRUNCATE)")
	return err
}

// dsn は _pragma 付きの接続文字列を返す(接続ごとに適用される)。
func dsn(path string, readOnly bool) string {
	q := url.Values{}
	q.Add("_pragma", "busy_timeout(5000)")
	q.Add("_pragma", "journal_mode(WAL)")
	q.Add("_pragma", "synchronous(NORMAL)")
	q.Add("_pragma", "foreign_keys(1)")
	if readOnly {
		q.Add("_pragma", "query_only(1)")
	} else {
		q.Set("_txlock", "immediate")
	}
	p := (&url.URL{Path: path}).EscapedPath()
	return "file:" + p + "?" + strings.ReplaceAll(q.Encode(), "+", "%20")
}

func vacuumInto(ctx context.Context, db *sql.DB, dest string) error {
	if _, err := db.ExecContext(ctx, "VACUUM INTO ?", dest); err != nil {
		return fmt.Errorf("store: backup to %s: %w", dest, err)
	}
	return nil
}

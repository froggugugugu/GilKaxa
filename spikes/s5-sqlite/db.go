// Package s5 は modernc.org/sqlite の採用可否を検証するスパイク用コード。
package s5

import (
	"context"
	"database/sql"
	"embed"
	"fmt"
	"net/url"
	"sort"
	"strconv"
	"strings"

	_ "modernc.org/sqlite"
)

//go:embed migrations/*.sql
var migrationsFS embed.FS

// DSN は _pragma を付けた接続文字列を返す。_pragma は接続ごとに実行される
// (database/sql が新しい接続を開くたびに適用されるので、プール全体で効く)。
func DSN(path string, readOnly bool) string {
	q := url.Values{}
	q.Add("_pragma", "busy_timeout(5000)")
	q.Add("_pragma", "journal_mode(WAL)")
	q.Add("_pragma", "synchronous(NORMAL)")
	q.Add("_pragma", "foreign_keys(1)")
	if readOnly {
		q.Add("_pragma", "query_only(1)")
	}
	// _txlock=immediate: BEGIN を IMMEDIATE にして SQLITE_BUSY の遅延発生を避ける
	q.Set("_txlock", "immediate")
	return "file:" + path + "?" + strings.ReplaceAll(q.Encode(), "+", "%20")
}

// Open は書き込み用 1 接続のプールを返す。
func Open(path string) (*sql.DB, error) {
	db, err := sql.Open("sqlite", DSN(path, false))
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1)
	if err := db.Ping(); err != nil {
		db.Close()
		return nil, err
	}
	return db, nil
}

// OpenReader は読み取り専用(query_only)の複数接続プールを返す。
func OpenReader(path string, n int) (*sql.DB, error) {
	db, err := sql.Open("sqlite", DSN(path, true))
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(n)
	if err := db.Ping(); err != nil {
		db.Close()
		return nil, err
	}
	return db, nil
}

// Migrate は未適用の migrations/NNNN_*.sql を順に適用する(前進のみ・冪等)。
// 版は PRAGMA user_version に保存する。DB の版がコードより新しければエラー。
func Migrate(ctx context.Context, db *sql.DB) (applied []int, err error) {
	ents, err := migrationsFS.ReadDir("migrations")
	if err != nil {
		return nil, err
	}
	type mig struct {
		ver  int
		name string
	}
	var migs []mig
	for _, e := range ents {
		n, _, _ := strings.Cut(e.Name(), "_")
		v, err := strconv.Atoi(n)
		if err != nil {
			return nil, fmt.Errorf("bad migration name %q", e.Name())
		}
		migs = append(migs, mig{v, e.Name()})
	}
	sort.Slice(migs, func(i, j int) bool { return migs[i].ver < migs[j].ver })

	conn, err := db.Conn(ctx)
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	var cur int
	if err := conn.QueryRowContext(ctx, "PRAGMA user_version").Scan(&cur); err != nil {
		return nil, err
	}
	if len(migs) > 0 && cur > migs[len(migs)-1].ver {
		return nil, fmt.Errorf("db schema version %d is newer than binary (%d): downgrade not supported", cur, migs[len(migs)-1].ver)
	}
	for _, m := range migs {
		if m.ver <= cur {
			continue
		}
		body, err := migrationsFS.ReadFile("migrations/" + m.name)
		if err != nil {
			return applied, err
		}
		if _, err := conn.ExecContext(ctx, "BEGIN IMMEDIATE"); err != nil {
			return applied, err
		}
		_, err = conn.ExecContext(ctx, string(body))
		if err == nil {
			// PRAGMA はバインド不可のため整数を直接埋め込む
			_, err = conn.ExecContext(ctx, fmt.Sprintf("PRAGMA user_version = %d", m.ver))
		}
		if err != nil {
			conn.ExecContext(ctx, "ROLLBACK")
			return applied, fmt.Errorf("migration %s: %w", m.name, err)
		}
		if _, err := conn.ExecContext(ctx, "COMMIT"); err != nil {
			return applied, err
		}
		applied = append(applied, m.ver)
	}
	return applied, nil
}

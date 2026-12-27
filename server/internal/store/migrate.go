package store

import (
	"context"
	"database/sql"
	"fmt"
	"io/fs"
	"os"
	"sort"
	"strconv"
	"strings"

	"gilkaxa/server/migrations"
)

type migration struct {
	ver  int
	name string
}

func loadMigrations(fsys fs.FS) ([]migration, error) {
	ents, err := fs.ReadDir(fsys, ".")
	if err != nil {
		return nil, err
	}
	var ms []migration
	for _, e := range ents {
		if !strings.HasSuffix(e.Name(), ".sql") {
			continue
		}
		n, _, _ := strings.Cut(e.Name(), "_")
		v, err := strconv.Atoi(n)
		if err != nil || v < 1 {
			return nil, fmt.Errorf("store: bad migration name %q", e.Name())
		}
		ms = append(ms, migration{v, e.Name()})
	}
	sort.Slice(ms, func(i, j int) bool { return ms[i].ver < ms[j].ver })
	for i, m := range ms {
		if m.ver != i+1 {
			return nil, fmt.Errorf("store: migration numbers must be contiguous from 1 (got %q at position %d)", m.name, i+1)
		}
	}
	return ms, nil
}

// BackupPath は適用前バックアップのパス。<db>.pre-v<現在の版>-<Unix 秒>.bak
func backupPath(dbPath string, cur int, clock Clock) string {
	return fmt.Sprintf("%s.pre-v%d-%d.bak", dbPath, cur, clock.Now().Unix())
}

// migrate は未適用の番号付き SQL を順に適用する(前進のみ・冪等)。
// 版は PRAGMA user_version。既存 DB(版 >= 1)に適用するときは、先に VACUUM INTO でバックアップする。
func migrate(ctx context.Context, db *sql.DB, path string, clock Clock) error {
	return migrateWith(ctx, db, path, clock, migrations.FS)
}

// migrateWith は migrate の本体。テストが fs を差し替えられるよう分けてある。
func migrateWith(ctx context.Context, db *sql.DB, path string, clock Clock, fsys fs.FS) error {
	ms, err := loadMigrations(fsys)
	if err != nil {
		return err
	}
	latest := 0
	if len(ms) > 0 {
		latest = ms[len(ms)-1].ver
	}
	conn, err := db.Conn(ctx)
	if err != nil {
		return err
	}
	defer conn.Close()

	var cur int
	if err := conn.QueryRowContext(ctx, "PRAGMA user_version").Scan(&cur); err != nil {
		return err
	}
	if cur > latest {
		return fmt.Errorf("%w: db version %d, binary %d", ErrSchemaTooNew, cur, latest)
	}
	if cur == latest {
		return nil
	}
	if cur >= 1 {
		bp := backupPath(path, cur, clock)
		if _, err := os.Stat(bp); err == nil {
			// 同じ秒の再実行などで既にある。上書きせず、別名にする。
			bp = fmt.Sprintf("%s.%d", bp, os.Getpid())
		}
		if _, err := conn.ExecContext(ctx, "VACUUM INTO ?", bp); err != nil {
			return fmt.Errorf("store: pre-migration backup: %w", err)
		}
	}
	for _, m := range ms {
		if m.ver <= cur {
			continue
		}
		body, err := fs.ReadFile(fsys, m.name)
		if err != nil {
			return err
		}
		if _, err := conn.ExecContext(ctx, "BEGIN IMMEDIATE"); err != nil {
			return err
		}
		_, err = conn.ExecContext(ctx, string(body))
		if err == nil {
			// PRAGMA はバインドできないため整数を直接埋め込む(m.ver は Atoi 済み)。
			_, err = conn.ExecContext(ctx, fmt.Sprintf("PRAGMA user_version = %d", m.ver))
		}
		if err == nil {
			// meta は初回起動で作られる。既にあれば診断用の版を揃える(無ければ 0 行更新)。
			_, err = conn.ExecContext(ctx, fmt.Sprintf("UPDATE meta SET schema_version = %d", m.ver))
		}
		if err != nil {
			_, _ = conn.ExecContext(ctx, "ROLLBACK")
			return fmt.Errorf("store: migration %s: %w", m.name, err)
		}
		if _, err := conn.ExecContext(ctx, "COMMIT"); err != nil {
			return err
		}
	}
	return nil
}

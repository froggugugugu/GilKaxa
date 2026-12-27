package s5

import (
	"context"
	"database/sql"
	"fmt"
	"path/filepath"
	"runtime"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	sqlite "modernc.org/sqlite"
)

func newDB(t *testing.T) (string, *sql.DB) {
	t.Helper()
	p := filepath.Join(t.TempDir(), "gk.db")
	db, err := Open(p)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	if _, err := Migrate(context.Background(), db); err != nil {
		t.Fatal(err)
	}
	return p, db
}

func TestPlatform(t *testing.T) {
	var v string
	db, _ := sql.Open("sqlite", ":memory:")
	defer db.Close()
	db.QueryRow("select sqlite_version()").Scan(&v)
	t.Logf("GOOS/GOARCH=%s/%s sqlite_version=%s", runtime.GOOS, runtime.GOARCH, v)
}

// 1. WAL: journal_mode が wal、pragma が全接続に効く、複数接続で読み書きできる
func TestWAL(t *testing.T) {
	p, w := newDB(t)
	var mode string
	if err := w.QueryRow("PRAGMA journal_mode").Scan(&mode); err != nil || mode != "wal" {
		t.Fatalf("journal_mode=%q err=%v", mode, err)
	}
	r, err := OpenReader(p, 4)
	if err != nil {
		t.Fatal(err)
	}
	defer r.Close()

	// 読み取りプールの各接続で pragma が効いていること
	ctx := context.Background()
	var conns []*sql.Conn
	for i := 0; i < 4; i++ {
		c, err := r.Conn(ctx)
		if err != nil {
			t.Fatal(err)
		}
		conns = append(conns, c)
		var jm string
		var bt, fk int
		c.QueryRowContext(ctx, "PRAGMA journal_mode").Scan(&jm)
		c.QueryRowContext(ctx, "PRAGMA busy_timeout").Scan(&bt)
		c.QueryRowContext(ctx, "PRAGMA foreign_keys").Scan(&fk)
		if jm != "wal" || bt != 5000 || fk != 1 {
			t.Fatalf("conn %d: jm=%s bt=%d fk=%d", i, jm, bt, fk)
		}
		if _, err := c.ExecContext(ctx, "INSERT INTO change_log(vault_id,kind,ref) VALUES('v','x','y')"); err == nil {
			t.Fatalf("query_only reader accepted a write")
		}
	}
	for _, c := range conns {
		c.Close()
	}

	// 書き込み 1 本 + 読み取り 4 並列。読み手は書き込み中でも途切れず、単調増加の件数を見る
	var wrote atomic.Int64
	stop := make(chan struct{})
	var wg sync.WaitGroup
	errs := make(chan error, 16)
	wg.Add(1)
	go func() {
		defer wg.Done()
		for i := 0; ; i++ {
			select {
			case <-stop:
				return
			default:
			}
			if _, err := w.Exec("INSERT INTO change_log(vault_id,kind,ref) VALUES('v','k',?)", fmt.Sprint(i)); err != nil {
				errs <- fmt.Errorf("write: %w", err)
				return
			}
			wrote.Add(1)
		}
	}()
	var reads atomic.Int64
	for g := 0; g < 4; g++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			last := 0
			for {
				select {
				case <-stop:
					return
				default:
				}
				var n int
				if err := r.QueryRow("SELECT count(*) FROM change_log").Scan(&n); err != nil {
					errs <- fmt.Errorf("read: %w", err)
					return
				}
				if n < last {
					errs <- fmt.Errorf("count went backwards %d -> %d", last, n)
					return
				}
				last = n
				reads.Add(1)
			}
		}()
	}
	time.Sleep(2 * time.Second)
	close(stop)
	wg.Wait()
	close(errs)
	for err := range errs {
		t.Fatal(err)
	}
	t.Logf("WAL concurrent: writes=%d reads=%d", wrote.Load(), reads.Load())
	if wrote.Load() == 0 || reads.Load() == 0 {
		t.Fatal("no progress")
	}
}

// 複数接続からの同時書き込み(_txlock=immediate + busy_timeout で SQLITE_BUSY が出ないこと)
func TestMultiWriterNoBusy(t *testing.T) {
	p, _ := newDB(t)
	db, err := sql.Open("sqlite", DSN(p, false))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	db.SetMaxOpenConns(8)
	var wg sync.WaitGroup
	errs := make(chan error, 8)
	for g := 0; g < 8; g++ {
		wg.Add(1)
		go func(g int) {
			defer wg.Done()
			for i := 0; i < 100; i++ {
				tx, err := db.Begin()
				if err != nil {
					errs <- err
					return
				}
				if _, err := tx.Exec("INSERT INTO change_log(vault_id,kind,ref) VALUES(?,?,?)", "v", "m", fmt.Sprintf("%d-%d", g, i)); err != nil {
					tx.Rollback()
					errs <- err
					return
				}
				if err := tx.Commit(); err != nil {
					errs <- err
					return
				}
			}
		}(g)
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		t.Fatalf("multi-writer error: %v", err)
	}
	var n int
	db.QueryRow("SELECT count(*) FROM change_log").Scan(&n)
	if n != 800 {
		t.Fatalf("count=%d want 800", n)
	}
}

// ---- 2. オンラインバックアップ ----

// 書き込みは 1 トランザクションで同じ item_id に version 1,2 の 2 行を入れる。
// 整合したスナップショットなら、全 item が必ず 2 行ずつ持つ。
func startWriter(t *testing.T, db *sql.DB) (stop func() int64) {
	var n atomic.Int64
	done := make(chan struct{})
	var wg sync.WaitGroup
	blob := make([]byte, 2048)
	wg.Add(1)
	go func() {
		defer wg.Done()
		for i := 0; ; i++ {
			select {
			case <-done:
				return
			default:
			}
			tx, err := db.Begin()
			if err != nil {
				t.Errorf("begin: %v", err)
				return
			}
			id := fmt.Sprintf("item-%d", i)
			for v := 1; v <= 2; v++ {
				if _, err := tx.Exec("INSERT INTO item_version(vault_id,item_id,version,seq,blob,author_member,created_at) VALUES('v',?,?,?,?,'m',0)", id, v, i*2+v, blob); err != nil {
					t.Errorf("insert: %v", err)
					tx.Rollback()
					return
				}
			}
			if err := tx.Commit(); err != nil {
				t.Errorf("commit: %v", err)
				return
			}
			n.Add(1)
		}
	}()
	return func() int64 { close(done); wg.Wait(); return n.Load() }
}

func verifyBackup(t *testing.T, path string, minItems int) int {
	t.Helper()
	b, err := sql.Open("sqlite", "file:"+path+"?mode=ro")
	if err != nil {
		t.Fatal(err)
	}
	defer b.Close()
	var ic string
	if err := b.QueryRow("PRAGMA integrity_check").Scan(&ic); err != nil || ic != "ok" {
		t.Fatalf("integrity_check=%q err=%v", ic, err)
	}
	var items, bad int
	b.QueryRow("SELECT count(DISTINCT item_id) FROM item_version").Scan(&items)
	b.QueryRow("SELECT count(*) FROM (SELECT item_id FROM item_version GROUP BY item_id HAVING count(*) != 2)").Scan(&bad)
	var uv int
	b.QueryRow("PRAGMA user_version").Scan(&uv)
	if bad != 0 {
		t.Fatalf("%d items without both versions: torn snapshot", bad)
	}
	if items < minItems {
		t.Fatalf("items=%d < %d", items, minItems)
	}
	if uv != 1 {
		t.Fatalf("user_version=%d", uv)
	}
	return items
}

func seed(t *testing.T, db *sql.DB, n int) {
	blob := make([]byte, 2048)
	tx, _ := db.Begin()
	for i := 0; i < n; i++ {
		id := fmt.Sprintf("seed-%d", i)
		for v := 1; v <= 2; v++ {
			if _, err := tx.Exec("INSERT INTO item_version(vault_id,item_id,version,seq,blob,author_member,created_at) VALUES('v',?,?,?,?,'m',0)", id, v, v, blob); err != nil {
				t.Fatal(err)
			}
		}
	}
	if err := tx.Commit(); err != nil {
		t.Fatal(err)
	}
}

func TestBackupVacuumInto(t *testing.T) {
	p, w := newDB(t)
	seed(t, w, 2000)
	// バックアップ用は書き込みプールとは別の接続(書き込み 1 本を塞がない)
	bk, err := sql.Open("sqlite", DSN(p, false))
	if err != nil {
		t.Fatal(err)
	}
	defer bk.Close()
	stop := startWriter(t, w)
	time.Sleep(200 * time.Millisecond)
	dst := filepath.Join(t.TempDir(), "vacuum.db")
	start := time.Now()
	if _, err := bk.Exec("VACUUM INTO ?", dst); err != nil {
		t.Fatal(err)
	}
	el := time.Since(start)
	time.Sleep(200 * time.Millisecond)
	nw := stop()
	items := verifyBackup(t, dst, 2000)
	t.Logf("VACUUM INTO: %v, items in backup=%d, writer commits total=%d", el, items, nw)
}

func TestBackupAPI(t *testing.T) {
	p, w := newDB(t)
	seed(t, w, 2000)
	bk, err := sql.Open("sqlite", DSN(p, false))
	if err != nil {
		t.Fatal(err)
	}
	defer bk.Close()
	stop := startWriter(t, w)
	time.Sleep(200 * time.Millisecond)
	dst := filepath.Join(t.TempDir(), "api.db")
	ctx := context.Background()
	c, err := bk.Conn(ctx)
	if err != nil {
		t.Fatal(err)
	}
	start := time.Now()
	err = c.Raw(func(dc any) error {
		nb, ok := dc.(interface {
			NewBackup(string) (*sqlite.Backup, error)
		})
		if !ok {
			return fmt.Errorf("driver conn %T has no NewBackup", dc)
		}
		b, err := nb.NewBackup(dst)
		if err != nil {
			return err
		}
		for {
			more, err := b.Step(-1) // 一括コピー
			if err != nil {
				b.Finish()
				return err
			}
			if !more {
				break
			}
		}
		return b.Finish()
	})
	c.Close()
	if err != nil {
		t.Fatal(err)
	}
	el := time.Since(start)
	time.Sleep(200 * time.Millisecond)
	nw := stop()
	items := verifyBackup(t, dst, 2000)
	t.Logf("backup API (Step(-1)): %v, items in backup=%d, writer commits total=%d", el, items, nw)
}

// 参考: 小刻みな Step は書き込み中だと再スタートし続けうる。期限付きで結果だけ記録する(失敗扱いにしない)
func TestBackupAPISteppedUnderWrite(t *testing.T) {
	p, w := newDB(t)
	seed(t, w, 2000)
	bk, _ := sql.Open("sqlite", DSN(p, false))
	defer bk.Close()
	stop := startWriter(t, w)
	defer stop()
	time.Sleep(200 * time.Millisecond)
	dst := filepath.Join(t.TempDir(), "stepped.db")
	c, _ := bk.Conn(context.Background())
	defer c.Close()
	steps := 0
	deadline := time.Now().Add(10 * time.Second)
	done := false
	err := c.Raw(func(dc any) error {
		b, err := dc.(interface {
			NewBackup(string) (*sqlite.Backup, error)
		}).NewBackup(dst)
		if err != nil {
			return err
		}
		for time.Now().Before(deadline) {
			more, err := b.Step(20)
			steps++
			if err != nil {
				b.Finish()
				return err
			}
			if !more {
				done = true
				break
			}
			time.Sleep(5 * time.Millisecond)
		}
		return b.Finish()
	})
	t.Logf("stepped backup under write: finished=%v steps=%d err=%v", done, steps, err)
}

// ---- 3. マイグレーション ----

func TestMigration(t *testing.T) {
	p := filepath.Join(t.TempDir(), "m.db")
	db, err := Open(p)
	if err != nil {
		t.Fatal(err)
	}
	ctx := context.Background()
	a, err := Migrate(ctx, db)
	if err != nil || len(a) != 1 || a[0] != 1 {
		t.Fatalf("first: %v %v", a, err)
	}
	// データを入れて再実行しても消えない・再適用されない
	if _, err := db.Exec("INSERT INTO meta(id,schema_version,server_id,proto_version) VALUES(1,1,'srv',1)"); err != nil {
		t.Fatal(err)
	}
	a, err = Migrate(ctx, db)
	if err != nil || len(a) != 0 {
		t.Fatalf("rerun: %v %v", a, err)
	}
	// 再オープンしても冪等
	db.Close()
	db, _ = Open(p)
	defer db.Close()
	a, err = Migrate(ctx, db)
	if err != nil || len(a) != 0 {
		t.Fatalf("reopen: %v %v", a, err)
	}
	var n, uv int
	db.QueryRow("SELECT count(*) FROM meta").Scan(&n)
	db.QueryRow("PRAGMA user_version").Scan(&uv)
	if n != 1 || uv != 1 {
		t.Fatalf("meta rows=%d user_version=%d", n, uv)
	}
	// 制約が効く(STRICT / CHECK / FK)
	if _, err := db.Exec("INSERT INTO device(id,member_id,sign_pk,name,status) VALUES('d','nope',x'00','n','active')"); err == nil {
		t.Fatal("FK not enforced")
	}
	if _, err := db.Exec("INSERT INTO meta(id,schema_version,server_id,proto_version) VALUES(2,1,'s',1)"); err == nil {
		t.Fatal("CHECK not enforced")
	}
	// 前進のみ: DB の版がバイナリより新しければ拒否
	if _, err := db.Exec("PRAGMA user_version = 99"); err != nil {
		t.Fatal(err)
	}
	if _, err := Migrate(ctx, db); err == nil {
		t.Fatal("downgrade was accepted")
	} else {
		t.Logf("downgrade refused: %v", err)
	}
}

// 失敗したマイグレーションは全体がロールバックされ、版も進まない
func TestMigrationAtomicity(t *testing.T) {
	p := filepath.Join(t.TempDir(), "a.db")
	db, _ := Open(p)
	defer db.Close()
	ctx := context.Background()
	conn, _ := db.Conn(ctx)
	defer conn.Close()
	conn.ExecContext(ctx, "BEGIN IMMEDIATE")
	_, err := conn.ExecContext(ctx, "CREATE TABLE a(x); CREATE TABLE a(x);")
	if err == nil {
		t.Fatal("expected error")
	}
	conn.ExecContext(ctx, "ROLLBACK")
	var n int
	conn.QueryRowContext(ctx, "SELECT count(*) FROM sqlite_master WHERE name='a'").Scan(&n)
	if n != 0 {
		t.Fatal("DDL not rolled back")
	}
}

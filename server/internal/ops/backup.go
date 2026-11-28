package ops

import (
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"

	"filippo.io/age"

	"gilkaxa/server/internal/store"
)

// BackupConfig はバックアップの設定。
type BackupConfig struct {
	// Dir は暗号化バックアップの保存先(必須)。
	Dir string
	// CopyDir はコピー先のローカルパス(空なら何もしない)。
	CopyDir string
	// CopyCmd は外部コマンドの引数配列(空なら何もしない)。シェルは経由しない。
	// 各引数の {file}(保存したファイルの絶対パス)と {name}(ファイル名)を置換する。どちらも無ければ末尾に {file} を足す。
	CopyCmd []string
	// CopyTimeout は外部コマンドの実行上限。0 なら 10 分。
	CopyTimeout time.Duration
	// Retention は世代管理。Dir と CopyDir の両方に適用する。
	Retention RetentionConfig
}

// BackupResult は 1 回のバックアップ結果。
type BackupResult struct {
	Path    string   // 保存した暗号化ファイル
	Removed []string // 世代管理で削除したファイル名(Dir 側)
}

// ParseRecipient は age の X25519 公開鍵("age1...")を解釈する。秘密鍵は受け付けない。
func ParseRecipient(s string) (age.Recipient, error) {
	r, err := age.ParseX25519Recipient(strings.TrimSpace(s))
	if err != nil {
		return nil, errors.New("age 公開鍵(age1...)として解釈できません")
	}
	return r, nil
}

// RunBackup は SQLite のオンラインバックアップを取り、recipient 宛てに age で暗号化して Dir に保存する。
// その後、世代管理とコピーを行い、結果を ops_event(kind=backup)に記録する(detail に内容は含めない)。
//
// 平文は VACUUM INTO の出力として 0700 の一時ディレクトリ(Dir 配下)にだけ存在し、暗号化の直後(エラー時も)削除する。
// 暗号化ファイルの保存に成功すればコピーや世代管理が失敗してもファイルは残り、そのエラーを返す。
func RunBackup(ctx context.Context, st *store.Store, clock store.Clock, cfg BackupConfig, recipient string) (BackupResult, error) {
	if clock == nil {
		clock = store.SystemClock
	}
	var res BackupResult
	rcpt, err := ParseRecipient(recipient)
	if err != nil {
		return res, err
	}
	if err := os.MkdirAll(cfg.Dir, 0o700); err != nil {
		return res, fmt.Errorf("バックアップ先を作れません: %w", err)
	}
	CleanupStaleTemp(cfg.Dir) // 前回の異常終了で残った平文の一時ディレクトリ
	name := BackupName(clock.Now())
	final := filepath.Join(cfg.Dir, name)

	if err := encryptSnapshot(ctx, st, cfg.Dir, final, rcpt); err != nil {
		record(ctx, st, "backup_failed", "encrypt")
		return res, err
	}
	res.Path = final

	var errs []error
	removed, err := ApplyRetention(cfg.Dir, cfg.Retention)
	res.Removed = removed
	if err != nil {
		errs = append(errs, err)
	}
	if cfg.CopyDir != "" {
		if err := copyToDir(final, cfg.CopyDir, cfg.Retention); err != nil {
			errs = append(errs, err)
		}
	}
	if len(cfg.CopyCmd) > 0 {
		if err := runCopyCmd(ctx, cfg, final, name); err != nil {
			errs = append(errs, err)
		}
	}
	if len(errs) > 0 {
		record(ctx, st, "backup_failed", "post_process")
		return res, errors.Join(errs...)
	}
	record(ctx, st, "backup", "ok")
	return res, nil
}

// tmpPrefix は encryptSnapshot が Dir 配下に作る一時ディレクトリの接頭辞(平文のスナップショットを含む)。
const tmpPrefix = ".tmp-"

// CleanupStaleTemp は dir 直下の一時ディレクトリ(.tmp-*)を削除する。異常終了(kill・電源断)で残った平文スナップショットを
// 消すためのもの。起動時とバックアップ開始時に呼ぶ(バックアップは同時に 1 つしか走らないので、動作中のものは無い)。
// 削除した件数を返す。dir が無い・読めないときは 0。
func CleanupStaleTemp(dir string) int {
	ents, err := os.ReadDir(dir)
	if err != nil {
		return 0
	}
	n := 0
	for _, e := range ents {
		if e.IsDir() && strings.HasPrefix(e.Name(), tmpPrefix) {
			if os.RemoveAll(filepath.Join(dir, e.Name())) == nil {
				n++
			}
		}
	}
	return n
}

func record(ctx context.Context, st *store.Store, kind, detail string) {
	_ = st.Update(ctx, func(q *store.Queries) error { return q.InsertOpsEvent(ctx, kind, detail) })
}

// encryptSnapshot は一時ディレクトリに作ったスナップショットを暗号化して final に原子的に置く。
func encryptSnapshot(ctx context.Context, st *store.Store, dir, final string, rcpt age.Recipient) error {
	tmpDir, err := os.MkdirTemp(dir, tmpPrefix) // 0700
	if err != nil {
		return fmt.Errorf("一時ディレクトリを作れません: %w", err)
	}
	defer os.RemoveAll(tmpDir)
	plain := filepath.Join(tmpDir, "snapshot.db")
	if err := st.Backup(ctx, plain); err != nil {
		return err
	}
	if err := os.Chmod(plain, 0o600); err != nil {
		return err
	}
	in, err := os.Open(plain)
	if err != nil {
		return err
	}
	defer in.Close()
	partial := filepath.Join(tmpDir, "out.age")
	out, err := os.OpenFile(partial, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return err
	}
	if err := encryptStream(out, in, rcpt); err != nil {
		out.Close()
		return fmt.Errorf("暗号化に失敗: %w", err)
	}
	if err := out.Sync(); err != nil {
		out.Close()
		return err
	}
	if err := out.Close(); err != nil {
		return err
	}
	return os.Rename(partial, final) // 同じ Dir 配下なので原子的
}

func encryptStream(dst io.Writer, src io.Reader, rcpt age.Recipient) error {
	w, err := age.Encrypt(dst, rcpt)
	if err != nil {
		return err
	}
	if _, err := io.Copy(w, src); err != nil {
		return err
	}
	return w.Close()
}

// copyToDir は src を dstDir へ複製し(一時名 → rename)、dstDir にも世代管理を適用する。
func copyToDir(src, dstDir string, ret RetentionConfig) error {
	if err := os.MkdirAll(dstDir, 0o700); err != nil {
		return fmt.Errorf("コピー先を作れません: %w", err)
	}
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()
	tmp, err := os.CreateTemp(dstDir, ".copy-*")
	if err != nil {
		return fmt.Errorf("コピーに失敗: %w", err)
	}
	defer os.Remove(tmp.Name()) // rename 後は失敗するだけで無害
	if _, err := io.Copy(tmp, in); err != nil {
		tmp.Close()
		return fmt.Errorf("コピーに失敗: %w", err)
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	if err := os.Rename(tmp.Name(), filepath.Join(dstDir, filepath.Base(src))); err != nil {
		return fmt.Errorf("コピーに失敗: %w", err)
	}
	if _, err := ApplyRetention(dstDir, ret); err != nil {
		return err
	}
	return nil
}

// expandCopyCmd は CopyCmd の {file} / {name} を置換した引数配列を返す。
func expandCopyCmd(args []string, file, name string) []string {
	out := make([]string, len(args))
	used := false
	r := strings.NewReplacer("{file}", file, "{name}", name)
	for i, a := range args {
		out[i] = r.Replace(a)
		if out[i] != a {
			used = true
		}
	}
	if !used {
		out = append(out, file)
	}
	return out
}

// runCopyCmd は外部コマンドをシェルを介さず実行する。出力はエラー文に含めない(認証情報の混入を避ける)。
func runCopyCmd(ctx context.Context, cfg BackupConfig, file, name string) error {
	timeout := cfg.CopyTimeout
	if timeout <= 0 {
		timeout = 10 * time.Minute
	}
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	argv := expandCopyCmd(cfg.CopyCmd, file, name)
	cmd := exec.CommandContext(ctx, argv[0], argv[1:]...)
	cmd.Stdout, cmd.Stderr = io.Discard, io.Discard
	if err := cmd.Run(); err != nil {
		return fmt.Errorf("コピーコマンド(%s)が失敗: %w", filepath.Base(argv[0]), err)
	}
	return nil
}

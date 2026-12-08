package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"path/filepath"

	"gilkaxa/server/internal/ops"
	"gilkaxa/server/internal/store"
)

// runRestore は `gilkaxad restore --identity <秘密鍵> --in <暗号化バックアップ> --data-dir <空の DB の場所> [--force-keys]` を実行する。
// 復元のたびに restore_id を作り直し、確認コードを標準出力に出す(付録 B.3a)。
func runRestore(args []string, stdout io.Writer) error {
	return runRestoreWith(args, stdout, ops.RestoreOptions{})
}

// runRestoreWith は runRestore の乱数・時計を注入できる版。
func runRestoreWith(args []string, stdout io.Writer, opt ops.RestoreOptions) error {
	fs := flag.NewFlagSet("restore", flag.ContinueOnError)
	fs.SetOutput(io.Discard)
	identity := fs.String("identity", "", "age の秘密鍵ファイル(人間が別に保管したもの)")
	in := fs.String("in", "", "暗号化バックアップ(*.tar.age)")
	dataDir := fs.String("data-dir", "", "復元先のデータディレクトリ(gilkaxa.db が無いこと)")
	force := fs.Bool("force-keys", false, "データディレクトリにある証明書・鍵・server_secret をバックアップのもので置き換える(既定は拒否)")
	if err := fs.Parse(args); err != nil {
		return fmt.Errorf("使い方: gilkaxad restore --identity <秘密鍵> --in <バックアップ> --data-dir <ディレクトリ>: %w", err)
	}
	if *identity == "" || *in == "" || *dataDir == "" || fs.NArg() != 0 {
		return errors.New("使い方: gilkaxad restore --identity <秘密鍵> --in <バックアップ> --data-dir <ディレクトリ>(3 つとも必須)")
	}
	opt.ForceKeys = *force
	res, err := ops.Restore(context.Background(), *identity, *in, *dataDir, opt)
	if err != nil {
		return err
	}
	fmt.Fprintf(stdout, "復元しました: %s\n", *dataDir)
	printRestoreResult(stdout, res)
	return nil
}

// runMarkRestored は `gilkaxad mark-restored --data-dir <DB の場所>` を実行する。
// `gilkaxad restore` を使わずにスナップショットなどで DB を戻した場合に、同じ系統の更新だけを既存の DB に行う。
// サーバーは止めてから実行する(動いていても hello / sync は毎回 DB を読むので反映はされる)。
func runMarkRestored(args []string, stdout io.Writer) error {
	return runMarkRestoredWith(args, stdout, ops.RestoreOptions{})
}

func runMarkRestoredWith(args []string, stdout io.Writer, opt ops.RestoreOptions) error {
	fs := flag.NewFlagSet("mark-restored", flag.ContinueOnError)
	fs.SetOutput(io.Discard)
	dataDir := fs.String("data-dir", "", "復元済みの DB があるデータディレクトリ")
	if err := fs.Parse(args); err != nil {
		return fmt.Errorf("使い方: gilkaxad mark-restored --data-dir <ディレクトリ>: %w", err)
	}
	if *dataDir == "" || fs.NArg() != 0 {
		return errors.New("使い方: gilkaxad mark-restored --data-dir <ディレクトリ>(必須)")
	}
	ctx := context.Background()
	st, err := store.Open(ctx, filepath.Join(*dataDir, ops.DBFileName), store.Options{Clock: opt.Clock})
	if err != nil {
		return fmt.Errorf("DB を開けません: %w", err)
	}
	defer st.Close()
	res, err := ops.MarkRestored(ctx, st, opt.Clock, opt.Rand)
	if err != nil {
		return err
	}
	fmt.Fprintf(stdout, "復元済みとして記録しました: %s\n", *dataDir)
	printRestoreResult(stdout, res)
	return nil
}

// printRestoreResult は管理者が控える値を出す。確認コードは管理者の端末の表示と見比べる(秘密ではない)。
func printRestoreResult(w io.Writer, r ops.RestoreResult) {
	fmt.Fprintf(w, "restore_epoch : %d\n", r.RestoreEpoch)
	fmt.Fprintf(w, "restore_id    : %s\n", r.RestoreID)
	fmt.Fprintf(w, "head_seq      : %d\n", r.HeadSeq)
	fmt.Fprintf(w, "確認コード    : %s\n", r.ConfirmCode)
	fmt.Fprintln(w, "管理者の端末で、表示された確認コードがこの値と同じことを確かめてから復元を宣言してください。")
}

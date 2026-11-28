package main

import (
	"errors"
	"flag"
	"fmt"
	"io"

	"gilkaxa/server/internal/ops"
)

// runRestore は `gilkaxad restore --identity <秘密鍵> --in <暗号化バックアップ> --data-dir <空の DB の場所>` を実行する。
func runRestore(args []string, stdout io.Writer) error {
	fs := flag.NewFlagSet("restore", flag.ContinueOnError)
	fs.SetOutput(io.Discard)
	identity := fs.String("identity", "", "age の秘密鍵ファイル(人間が別に保管したもの)")
	in := fs.String("in", "", "暗号化バックアップ(*.db.age)")
	dataDir := fs.String("data-dir", "", "復元先のデータディレクトリ(gilkaxa.db が無いこと)")
	if err := fs.Parse(args); err != nil {
		return fmt.Errorf("使い方: gilkaxad restore --identity <秘密鍵> --in <バックアップ> --data-dir <ディレクトリ>: %w", err)
	}
	if *identity == "" || *in == "" || *dataDir == "" || fs.NArg() != 0 {
		return errors.New("使い方: gilkaxad restore --identity <秘密鍵> --in <バックアップ> --data-dir <ディレクトリ>(3 つとも必須)")
	}
	if err := ops.Restore(*identity, *in, *dataDir); err != nil {
		return err
	}
	fmt.Fprintf(stdout, "復元しました: %s\n", *dataDir)
	return nil
}

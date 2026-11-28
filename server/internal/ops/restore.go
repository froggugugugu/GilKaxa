package ops

import (
	"bytes"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"

	"filippo.io/age"
)

// DBFileName はデータディレクトリ内の DB ファイル名(main の起動と同じ)。
const DBFileName = "gilkaxa.db"

var sqliteMagic = []byte("SQLite format 3\x00")

// Restore は暗号化バックアップ inPath を identityPath の age 秘密鍵で復号し、dataDir/gilkaxa.db に置く。
//   - 秘密鍵は人間が別に保管したファイルを、この呼び出しの間だけ読む(サーバーの設定・DB には置かない)。
//   - dataDir に gilkaxa.db / -wal / -shm のどれかが既にあれば何もせず拒否する(既存 DB を上書きしない)。
//   - 復号結果は 0600 の一時ファイルに書き、SQLite のヘッダーを確かめてから既存を上書きしない形で置く。
//   - 復元後は通常起動でマイグレーション(前進のみ)が適用される。
func Restore(identityPath, inPath, dataDir string) error {
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		return fmt.Errorf("データディレクトリを用意できません: %w", err)
	}
	for _, suffix := range []string{"", "-wal", "-shm"} {
		if _, err := os.Lstat(filepath.Join(dataDir, DBFileName+suffix)); err == nil {
			return fmt.Errorf("データディレクトリに既存の DB があるため復元しません(%s)", DBFileName+suffix)
		} else if !errors.Is(err, os.ErrNotExist) {
			return err
		}
	}

	idf, err := os.Open(identityPath)
	if err != nil {
		return fmt.Errorf("秘密鍵ファイルを開けません: %w", err)
	}
	ids, err := age.ParseIdentities(idf)
	idf.Close()
	if err != nil {
		return errors.New("秘密鍵ファイルを解釈できません")
	}
	in, err := os.Open(inPath)
	if err != nil {
		return fmt.Errorf("バックアップを開けません: %w", err)
	}
	defer in.Close()
	r, err := age.Decrypt(in, ids...)
	if err != nil {
		return fmt.Errorf("復号できません(鍵が違うかファイルが壊れています): %w", err)
	}

	tmp, err := os.CreateTemp(dataDir, ".restore-*") // 0600
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	head := make([]byte, len(sqliteMagic))
	if _, err := io.ReadFull(r, head); err != nil || !bytes.Equal(head, sqliteMagic) {
		tmp.Close()
		return errors.New("復号結果が SQLite の DB ではありません")
	}
	if _, err := tmp.Write(head); err != nil {
		tmp.Close()
		return err
	}
	if _, err := io.Copy(tmp, r); err != nil { // 認証付き暗号なので改ざん・切り詰めはここで失敗する
		tmp.Close()
		return fmt.Errorf("復号に失敗: %w", err)
	}
	if err := tmp.Sync(); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	final := filepath.Join(dataDir, DBFileName)
	if err := os.Link(tmp.Name(), final); err != nil { // 既存があれば失敗する(rename と違い上書きしない)
		if errors.Is(err, os.ErrExist) {
			return fmt.Errorf("データディレクトリに既存の DB があるため復元しません(%s)", DBFileName)
		}
		return fmt.Errorf("DB を配置できません: %w", err)
	}
	return nil
}

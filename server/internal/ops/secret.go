package ops

import (
	"crypto/rand"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
)

// ServerSecretFile は偽ソルト・偽 recovery_wrap の鍵になるサーバーの秘密のファイル名(DATA_DIR 直下、0600)。
const ServerSecretFile = "server_secret"

// ServerSecretLen は秘密の長さ(バイト)。
const ServerSecretLen = 32

// LoadOrCreateServerSecret は DATA_DIR/server_secret を読む。無ければ乱数で作る(0600、排他的に作成)。
// 失われても保管データは壊れない(未知のメンバーへの偽の応答が変わるだけ)。
func LoadOrCreateServerSecret(dataDir string) ([]byte, error) {
	path := filepath.Join(dataDir, ServerSecretFile)
	for range 2 {
		b, err := os.ReadFile(path) // #nosec G304 -- 運用者が決める data ディレクトリ配下の固定名
		if err == nil {
			if len(b) != ServerSecretLen {
				return nil, fmt.Errorf("%s の長さが不正です(%d バイト。期待 %d)", path, len(b), ServerSecretLen)
			}
			return b, nil
		}
		if !errors.Is(err, fs.ErrNotExist) {
			return nil, fmt.Errorf("%s を読めません: %w", path, err)
		}
		secret := make([]byte, ServerSecretLen)
		if _, err := rand.Read(secret); err != nil {
			return nil, err
		}
		f, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600) // #nosec G304 -- 運用者が決める data ディレクトリ配下の固定名
		if errors.Is(err, fs.ErrExist) {
			continue // 別プロセスが先に作った。読み直す
		}
		if err != nil {
			return nil, fmt.Errorf("%s を作れません: %w", path, err)
		}
		_, werr := f.Write(secret)
		if cerr := f.Close(); werr == nil {
			werr = cerr
		}
		if werr != nil {
			_ = os.Remove(path)
			return nil, fmt.Errorf("%s に書けません: %w", path, werr)
		}
		return secret, nil
	}
	return nil, fmt.Errorf("%s を用意できません", path)
}

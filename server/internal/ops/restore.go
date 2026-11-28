package ops

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strconv"

	"filippo.io/age"

	"gilkaxa/server/internal/store"
)

// DBFileName はデータディレクトリ内の DB ファイル名(main の起動と同じ)。
const DBFileName = "gilkaxa.db"

var sqliteMagic = []byte("SQLite format 3\x00")

// RestoreOptions は Restore / MarkRestored の注入点(決定論テスト用)。ゼロ値が本番の挙動。
type RestoreOptions struct {
	// Clock が nil なら実時計(restored_at とマイグレーション前バックアップの名前)。
	Clock store.Clock
	// Rand が nil なら crypto/rand(新しい restore_id)。
	Rand io.Reader
}

// RestoreResult は復元の記録(標準出力に出す値)。秘密は含まない(ID・数値・確認コードだけ)。
type RestoreResult struct {
	ServerID     string
	RestoreID    string
	BaseID       string
	RestoreEpoch int64
	HeadSeq      int64
	ConfirmCode  string
}

// Restore は暗号化バックアップ inPath を identityPath の age 秘密鍵で復号し、dataDir/gilkaxa.db に置く。
//   - 秘密鍵は人間が別に保管したファイルを、この呼び出しの間だけ読む(サーバーの設定・DB には置かない)。
//   - dataDir に gilkaxa.db / -wal / -shm のどれかが既にあれば何もせず拒否する(既存 DB を上書きしない)。
//   - 復号結果は dataDir 内の 0700 の一時ディレクトリに書き、SQLite のヘッダーを確かめ、マイグレーションと
//     系統の更新(MarkRestored: restore_id の作り直しなど。付録 B.3a)を済ませてから、既存を上書きしない形で置く。
//     途中で失敗したら一時ディレクトリごと消し、DB を置かない(中途半端な restore_id を残さない)。
func Restore(ctx context.Context, identityPath, inPath, dataDir string, opt RestoreOptions) (RestoreResult, error) {
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		return RestoreResult{}, fmt.Errorf("データディレクトリを用意できません: %w", err)
	}
	for _, suffix := range []string{"", "-wal", "-shm"} {
		if _, err := os.Lstat(filepath.Join(dataDir, DBFileName+suffix)); err == nil {
			return RestoreResult{}, fmt.Errorf("データディレクトリに既存の DB があるため復元しません(%s)", DBFileName+suffix)
		} else if !errors.Is(err, os.ErrNotExist) {
			return RestoreResult{}, err
		}
	}
	tmpDir, err := os.MkdirTemp(dataDir, ".restore-") // 0700
	if err != nil {
		return RestoreResult{}, err
	}
	defer os.RemoveAll(tmpDir)
	tmpDB := filepath.Join(tmpDir, DBFileName)
	if err := decryptBackup(identityPath, inPath, tmpDB); err != nil {
		return RestoreResult{}, err
	}
	// 一時ディレクトリの DB に対してマイグレーションと系統の更新を行う(1 トランザクション)。
	clock := opt.Clock
	if clock == nil {
		clock = store.SystemClock
	}
	st, err := store.Open(ctx, tmpDB, store.Options{Clock: clock})
	if err != nil {
		return RestoreResult{}, fmt.Errorf("復元した DB を開けません: %w", err)
	}
	res, err := MarkRestored(ctx, st, clock, opt.Rand)
	if err == nil {
		err = st.Checkpoint(ctx)
	}
	if cerr := st.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		return RestoreResult{}, err
	}
	final := filepath.Join(dataDir, DBFileName)
	if err := os.Link(tmpDB, final); err != nil { // 既存があれば失敗する(rename と違い上書きしない)
		if errors.Is(err, os.ErrExist) {
			return RestoreResult{}, fmt.Errorf("データディレクトリに既存の DB があるため復元しません(%s)", DBFileName)
		}
		return RestoreResult{}, fmt.Errorf("DB を配置できません: %w", err)
	}
	return res, nil
}

// MarkRestored は DB の系統を 1 回分進める(`gilkaxad restore` の更新部分。`gilkaxad restore` を使わず
// スナップショットなどで DB を戻した場合の `gilkaxad mark-restored` も同じ)。1 トランザクションで
// restore_base_id = 旧 restore_id、restore_id = 新しい乱数、restore_epoch + 1、restore_head_seq = 最大 seq、restored_at = 現在時刻 を更新し、
// 確認コードを含む結果を返す。rnd が nil なら crypto/rand。
func MarkRestored(ctx context.Context, st *store.Store, clock store.Clock, rnd io.Reader) (RestoreResult, error) {
	if clock == nil {
		clock = store.SystemClock
	}
	if rnd == nil {
		rnd = rand.Reader
	}
	newID, err := randomHexFrom(rnd, 16)
	if err != nil {
		return RestoreResult{}, err
	}
	var res RestoreResult
	err = st.Update(ctx, func(q *store.Queries) error {
		old, err := q.GetMeta(ctx)
		if err != nil {
			return fmt.Errorf("meta を読めません(一度も起動していない DB では使えません): %w", err)
		}
		head, err := q.MaxSeq(ctx)
		if err != nil {
			return err
		}
		if err := q.MarkRestored(ctx, newID, head, clock.Now().Unix()); err != nil {
			return err
		}
		res = RestoreResult{ServerID: old.ServerID, RestoreID: newID, BaseID: old.RestoreID,
			RestoreEpoch: old.RestoreEpoch + 1, HeadSeq: head}
		res.ConfirmCode = RestoreConfirmCode(res.ServerID, res.RestoreID, res.BaseID, res.HeadSeq)
		return nil
	})
	if err != nil {
		return RestoreResult{}, fmt.Errorf("系統の更新に失敗: %w", err)
	}
	return res, nil
}

const crockford = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

// RestoreConfirmCode は復元の確認コード(付録 B.3a)。
// SHA-256("GKX-RESTORE-CODE-v1\n" ‖ server_id ‖ "\n" ‖ restore_id ‖ "\n" ‖ base_restore_id ‖ "\n" ‖ head_seq) の先頭 10 バイトを
// Crockford Base32(大文字 16 文字)にして 4 文字ごとにハイフンで区切る。正は protocol/vectors/restore_declaration.json。
func RestoreConfirmCode(serverID, restoreID, baseID string, headSeq int64) string {
	sum := sha256.Sum256([]byte("GKX-RESTORE-CODE-v1\n" + serverID + "\n" + restoreID + "\n" + baseID + "\n" + strconv.FormatInt(headSeq, 10)))
	var out [19]byte // 16 文字 + ハイフン 3
	n := 0
	for i := 0; i < 16; i++ {
		bit := i * 5 // 80 ビットをちょうど 16 × 5 ビットに分ける
		v := (uint16(sum[bit/8]) << 8) | uint16(sum[bit/8+1])
		out[n] = crockford[(v>>(11-uint(bit%8)))&31]
		n++
		if i%4 == 3 && i != 15 {
			out[n] = '-'
			n++
		}
	}
	return string(out[:n])
}

// decryptBackup は暗号化バックアップを復号して SQLite のヘッダーを確かめ、0600 の dest に書く。
func decryptBackup(identityPath, inPath, dest string) error {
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

	tmp, err := os.OpenFile(dest, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return err
	}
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
	return tmp.Close()
}

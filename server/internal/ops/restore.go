package ops

import (
	"archive/tar"
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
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
	// ForceKeys が true なら、dataDir にある証明書・鍵・server_secret をバックアップのもので置き換える(既定は拒否)。
	ForceKeys bool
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

// Restore は暗号化バックアップ(tar を age で暗号化したもの)inPath を identityPath の age 秘密鍵で復号し、
// DB(gilkaxa.db)・証明書(cert.pem)・鍵(key.pem)・server_secret を dataDir に戻す。
//   - 秘密鍵は人間が別に保管したファイルを、この呼び出しの間だけ読む(サーバーの設定・DB には置かない)。
//   - dataDir に gilkaxa.db / -wal / -shm のどれかが既にあれば何もせず拒否する(既存 DB を上書きしない)。
//   - cert.pem / key.pem / server_secret のどれかが既にあれば、opt.ForceKeys でない限り何もせず拒否する(動いているサーバーの
//     指紋と秘密を黙って差し替えない)。ForceKeys のときだけ原子的に置き換える。
//   - 復号結果は dataDir 内の 0700 の一時ディレクトリに書き(tar そのものは書かない)、SQLite のヘッダー・証明書と鍵の対応・
//     server_secret の長さを確かめ、マイグレーションと系統の更新(MarkRestored: restore_id の作り直しなど。付録 B.3a)を済ませてから置く。
//     途中で失敗したら一時ディレクトリごと消し、何も置かない(中途半端な restore_id を残さない)。
//   - 配置は 鍵 → 証明書 → server_secret → DB の順(DB が最後 = 復元の完了の印)。key.pem と server_secret は 0600、cert.pem は 0644。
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
	if !opt.ForceKeys {
		for _, n := range []string{certFile, keyFile, ServerSecretFile} {
			if _, err := os.Lstat(filepath.Join(dataDir, n)); err == nil {
				return RestoreResult{}, fmt.Errorf("データディレクトリに既存の証明書・鍵・server_secret があるため復元しません(%s)。置き換えるなら --force-keys を付けてください", n)
			} else if !errors.Is(err, os.ErrNotExist) {
				return RestoreResult{}, err
			}
		}
	}
	tmpDir, err := os.MkdirTemp(dataDir, ".restore-") // 0700
	if err != nil {
		return RestoreResult{}, err
	}
	defer os.RemoveAll(tmpDir)
	if err := extractBackup(identityPath, inPath, tmpDir); err != nil {
		return RestoreResult{}, err
	}
	tmpDB := filepath.Join(tmpDir, DBFileName)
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
	var placed []string // 今回新しく置いたもの(DB の配置に失敗したら取り除く。ForceKeys のときは置き換えなので戻せない)
	rollback := func() {
		for _, p := range placed {
			_ = os.Remove(p)
		}
	}
	for _, n := range []string{keyFile, certFile, ServerSecretFile} {
		dest := filepath.Join(dataDir, n)
		if opt.ForceKeys {
			err = os.Rename(filepath.Join(tmpDir, n), dest)
		} else {
			err = os.Link(filepath.Join(tmpDir, n), dest) // 既存があれば失敗する(上書きしない)
			if err == nil {
				placed = append(placed, dest)
			}
		}
		if err != nil {
			rollback()
			return RestoreResult{}, fmt.Errorf("%s を配置できません: %w", n, err)
		}
	}
	final := filepath.Join(dataDir, DBFileName)
	if err := os.Link(tmpDB, final); err != nil { // 既存があれば失敗する(rename と違い上書きしない)
		rollback()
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

// extractBackup は暗号化バックアップを復号して tar を読み、DB・cert.pem・key.pem・server_secret を dest ディレクトリに書く。
// 4 つ以外のファイル名・重複・不足・不正な内容(SQLite でない / 証明書と鍵が対応しない / server_secret の長さが違う)は拒否する。
// 書き出すファイルの権限は cert.pem 以外 0600、cert.pem は 0644。平文の tar はディスクに書かない。
func extractBackup(identityPath, inPath, dest string) error {
	idf, err := os.Open(identityPath) // #nosec G304 -- 運用者が CLI 引数で指定する鍵ファイル
	if err != nil {
		return fmt.Errorf("秘密鍵ファイルを開けません: %w", err)
	}
	ids, err := age.ParseIdentities(idf)
	_ = idf.Close()
	if err != nil {
		return errors.New("秘密鍵ファイルを解釈できません")
	}
	in, err := os.Open(inPath) // #nosec G304 -- 運用者が CLI 引数で指定するバックアップ
	if err != nil {
		return fmt.Errorf("バックアップを開けません: %w", err)
	}
	defer in.Close()
	r, err := age.Decrypt(in, ids...)
	if err != nil {
		return fmt.Errorf("復号できません(鍵が違うかファイルが壊れています): %w", err)
	}
	allowed := map[string]bool{}
	for _, n := range archiveFiles {
		allowed[n] = true
	}
	seen := map[string]bool{}
	tr := tar.NewReader(r)
	for {
		h, err := tr.Next()
		if errors.Is(err, io.EOF) {
			break
		}
		if err != nil {
			return fmt.Errorf("復号に失敗(バックアップが壊れているか、形式が違います): %w", err)
		}
		if h.Typeflag != tar.TypeReg || !allowed[h.Name] || seen[h.Name] {
			return fmt.Errorf("バックアップの中身が想定外です(%q)", h.Name)
		}
		seen[h.Name] = true
		mode := os.FileMode(0o600)
		if h.Name == archiveCert {
			mode = 0o644
		}
		if err := writeExtracted(filepath.Join(dest, h.Name), tr, mode); err != nil { // #nosec G305 -- h.Name は allowed の固定名のみ通した後(上の検査)で、パス区切りを含めない
			return err
		}
	}
	if _, err := io.Copy(io.Discard, r); err != nil { // tar の終端以降も読み、認証付き暗号の切り詰め・改ざんをここで検出する
		return fmt.Errorf("復号に失敗: %w", err)
	}
	for _, n := range archiveFiles {
		if !seen[n] {
			return fmt.Errorf("バックアップに %s がありません(古い形式か壊れています)", n)
		}
	}
	return verifyExtracted(dest)
}

func writeExtracted(path string, src io.Reader, mode os.FileMode) error {
	f, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600) // #nosec G304 -- 復元先 dest 配下の固定名(呼び出し側で allowed 検査済み)
	if err != nil {
		return err
	}
	if _, err := io.Copy(f, src); err != nil { // 認証付き暗号なので改ざん・切り詰めはここで失敗する
		_ = f.Close()
		return fmt.Errorf("復号に失敗: %w", err)
	}
	if err := f.Sync(); err != nil {
		_ = f.Close()
		return err
	}
	if err := f.Close(); err != nil {
		return err
	}
	return os.Chmod(path, mode)
}

func verifyExtracted(dir string) error {
	f, err := os.Open(filepath.Join(dir, DBFileName)) // #nosec G304 -- 復元先 dir 配下の固定名
	if err != nil {
		return err
	}
	head := make([]byte, len(sqliteMagic))
	_, rerr := io.ReadFull(f, head)
	_ = f.Close()
	if rerr != nil || !bytes.Equal(head, sqliteMagic) {
		return errors.New("復号結果の DB が SQLite ではありません")
	}
	if _, err := tls.LoadX509KeyPair(filepath.Join(dir, certFile), filepath.Join(dir, keyFile)); err != nil {
		return fmt.Errorf("バックアップの証明書と鍵が使えません: %w", err)
	}
	fi, err := os.Stat(filepath.Join(dir, ServerSecretFile))
	if err != nil {
		return err
	}
	if fi.Size() != ServerSecretLen {
		return fmt.Errorf("バックアップの %s の長さが不正です(%d バイト。期待 %d)", ServerSecretFile, fi.Size(), ServerSecretLen)
	}
	return nil
}

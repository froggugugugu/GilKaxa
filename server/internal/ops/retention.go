package ops

import (
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"time"
)

// バックアップのファイル名: gilkaxa-<UTC の 20060102T150405Z>.tar.age
const (
	backupPrefix     = "gilkaxa-"
	backupSuffix     = ".tar.age"
	backupTimeLayout = "20060102T150405Z"
)

// BackupName は t(UTC)時点のバックアップのファイル名を返す。
func BackupName(t time.Time) string {
	return backupPrefix + t.UTC().Format(backupTimeLayout) + backupSuffix
}

// ParseBackupName はファイル名からバックアップ作成時刻(UTC)を取り出す。形式が違えば ok=false。
func ParseBackupName(name string) (time.Time, bool) {
	if !strings.HasPrefix(name, backupPrefix) || !strings.HasSuffix(name, backupSuffix) {
		return time.Time{}, false
	}
	ts := strings.TrimSuffix(strings.TrimPrefix(name, backupPrefix), backupSuffix)
	t, err := time.Parse(backupTimeLayout, ts)
	if err != nil {
		return time.Time{}, false
	}
	return t, true
}

// RetentionConfig は世代管理の設定。Daily は残す日の数(1 以上)、Weekly は残す週の数(0 で週次なし)。
type RetentionConfig struct {
	Daily  int
	Weekly int
}

// SelectKeep は names(バックアップのファイル名。形式外は無視)のうち残すものを返す。
//   - 日次: UTC の日ごとに最新の 1 件を残し、新しい日から Daily 日分。
//   - 週次: ISO 週ごとに最新の 1 件を残し、新しい週から Weekly 週分(日次と重なれば 1 件)。
//   - 最新の 1 件は設定に関わらず必ず残す(時計の異常や停止で全消去しないため)。
//
// 世代の数え方は「存在するバックアップの時刻」だけで決まり、実時計に依存しない(時計は作成時の名前付けに注入される)。
func SelectKeep(names []string, cfg RetentionConfig) map[string]bool {
	type entry struct {
		name string
		t    time.Time
	}
	var es []entry
	for _, n := range names {
		if t, ok := ParseBackupName(n); ok {
			es = append(es, entry{n, t})
		}
	}
	sort.Slice(es, func(i, j int) bool {
		if !es[i].t.Equal(es[j].t) {
			return es[i].t.After(es[j].t)
		}
		return es[i].name > es[j].name
	})
	keep := map[string]bool{}
	if len(es) == 0 {
		return keep
	}
	keep[es[0].name] = true
	days, weeks := map[string]bool{}, map[string]bool{}
	for _, e := range es { // 新しい順なので、各バケットの最初が最新
		y, w := e.t.ISOWeek()
		dk, wk := e.t.Format("2006-01-02"), fmt.Sprintf("%d-W%02d", y, w)
		if !days[dk] && len(days) < cfg.Daily {
			days[dk] = true
			keep[e.name] = true
		}
		if !weeks[wk] && len(weeks) < cfg.Weekly {
			weeks[wk] = true
			keep[e.name] = true
		}
	}
	return keep
}

// ApplyRetention は dir のバックアップから世代超過のものを削除し、削除したファイル名を返す。
// 形式外のファイルには触れない。
func ApplyRetention(dir string, cfg RetentionConfig) ([]string, error) {
	ents, err := os.ReadDir(dir)
	if err != nil {
		return nil, fmt.Errorf("世代管理: %w", err)
	}
	var names []string
	for _, e := range ents {
		if e.Type().IsRegular() {
			names = append(names, e.Name())
		}
	}
	keep := SelectKeep(names, cfg)
	var removed []string
	for _, n := range names {
		if _, ok := ParseBackupName(n); !ok || keep[n] {
			continue
		}
		if err := os.Remove(filepath.Join(dir, n)); err != nil {
			return removed, fmt.Errorf("世代管理: %w", err)
		}
		removed = append(removed, n)
	}
	sort.Strings(removed)
	return removed, nil
}

// LatestBackup は dir の最新バックアップの作成時刻を返す(無ければ ok=false)。
func LatestBackup(dir string) (t time.Time, ok bool) {
	ents, err := os.ReadDir(dir)
	if err != nil {
		return time.Time{}, false
	}
	for _, e := range ents {
		if bt, k := ParseBackupName(e.Name()); k && bt.After(t) {
			t, ok = bt, true
		}
	}
	return t, ok
}

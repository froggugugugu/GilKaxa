package ops

import (
	"os"
	"path/filepath"
	"testing"
	"time"
)

func nameAt(s string) string {
	t, err := time.Parse(time.RFC3339, s)
	if err != nil {
		panic(err)
	}
	return BackupName(t)
}

func TestParseBackupName(t *testing.T) {
	n := nameAt("2026-03-04T05:06:07Z")
	if n != "gilkaxa-20260304T050607Z.tar.age" {
		t.Fatal(n)
	}
	got, ok := ParseBackupName(n)
	if !ok || !got.Equal(time.Date(2026, 3, 4, 5, 6, 7, 0, time.UTC)) {
		t.Fatalf("%v %v", got, ok)
	}
	for _, bad := range []string{"", "a.txt", "gilkaxa-xx.tar.age", "gilkaxa-20260304T050607Z.db", ".tmp-1"} {
		if _, ok := ParseBackupName(bad); ok {
			t.Errorf("%q は形式外", bad)
		}
	}
}

func TestSelectKeepDailyWeekly(t *testing.T) {
	// 2026-01-01(木)から 40 日間、毎日 1 件
	var names []string
	start := time.Date(2026, 1, 1, 3, 0, 0, 0, time.UTC)
	for i := 0; i < 40; i++ {
		names = append(names, BackupName(start.AddDate(0, 0, i)))
	}
	keep := SelectKeep(names, RetentionConfig{Daily: 7, Weekly: 4})
	// 日次: 最新 7 日(2/9 〜 2/3 → i=33..39)
	for i := 33; i < 40; i++ {
		if !keep[names[i]] {
			t.Errorf("日次 i=%d が残っていない", i)
		}
	}
	// 週次: 最新 ISO 週(i=39 を含む週)から 4 週。各週の最新は日曜(その週の最後の日)
	// 2026-02-09(月)=i=39 の週は最新の 1 件のみ(i=39)。以降 2/8(日)=i=38、2/1(日)=i=31、1/25(日)=i=24
	for _, i := range []int{39, 38, 31, 24} {
		if !keep[names[i]] {
			t.Errorf("週次 i=%d が残っていない", i)
		}
	}
	// 日次 7(33..39)+ 週次で追加される 31, 24 のみ(38 は日次と重複)
	if len(keep) != 9 {
		t.Errorf("残る件数 = %d, want 9: %v", len(keep), keep)
	}
}

func TestSelectKeepAlwaysKeepsNewestAndMultiplePerDay(t *testing.T) {
	names := []string{nameAt("2026-05-01T01:00:00Z"), nameAt("2026-05-01T23:00:00Z"), nameAt("2026-04-30T23:00:00Z"), "other.txt"}
	keep := SelectKeep(names, RetentionConfig{Daily: 1, Weekly: 0})
	if len(keep) != 1 || !keep[names[1]] {
		t.Fatalf("同じ日は最新だけ: %v", keep)
	}
	if k := SelectKeep(nil, RetentionConfig{Daily: 1}); len(k) != 0 {
		t.Fatal("空")
	}
}

func TestApplyRetentionLeavesForeignFiles(t *testing.T) {
	dir := t.TempDir()
	foreign := filepath.Join(dir, "notes.txt")
	for _, n := range []string{nameAt("2026-05-01T00:00:00Z"), nameAt("2026-05-02T00:00:00Z"), "notes.txt"} {
		if err := os.WriteFile(filepath.Join(dir, n), []byte("x"), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	removed, err := ApplyRetention(dir, RetentionConfig{Daily: 1})
	if err != nil {
		t.Fatal(err)
	}
	if len(removed) != 1 || removed[0] != nameAt("2026-05-01T00:00:00Z") {
		t.Fatalf("removed = %v", removed)
	}
	if _, err := os.Stat(foreign); err != nil {
		t.Fatal("形式外のファイルが消えた")
	}
}

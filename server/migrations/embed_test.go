package migrations

import "testing"

func TestFSContainsInitMigration(t *testing.T) {
	b, err := FS.ReadFile("0001_init.sql")
	if err != nil {
		t.Fatalf("0001_init.sql を埋め込めていない: %v", err)
	}
	if len(b) == 0 {
		t.Fatal("0001_init.sql が空")
	}
}

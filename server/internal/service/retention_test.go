package service

import (
	"encoding/json"
	"os"
	"testing"

	"gilkaxa/server/internal/store"
)

// protocol/vectors/item_retention.json の server_reseal: 封じ直しの版に持たせる元の更新者・更新日時。
func TestItemRetentionVectorsResealOrigin(t *testing.T) {
	raw, err := os.ReadFile("../../../protocol/vectors/item_retention.json")
	if err != nil {
		t.Fatal(err)
	}
	var doc struct {
		Vectors []struct {
			ID    string `json:"id"`
			Mode  string `json:"mode"`
			Input struct {
				Head struct {
					AuthorMember string  `json:"author_member"`
					CreatedAt    int64   `json:"created_at"`
					Resealed     bool    `json:"resealed"`
					OrigAuthor   *string `json:"original_author_member"`
					OrigAt       *int64  `json:"original_created_at"`
				} `json:"head"`
			} `json:"input"`
			Expected struct {
				OrigAuthor string `json:"original_author_member"`
				OrigAt     int64  `json:"original_created_at"`
			} `json:"expected"`
		} `json:"vectors"`
	}
	if err := json.Unmarshal(raw, &doc); err != nil {
		t.Fatal(err)
	}
	ran := 0
	for _, v := range doc.Vectors {
		if v.Mode != "server_reseal" {
			continue
		}
		ran++
		h := v.Input.Head
		author, at := resealOrigin(store.ItemVersion{AuthorMember: h.AuthorMember, CreatedAt: h.CreatedAt, Resealed: h.Resealed,
			OrigAuthorMember: h.OrigAuthor, OrigCreatedAt: h.OrigAt})
		if author == nil || at == nil || *author != v.Expected.OrigAuthor || *at != v.Expected.OrigAt {
			t.Errorf("%s: 元の値 = %v %v、期待は %s %d", v.ID, author, at, v.Expected.OrigAuthor, v.Expected.OrigAt)
		}
	}
	if ran < 3 {
		t.Fatalf("server_reseal のベクタが %d 件しか無い", ran)
	}
}

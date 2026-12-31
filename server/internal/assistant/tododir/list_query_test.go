package tododir

import (
	"testing"
	"time"
)

func TestAttentionListQuery(t *testing.T) {
	for _, raw := range []string{`{}`, `{"depth":"quick"}`, `{"view":"digest","depth":"deep"}`, `{"view":"decisions","limit":1}`} {
		if _, err := ParseListQuery([]byte(raw), "", time.Time{}, time.UTC, nil); err != nil {
			t.Errorf("%s: %v", raw, err)
		}
	}
	for _, raw := range []string{`{"depth":"other"}`, `{"view":"invalid"}`, `{"view":"digest","project":"sample"}`} {
		if _, err := ParseListQuery([]byte(raw), "", time.Time{}, time.UTC, nil); err == nil {
			t.Errorf("accepted %s", raw)
		}
	}
}

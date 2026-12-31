package main

import (
	"os"
	"testing"

	"github.com/nwverse/persona-extensions/extensions/enkeep-memory/internal/entry"
	"github.com/nwverse/persona-extensions/extensions/enkeep-memory/internal/store"
)

func TestScopeSaveReloadProbe(t *testing.T) {
	dir := os.Getenv("SCOPE_SNAPSHOT_DIR")
	if dir == "" {
		t.Skip("diagnostic snapshot save probe")
	}
	st, err := store.OpenWithOptions(dir, serveStoreOpenOptions())
	if err != nil {
		t.Fatal(err)
	}
	st.ForEachEntryEvidence(func(*entry.Entry, []entry.Evidence) {})
	if err := st.Save(); err != nil {
		t.Fatal(err)
	}
}

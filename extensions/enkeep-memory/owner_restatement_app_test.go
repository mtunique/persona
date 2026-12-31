package main

import (
	"context"
	"encoding/json"
	"strings"
	"testing"
	"time"

	"github.com/nwverse/persona-extensions/extensions/enkeep-memory/internal/entry"
	"github.com/nwverse/persona-extensions/extensions/enkeep-memory/internal/store"
)

func rootOwnerEvidence(day string, n int, quote string) entry.Evidence {
	return entry.Evidence{
		Source: entry.SrcAssistant, Ref: "chats/persona-main", Day: day, N: n,
		Who: entry.WhoSelf, Role: "user", SessionClass: entry.SessionDirectHuman, Quote: quote,
	}
}

func rootObserveOwner(t *testing.T, a *app, text, day string, n int, quote string) string {
	t.Helper()
	in := &entry.Entry{
		Facet: entry.Interaction, Grain: entry.Action, Text: text, Status: entry.Candidate,
		Evidence: []entry.Evidence{rootOwnerEvidence(day, n, quote)},
	}
	a.c.St.Lock()
	defer a.c.St.Unlock()
	return a.c.Observe(in, "test-run")
}

func TestOwnerRestatementListAndRecallThenRemarkBlocksAgain(t *testing.T) {
	a, _ := newDispositionApp(t, nil)
	a.c.Loc = time.UTC
	a.c.Now = func() time.Time { return time.Date(2026, 12, 29, 10, 0, 0, 0, time.UTC) }
	text := "Keep deployment notes concise and factual"
	oldID := rootObserveOwner(t, a, text, "2026-12-28", 1, text)
	if oldID == "" {
		t.Fatal("initial observation rejected")
	}
	if _, err := a.c.MarkWrongLiveDelta([]string{oldID}, "user", "synthetic wrong mark"); err != nil {
		t.Fatal(err)
	}
	if ok, err := a.c.TryDrainLiveDelta(); err != nil || !ok {
		t.Fatalf("drain old mark ok=%v err=%v", ok, err)
	}

	newID := rootObserveOwner(t, a, text, "2026-12-30", 2, text+" latest wording")
	if newID == "" || newID == oldID {
		t.Fatalf("restatement ID=%q old=%q", newID, oldID)
	}
	a.c.St.Lock()
	a.c.Publish()
	a.c.St.Unlock()

	raw, _ := json.Marshal(correctionListArgs{State: "pending", Limit: 50})
	listText, err := a.callTool(context.Background(), "enkeep_correction_list", raw)
	if err != nil {
		t.Fatal(err)
	}
	var list struct {
		Items []struct {
			CorrectionID string `json:"correction_id"`
		} `json:"items"`
	}
	if err := json.Unmarshal([]byte(listText), &list); err != nil {
		t.Fatal(err)
	}
	found := false
	for _, item := range list.Items {
		if item.CorrectionID == newID {
			found = true
		}
		if item.CorrectionID == oldID {
			t.Fatalf("retired old ID %s appeared in pending list", oldID)
		}
	}
	if !found {
		t.Fatalf("new restatement missing from pending list: %s", listText)
	}

	st := a.dispositionSnapshot()
	if entryTombstoned(st, st.Entries[newID], excludedContactSet{}, a.sharedRejectedLineages()) {
		t.Fatal("recall/read path blocked the released restatement")
	}
	if !store.IsCurrentLineageBlocked(st.Entries[oldID], oldID, st.WrongLineages) {
		t.Fatal("old entry was not blocked by wrong lineage")
	}

	a.c.Now = func() time.Time { return time.Date(2026, 12, 30, 11, 0, 0, 0, time.UTC) }
	if _, err := a.c.MarkWrongLiveDelta([]string{newID}, "user", "new synthetic wrong mark"); err != nil {
		t.Fatal(err)
	}
	pendingBeforeDrain := a.dispositionSnapshot()
	if !store.IsCurrentLineageBlocked(pendingBeforeDrain.Entries[newID], newID, pendingBeforeDrain.WrongLineages) {
		t.Fatal("undrained remark did not block the new entry")
	}
	if entryTombstoned(pendingBeforeDrain, pendingBeforeDrain.Entries[newID], excludedContactSet{}, pendingBeforeDrain.WrongLineages) == false {
		t.Fatal("recall did not block undrained remark")
	}
	listText, err = a.callTool(context.Background(), "enkeep_correction_list", raw)
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(listText, newID) {
		t.Fatalf("pending list still contains remarked ID before drain: %s", listText)
	}

	if ok, err := a.c.TryDrainLiveDelta(); err != nil || !ok {
		t.Fatalf("drain new mark ok=%v err=%v", ok, err)
	}
	st = a.dispositionSnapshot()
	if !store.IsCurrentLineageBlocked(st.Entries[newID], newID, st.WrongLineages) {
		t.Fatal("drained remark did not block the new entry")
	}
}

func TestOwnerRestatementSharedLedgerTombstoneSameDayAndNextDay(t *testing.T) {
	for _, day := range []string{"2026-12-29", "2026-12-30"} {
		t.Run(day, func(t *testing.T) {
			a, _ := newDispositionApp(t, nil)
			a.c.Loc = time.UTC
			a.c.Now = func() time.Time { return time.Date(2026, 12, 29, 10, 0, 0, 0, time.UTC) }
			text := "Shared ledger tombstone must not block a restatement"
			oldID := rootObserveOwner(t, a, text, "2026-12-28", 1, text)
			if _, err := a.c.MarkWrongLiveDelta([]string{oldID}, "user", "wrong"); err != nil {
				t.Fatal(err)
			}
			if ok, err := a.c.TryDrainLiveDelta(); err != nil || !ok {
				t.Fatalf("drain ok=%v err=%v", ok, err)
			}
			newID := rootObserveOwner(t, a, text, day, 2, text+" restated")
			if newID == "" {
				t.Fatal("restatement blocked")
			}
			a.c.St.Lock()
			a.c.Publish()
			a.c.St.Unlock()
			st := a.dispositionSnapshot()
			if entryTombstoned(st, st.Entries[newID], excludedContactSet{}, a.sharedRejectedLineages()) {
				t.Fatalf("shared ledger tombstone blocked %s on %s", newID, day)
			}
		})
	}
}

func TestOwnerRestatementLaterLedgerRejectionBlocksEntry(t *testing.T) {
	a, _ := newDispositionApp(t, nil)
	a.c.Loc = time.UTC
	a.c.Now = func() time.Time { return time.Date(2026, 12, 29, 10, 0, 0, 0, time.UTC) }
	text := "Later ledger rejection blocks the restatement"
	oldID := rootObserveOwner(t, a, text, "2026-12-28", 1, text)
	if _, err := a.c.MarkWrongLiveDelta([]string{oldID}, "user", "wrong"); err != nil {
		t.Fatal(err)
	}
	if ok, err := a.c.TryDrainLiveDelta(); err != nil || !ok {
		t.Fatal(err)
	}
	newID := rootObserveOwner(t, a, text, "2026-12-30", 2, text+" restated")
	a.syncLedgerRejection("lr-later", nil, text, "user", "2026-12-31", "later", "op")
	a.openLedger(a.c.St.Dir)
	ledgerTS := a.ledgerSnapshot().RejectedLineages
	if len(ledgerTS) == 0 {
		t.Fatal("ledger rejection was not persisted")
	}
	st := a.c.St.S
	e := st.Entries[newID]
	if e == nil {
		t.Fatal("new entry missing from primary state")
	}
	shared := a.sharedRejectedLineages()
	t.Logf("ledger=%d shared=%d text=%q wrong=%d", len(ledgerTS), len(shared), ledgerTS[len(ledgerTS)-1].TextFingerprint, len(st.WrongLineages))
	if !entryTombstoned(st, e, excludedContactSet{}, shared) {
		t.Fatal("later ledger rejection did not block restatement")
	}
}

package memsrc

import (
	"testing"

	"github.com/nwverse/persona-extensions/extensions/enkeep-memory/internal/entry"
	"github.com/nwverse/persona-extensions/extensions/enkeep-memory/internal/store"
)

func TestExpiredPendingMarkerDoesNotTurnFreshOrdinaryQuoteIntoCorrectionBonus(t *testing.T) {
	e := &entry.Entry{
		ID: "calm-expired", Facet: entry.Interaction, Grain: entry.Action, Type: "rule",
		Text: "End after the result", Status: entry.Candidate, Origin: entry.Behavior,
		Flags: []string{"fast_hot:2026-12-01", "durable"},
		Evidence: []entry.Evidence{{
			Source: entry.SrcChat, Ref: "chats/calm", Day: "2026-12-29",
			Who: entry.WhoSelf, Role: "user", Authority: entry.AuthDirectSelfStatement,
			Quote: "End after the result",
		}},
	}
	st := &store.State{Entries: map[string]*entry.Entry{e.ID: e}}
	if bonus, ok := recentExplicitCorrectionRecallResolved(st, e, "2026-12-30", true); ok || bonus != 0 {
		t.Fatalf("expired marker plus ordinary quote earned correction bonus: bonus=%d ok=%t", bonus, ok)
	}
}

func TestSupervisorRepeatRecordRestoresFreshRecallBonusAfterDisposition(t *testing.T) {
	e := &entry.Entry{
		ID: "repeat-decided", Facet: entry.Interaction, Grain: entry.Action, Type: "rule",
		Text: "End after the result", Status: entry.Candidate, Origin: entry.Behavior,
		Last: "2026-12-29",
		Evidence: []entry.Evidence{{
			Source: entry.SrcChat, Ref: "chats/repeat-decided", Day: "2026-12-29",
			Who: entry.WhoSelf, Role: "user", Authority: entry.AuthDirectSelfStatement,
			Quote: "End after the result",
		}},
		Verdicts: []entry.Verdict{{Disposition: &entry.DispositionRecord{Repeat: true, PendingDay: "2026-12-29"}}},
	}
	st := &store.State{Entries: map[string]*entry.Entry{e.ID: e}}
	if bonus, ok := recentExplicitCorrectionRecallResolved(st, e, "2026-12-30", true); !ok || bonus == 0 {
		t.Fatalf("marked decided entry recall bonus=%d ok=%t", bonus, ok)
	}
	r := entry.ResidentLedgerItem{ID: "rule-repeat", Text: "End after the result", CoveredIDs: []string{e.ID}}
	if bonus, ok := recentLedgerCorrectionRecallBonus(st, r, "2026-12-30", true); !ok || bonus == 0 {
		t.Fatalf("marked ledger recall bonus=%d ok=%t", bonus, ok)
	}
	e.Verdicts[0].Disposition.Repeat = false
	if _, ok := recentExplicitCorrectionRecallResolved(st, e, "2026-12-30", true); ok {
		t.Fatal("unmarked decided entry unexpectedly earned correction recall")
	}
	e.Evidence[0].Authority = entry.AuthDirectSelfCorrection
	if bonus, ok := recentExplicitCorrectionRecallResolved(st, e, "2026-12-30", true); !ok || bonus == 0 {
		t.Fatalf("previously recognized direct correction lost recall after disposition: bonus=%d ok=%t", bonus, ok)
	}
	e.Verdicts[0].Disposition.Action = "discard"
	if _, ok := recentExplicitCorrectionRecallResolved(st, e, "2026-12-30", true); ok {
		t.Fatal("discarded direct correction earned recall")
	}
}

func TestFreshDurableCalmRequirementGetsNoCorrectionBonusButRealOneDoes(t *testing.T) {
	mk := func(id, typ string) *entry.Entry {
		return &entry.Entry{
			ID: id, Facet: entry.Interaction, Grain: entry.Action, Type: typ,
			Text: "Synthetic " + id, Status: entry.Candidate, Origin: entry.Behavior,
			Flags: []string{"fast_hot:2026-12-29", "durable"},
			Evidence: []entry.Evidence{{
				Source: entry.SrcChat, Ref: "chats/" + id, Day: "2026-12-29",
				Who: entry.WhoSelf, Role: "user", Authority: entry.AuthDirectSelfStatement,
				Quote: "End after the result",
			}},
		}
	}
	for _, tc := range []struct {
		id, typ string
		want    bool
	}{{"calm-fresh", "rule", false}, {"real-fresh", "correction", true}} {
		e := mk(tc.id, tc.typ)
		st := &store.State{Entries: map[string]*entry.Entry{e.ID: e}}
		bonus, ok := recentExplicitCorrectionRecallResolved(st, e, "2026-12-30", true)
		if got := ok && bonus > 0; got != tc.want {
			t.Fatalf("%s: bonus=%d ok=%t, want counted=%t", tc.id, bonus, ok, tc.want)
		}
	}
}

package main

import (
	"strings"
	"testing"

	"github.com/nwverse/persona-extensions/extensions/enkeep-memory/internal/entry"
	"github.com/nwverse/persona-extensions/extensions/enkeep-memory/internal/ledger"
	"github.com/nwverse/persona-extensions/extensions/enkeep-memory/internal/overview"
	"github.com/nwverse/persona-extensions/extensions/enkeep-memory/internal/store"
)

func repeatToolEntry(id, day string) *entry.Entry {
	e := dispEntry(id, day)
	e.Type = "rule"
	e.Evidence = []entry.Evidence{{
		Source: entry.SrcAsk, Ref: "asks/synthetic-repeat", Day: day,
		Who: entry.WhoSelf, Role: "user", Authority: entry.AuthDirectSelfStatement,
		SessionClass: entry.SessionDirectHuman, Quote: "Synthetic calm requirement",
	}}
	return e
}

func repeatRouteDecision(id string, repeat bool) dispositionDecision {
	return dispositionDecision{Action: "route", CorrectionIDs: []string{id}, Repeat: repeat,
		Destination: "space", Target: "synthetic-space", Landed: "registered synthetic destination"}
}

func TestRepeatDecisionRequiresOwnerQuoteAndRejectsDiscard(t *testing.T) {
	t.Run("missing quote on occurrence day", func(t *testing.T) {
		e := repeatToolEntry("entry-repeat-no-quote", "2026-12-28")
		e.Evidence[0].Day = "2026-12-27"
		a, st := newDispositionApp(t, map[string]*entry.Entry{e.ID: e})
		_, err := callDecide(a, repeatRouteDecision(e.ID, true))
		if err == nil || !strings.Contains(err.Error(), "verified owner quote") {
			t.Fatalf("repeat without same-day owner quote error=%v", err)
		}
		if st.S.Entries[e.ID].LatestDisposition() != nil {
			t.Fatal("rejected repeat wrote a disposition")
		}
	})
	t.Run("discard", func(t *testing.T) {
		e := repeatToolEntry("entry-repeat-discard", "2026-12-28")
		a, st := newDispositionApp(t, map[string]*entry.Entry{e.ID: e})
		_, err := callDecide(a, dispositionDecision{Action: "discard", CorrectionIDs: []string{e.ID}, Repeat: true, Reason: "synthetic"})
		if err == nil || !strings.Contains(err.Error(), "discard cannot be marked repeat") {
			t.Fatalf("discard repeat error=%v", err)
		}
		if st.S.Entries[e.ID].LatestDisposition() != nil {
			t.Fatal("rejected discard wrote a disposition")
		}
	})
}

func TestUnmarkedCalmMergeDoesNotBecomeRepeat(t *testing.T) {
	e := repeatToolEntry("entry-calm-merge", "2026-12-28")
	keep := dispRule("rule-keep-calm", ledger.StatusActive)
	drop := dispRule("rule-drop-calm", ledger.StatusActive)
	e.LedgerRef = drop.ID
	a, st := newDispositionApp(t, map[string]*entry.Entry{e.ID: e}, keep, drop)
	out, err := callDecide(a, dispositionDecision{Action: "merge", KeepID: keep.ID, DropIDs: []string{drop.ID},
		CorrectionIDs: []string{e.ID}, ExpectedRevisions: map[string]uint64{keep.ID: keep.Revision, drop.ID: drop.Revision}})
	if err != nil {
		t.Fatal(err)
	}
	_ = out
	decided := st.S.Entries[e.ID]
	if entry.SupervisorRepeatDay(decided, "") != "" || st.S.EntryIsCorrectionForCount(decided) {
		t.Fatal("unmarked merge became a repeat correction")
	}
	if got := a.ledgerSnapshot().Rules[keep.ID].ViolationCount; got != 0 {
		t.Fatalf("unmarked merge added %d violations", got)
	}
}

func TestDirectCorrectionSurvivesUnmarkedMergeAndDiscard(t *testing.T) {
	day := "2026-12-28"
	e := repeatToolEntry("entry-direct-preserved", day)
	e.Evidence[0].Authority = entry.AuthDirectSelfCorrection
	keep := dispRule("rule-keep-direct", ledger.StatusActive)
	drop := dispRule("rule-drop-direct", ledger.StatusActive)
	e.LedgerRef = drop.ID
	a, st := newDispositionApp(t, map[string]*entry.Entry{e.ID: e}, keep, drop)
	weekly := func() bool {
		for _, stat := range overview.ContractViolations(st.S, nil, "2026-12-01", "2026-12-31", 0) {
			if stat.ID == e.ID && stat.Recurrences > 0 {
				return true
			}
		}
		return false
	}
	routeEvents := func() int {
		events, _, _ := ledger.ViolationRouteV07(st.S, []string{e.ID}, "2026-12-29")
		return len(events)
	}
	if !weekly() || routeEvents() != 1 {
		t.Fatalf("baseline direct correction weekly=%v route=%d", weekly(), routeEvents())
	}
	out, err := callDecide(a, dispositionDecision{Action: "merge", KeepID: keep.ID, DropIDs: []string{drop.ID},
		CorrectionIDs: []string{e.ID}, ExpectedRevisions: map[string]uint64{keep.ID: keep.Revision, drop.ID: drop.Revision}})
	if err != nil {
		t.Fatal(err)
	}
	if !weekly() || routeEvents() != 1 || !st.S.EntryIsCorrectionForCount(st.S.Entries[e.ID]) {
		t.Fatalf("unmarked merge lost direct correction: weekly=%v route=%d", weekly(), routeEvents())
	}
	if err := callUndo(a, out["op_id"].(string)); err != nil {
		t.Fatal(err)
	}
	if !weekly() || routeEvents() != 1 || !st.S.EntryIsCorrectionForCount(st.S.Entries[e.ID]) {
		t.Fatalf("undo did not restore direct correction: weekly=%v route=%d", weekly(), routeEvents())
	}

	discard := repeatToolEntry("entry-direct-discard", day)
	discard.Evidence[0].Authority = entry.AuthDirectSelfCorrection
	a2, st2 := newDispositionApp(t, map[string]*entry.Entry{discard.ID: discard})
	if _, err := callDecide(a2, dispositionDecision{Action: "discard", CorrectionIDs: []string{discard.ID}, Reason: "not a requirement"}); err != nil {
		t.Fatal(err)
	}
	if st2.S.EntryIsCorrectionForCount(st2.S.Entries[discard.ID]) {
		t.Fatal("discarded direct correction still counted")
	}
}

func TestAbsentMemberSummaryStaysAbsentAcrossRepeatMarkAndUndo(t *testing.T) {
	day := "2026-12-28"
	e := repeatToolEntry("entry-repeat-no-summary", day)
	root := &entry.Entry{ID: "entry-repeat-no-summary-class", Facet: entry.Interaction, Grain: entry.Class, Members: []string{e.ID}}
	a, st := newDispositionApp(t, map[string]*entry.Entry{e.ID: e, root.ID: root})
	weekly := func() bool {
		for _, stat := range overview.ContractViolations(st.S, nil, "2026-12-01", "2026-12-31", 0) {
			if stat.ID == e.ID && stat.Recurrences > 0 {
				return true
			}
		}
		return false
	}
	routeEvents := func() int {
		events, _, _ := ledger.ViolationRouteV07(st.S, []string{e.ID}, "2026-12-29")
		return len(events)
	}
	if weekly() || routeEvents() != 0 || st.S.HasMemberSummary(st.S.Entries[root.ID]) {
		t.Fatal("unexpected baseline")
	}
	out, err := callDecide(a, repeatRouteDecision(e.ID, true))
	if err != nil {
		t.Fatal(err)
	}
	if !weekly() || routeEvents() != 1 || !st.S.EntryIsCorrectionForCount(st.S.Entries[e.ID]) {
		t.Fatalf("mark not counted: weekly=%v route=%d", weekly(), routeEvents())
	}
	if st.S.HasMemberSummary(st.S.Entries[root.ID]) {
		t.Fatal("repeat mark created a member summary that was absent before")
	}
	if err := callUndo(a, out["op_id"].(string)); err != nil {
		t.Fatal(err)
	}
	if weekly() || routeEvents() != 0 || st.S.EntryIsCorrectionForCount(st.S.Entries[e.ID]) || st.S.HasMemberSummary(st.S.Entries[root.ID]) {
		t.Fatal("undo did not restore the no-summary baseline")
	}
}

func TestRepeatRouteCountsInWeeklyViolationRouteAndMemberSummaryThenUndo(t *testing.T) {
	day := "2026-12-28"
	e := repeatToolEntry("entry-repeat-count", day)
	root := &entry.Entry{ID: "entry-repeat-class", Facet: entry.Interaction, Grain: entry.Class, Members: []string{e.ID}, MemberSummary: &entry.MemberSummary{}}
	a, st := newDispositionApp(t, map[string]*entry.Entry{e.ID: e, root.ID: root})

	weekly := func() bool {
		for _, stat := range overview.ContractViolations(st.S, nil, "2026-12-01", "2026-12-31", 0) {
			if stat.ID == e.ID && stat.Recurrences > 0 {
				return true
			}
		}
		return false
	}
	routeEvents := func() int {
		events, _, _ := ledger.ViolationRouteV07(st.S, []string{e.ID}, "2026-12-29")
		return len(events)
	}
	corrRefs := func() int {
		ms := st.S.MemberSummaryOf(st.S.Entries[root.ID])
		if ms == nil || ms.Overview == nil {
			return 0
		}
		return len(ms.Overview.CorrRefs)
	}
	if weekly() || routeEvents() != 0 || corrRefs() != 0 {
		t.Fatalf("baseline weekly=%v route=%d refs=%d", weekly(), routeEvents(), corrRefs())
	}

	out, err := callDecide(a, repeatRouteDecision(e.ID, true))
	if err != nil {
		t.Fatal(err)
	}
	decided := st.S.Entries[e.ID]
	if d := decided.LatestDisposition(); d == nil || !d.Repeat || d.PendingDay != day {
		t.Fatalf("disposition=%+v", d)
	}
	if !st.S.EntryCorrectionForDay(decided, day) || st.S.EntryCorrectionForDay(decided, "2026-12-27") {
		t.Fatal("repeat must count only its own day")
	}
	if !weekly() || routeEvents() != 1 || corrRefs() != 0 {
		t.Fatalf("after mark weekly=%v route=%d cold-refs=%d (hot leaf stays out of cold summary)", weekly(), routeEvents(), corrRefs())
	}

	reopened, err := store.Open(st.Dir)
	if err != nil {
		t.Fatal(err)
	}
	if got := entry.SupervisorRepeatDay(reopened.S.Entries[e.ID], day); got == "" {
		t.Fatalf("repeat mark absent after reopen: %q", got)
	}
	if err := reopened.Close(); err != nil {
		t.Fatal(err)
	}

	if err := callUndo(a, out["op_id"].(string)); err != nil {
		t.Fatal(err)
	}
	if weekly() || routeEvents() != 0 || corrRefs() != 0 {
		t.Fatalf("after undo weekly=%v route=%d refs=%d", weekly(), routeEvents(), corrRefs())
	}
	if got := entry.FastHotDay(st.S.Entries[e.ID]); got != day {
		t.Fatalf("fast_hot restored=%q want %q", got, day)
	}
}

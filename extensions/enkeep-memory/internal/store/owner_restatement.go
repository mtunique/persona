package store

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"github.com/nwverse/persona-extensions/extensions/enkeep-memory/internal/entry"
	"github.com/nwverse/persona-extensions/extensions/enkeep-memory/internal/norm"
	"slices"
	"strings"
	"time"
)

type OwnerRestatementDecision struct {
	Blocked  bool
	NewID    string
	Evidence []entry.Evidence
}

func LineageStableKey(ts entry.LineageTombstone) string {
	if len(ts.EvidenceIDs) > 0 {
		return ts.EvidenceIDs[0]
	}
	if strings.TrimSpace(ts.LedgerRef) != "" {
		return ts.LedgerRef
	}
	return ts.TextFingerprint
}
func RestatementID(oldID, markedAt, level string) string {
	oldID = stripDeltaIDPrefix(oldID)
	prefix := "l"
	if oldID != "" {
		prefix = oldID[:1]
	}
	sum := sha256.Sum256([]byte(oldID + "\x00" + strings.TrimSpace(markedAt) + "\x00" + level))
	return prefix + "-" + hex.EncodeToString(sum[:5])
}
func tombstoneAt(ts entry.LineageTombstone, loc *time.Location) (time.Time, string, bool) {
	value := strings.TrimSpace(ts.MarkedAt)
	if day, err := time.Parse("2006-01-02", value); err == nil {
		return time.Date(day.Year(), day.Month(), day.Day(), 23, 59, 59, 0, time.UTC), value, true
	}
	marked, err := time.Parse(time.RFC3339, value)
	if err != nil {
		return time.Time{}, "", false
	}
	if loc == nil {
		loc = time.Local
	}
	return marked, marked.In(loc).Format("2006-01-02"), true
}
func latestTombstone(matches []entry.LineageTombstone, loc *time.Location) (entry.LineageTombstone, bool) {
	if len(matches) == 0 {
		return entry.LineageTombstone{}, false
	}
	latest := slices.MaxFunc(matches, func(a, b entry.LineageTombstone) int {
		atA, _, _ := tombstoneAt(a, loc)
		atB, _, _ := tombstoneAt(b, loc)
		if c := atA.Compare(atB); c != 0 {
			return c
		}
		return strings.Compare(strings.Join([]string{a.LedgerRef, strings.Join(a.EvidenceIDs, ","), a.TextFingerprint, a.NearScope}, "\x00"),
			strings.Join([]string{b.LedgerRef, strings.Join(b.EvidenceIDs, ","), b.TextFingerprint, b.NearScope}, "\x00"))
	})
	latestAt, _, _ := tombstoneAt(latest, loc)
	var ids []string
	for _, ts := range matches {
		if at, _, ok := tombstoneAt(ts, loc); ok && at.Equal(latestAt) {
			ids = append(ids, ts.EvidenceIDs...)
		}
	}
	latest.EvidenceIDs = entry.NormalizeLineageIDs(ids)
	return latest, true
}
func evidenceLocationKey(ev entry.Evidence) string {
	return strings.Join([]string{ev.Source, ev.Ref, ev.Day, fmt.Sprint(ev.N), fmt.Sprint(ev.Seq)}, "\x00")
}
func IsReleasedRestatement(e *entry.Entry, id string, tombstones []entry.LineageTombstone) bool {
	matches := matchingTombstones(e, id, tombstones)
	latest, _ := latestTombstone(matches, nil)
	if len(latest.EvidenceIDs) == 0 {
		return false
	}
	return id == RestatementID(LineageStableKey(latest), latest.MarkedAt, string(e.Grain))
}
func IsCurrentLineageBlocked(e *entry.Entry, id string, tombstones []entry.LineageTombstone) bool {
	return len(matchingTombstones(e, id, tombstones)) > 0 && !IsReleasedRestatement(e, id, tombstones)
}
func TombstoneDay(ts entry.LineageTombstone, loc *time.Location) string {
	_, day, ok := tombstoneAt(ts, loc)
	if !ok {
		return ""
	}
	return day
}
func LatestMatchingTombstoneDay(e *entry.Entry, id string, tombstones []entry.LineageTombstone, loc *time.Location) string {
	latest, ok := latestTombstone(matchingTombstones(e, id, tombstones), loc)
	if !ok {
		return ""
	}
	return TombstoneDay(latest, loc)
}
func RestatementSuccessor(e *entry.Entry, removed []entry.LineageTombstone, entries map[string]*entry.Entry) string {
	for _, ts := range matchingTombstones(e, e.ID, removed) {
		want := RestatementID(LineageStableKey(ts), ts.MarkedAt, string(e.Grain))
		if r := entries[want]; r != nil && r.Live() {
			return want
		}
	}
	return ""
}
func evidenceQuoteKey(ev entry.Evidence, quote string) string {
	return strings.Join([]string{ev.Ref, ev.Day, norm.Q(quote)}, "\x00")
}
func (s *State) lineageEvidenceKeys(ts entry.LineageTombstone) (map[string]struct{}, error) {
	keys := make(map[string]struct{})
	for _, id := range ts.EvidenceIDs {
		e := s.Entries[id]
		if e == nil {
			e = s.ColdEntryByID(id)
		}
		if e == nil {
			return nil, fmt.Errorf("entry missing %s", id)
		}
		evidences, err := s.EntryEvidenceStrict(e)
		if err != nil {
			return nil, err
		}
		for _, ev := range evidences {
			keys[evidenceLocationKey(ev)] = struct{}{}
			if q := s.QuoteOf(ev); q != "" {
				keys[evidenceQuoteKey(ev, q)] = struct{}{}
			}
		}
	}
	return keys, nil
}
func CheckOwnerRestatement(s *State, e *entry.Entry, id string, tombstones []entry.LineageTombstone, loc *time.Location) OwnerRestatementDecision {
	d := OwnerRestatementDecision{}
	matches := matchingTombstones(e, id, tombstones)
	if len(matches) == 0 {
		return d
	}
	latest, _ := latestTombstone(matches, loc)
	_, day, ok := tombstoneAt(latest, loc)
	if !ok {
		d.Blocked = true
		return d
	}
	var keys map[string]struct{}
	var loadErr error
	for _, ev := range e.Evidence {
		parsed, err := time.Parse("2006-01-02", strings.TrimSpace(ev.Day))
		if err != nil || strings.TrimSpace(ev.Ref) == "" {
			continue
		}
		q := s.QuoteOf(ev)
		if q == "" || entry.IsRelayedOrNonDirectQuote(q) || !entry.IsVerifiedOwnerEvidenceResolved(ev, s.QuoteHint(ev.Ref), q, true) {
			continue
		}
		evDay := parsed.Format("2006-01-02")
		if evDay > day {
			d.Evidence = append(d.Evidence, ev)
			continue
		}
		if evDay != day {
			continue
		}
		if keys == nil && loadErr == nil {
			keys, loadErr = s.lineageEvidenceKeys(latest)
			if loadErr != nil {
				log.Printf("enkeep-memory: wrong lineage evidence unavailable: %v", loadErr)
			}
		}
		if loadErr != nil {
			continue
		}
		if _, old := keys[evidenceLocationKey(ev)]; old {
			continue
		}
		if _, old := keys[evidenceQuoteKey(ev, q)]; old {
			continue
		}
		d.Evidence = append(d.Evidence, ev)
	}
	if len(d.Evidence) == 0 {
		d.Blocked = true
		return d
	}
	d.NewID = RestatementID(LineageStableKey(latest), latest.MarkedAt, string(e.Grain))
	return d
}

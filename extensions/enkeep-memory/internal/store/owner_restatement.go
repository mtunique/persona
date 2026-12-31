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
	Reason   string
	NewID    string
	Evidence []entry.Evidence
}

func RestatementID(oldID, markedAt, level string) string {
	oldID = stripDeltaIDPrefix(oldID)
	sum := sha256.Sum256([]byte(oldID + "\x00" + strings.TrimSpace(markedAt) + "\x00" + level))
	return oldID[:1] + "-" + hex.EncodeToString(sum[:5])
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
func tombstoneTime(ts entry.LineageTombstone, loc *time.Location) time.Time {
	t, _, _ := tombstoneAt(ts, loc)
	return t
}
func latestTombstone(matches []entry.LineageTombstone, loc *time.Location) (entry.LineageTombstone, bool) {
	if len(matches) == 0 {
		return entry.LineageTombstone{}, false
	}
	latest := slices.MaxFunc(matches, func(a, b entry.LineageTombstone) int {
		return tombstoneTime(a, loc).Compare(tombstoneTime(b, loc))
	})
	return latest, true
}
func evidenceLocationKey(ev entry.Evidence) string {
	return strings.Join([]string{ev.Source, ev.Ref, ev.Day, fmt.Sprint(ev.N), fmt.Sprint(ev.Seq)}, "\x00")
}
func IsReleasedRestatement(e *entry.Entry, id string, tombstones []entry.LineageTombstone) bool {
	matches := matchingTombstones(e, id, tombstones)
	latest, ok := latestTombstone(matches, nil)
	if !ok || e == nil || len(latest.EvidenceIDs) == 0 {
		return false
	}
	return id == RestatementID(latest.EvidenceIDs[0], latest.MarkedAt, string(e.Grain))
}
func IsCurrentLineageBlocked(e *entry.Entry, id string, tombstones []entry.LineageTombstone) bool {
	return len(matchingTombstones(e, id, tombstones)) > 0 && !IsReleasedRestatement(e, id, tombstones)
}
func evidenceQuoteKey(ev entry.Evidence, quote string) string {
	return strings.Join([]string{ev.Ref, ev.Day, norm.Q(quote)}, "\x00")
}
func (s *State) lineageEvidenceKeys(ts entry.LineageTombstone) (map[string]struct{}, error) {
	if len(ts.EvidenceIDs) == 0 {
		return nil, fmt.Errorf("lineage tombstone has no evidence IDs")
	}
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
	if e == nil {
		d.Blocked, d.Reason = true, "missing_entry"
		return d
	}
	matches := matchingTombstones(e, id, tombstones)
	if len(matches) == 0 {
		return d
	}
	latest, _ := latestTombstone(matches, loc)
	_, day, ok := tombstoneAt(latest, loc)
	if !ok {
		d.Blocked, d.Reason = true, "invalid_marked_at"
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
				d.Reason = "old_evidence_unavailable"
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
		if loadErr == nil {
			d.Reason = "no_new_owner_evidence"
		}
		return d
	}
	d.NewID = RestatementID(latest.EvidenceIDs[0], latest.MarkedAt, string(e.Grain))
	return d
}

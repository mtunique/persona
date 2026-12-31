package exitline

import (
	"testing"

	"github.com/nwverse/persona-extensions/extensions/enkeep-memory/internal/entry"
	"github.com/nwverse/persona-extensions/extensions/enkeep-memory/internal/settle"
)

func sameBodyProjectReading(id, project string) *settle.ClaimsReading {
	in := settle.ApplicabilityInput{
		Scopes:        []entry.Scope{{Kind: entry.ScopeProject, Name: project}},
		KnownProjects: []string{project},
	}
	return &settle.ClaimsReading{
		ID: id,
		Groups: []settle.ClaimGroupReading{{
			Input: in,
			App:   settle.ComputeApplicability(in),
		}},
	}
}

func TestSameBodyMergeUsesFinalPlaceSignature(t *testing.T) {
	items := []Item{
		{ID: "i-project-a", Lane: "hot", Body: "Verify the actual result before reporting success.", Reading: sameBodyProjectReading("i-project-a", "project-alpha")},
		{ID: "i-project-b", Lane: "hot", Body: "Verify the actual result before reporting success.", Reading: sameBodyProjectReading("i-project-b", "project-beta")},
	}
	results, _ := FormatLines(items, Options{Now: "2026-12-30"})
	if len(results) != 2 {
		t.Fatalf("different projects merged into %d lines: %+v", len(results), results)
	}
	for _, result := range results {
		if result.Dropped {
			t.Fatalf("project-scoped item dropped: %+v", result)
		}
	}

	items[1].Reading = sameBodyProjectReading("i-project-b", "project-alpha")
	results, _ = FormatLines(items, Options{Now: "2026-12-30"})
	if len(results) != 1 {
		t.Fatalf("same project did not merge: %d lines: %+v", len(results), results)
	}
}

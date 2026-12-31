package tododir

import (
	"cmp"
	"encoding/json"
	"fmt"
	"strings"
	"time"

	"github.com/nwverse/persona/server/internal/assistantwire"
	"github.com/nwverse/persona/server/internal/db"
)

func ParseListQuery(args json.RawMessage, self string, now time.Time, loc *time.Location, parse func(string, time.Time, *time.Location) (time.Time, bool, error)) (assistantwire.TodoListFields, error) {
	var a assistantwire.TodoListFields
	if err := json.Unmarshal(args, &a); err != nil {
		return a, fmt.Errorf("arguments: %w", err)
	}
	status := cmp.Or(strings.ToLower(strings.TrimSpace(a.Status)), "open")
	if status != "open" && status != "done" && status != "all" {
		return a, fmt.Errorf("status must be open, done or all, not %q", a.Status)
	}
	if a.Limit <= 0 {
		a.Limit = 50
	}
	a.Limit = min(a.Limit, 200)

	var before, after time.Time
	if a.DueBefore != "" {
		at, day, err := parse(a.DueBefore, now, loc)
		if err != nil {
			return a, fmt.Errorf("due_before: %w", err)
		}
		before = at
		if day {
			before = at.AddDate(0, 0, 1).Add(-time.Second) // through that day
		}
	}
	if a.DueAfter != "" {
		at, _, err := parse(a.DueAfter, now, loc)
		if err != nil {
			return a, fmt.Errorf("due_after: %w", err)
		}
		after = at
	}
	kind := strings.ToLower(strings.TrimSpace(a.Kind))
	if kind != "" && kind != "todo" && kind != db.KindConcern {
		return a, fmt.Errorf("kind must be todo or concern, not %q", a.Kind)
	}
	convID, err := ResolveToolConversationID(string(a.ConversationID), self)
	if err != nil {
		return a, err
	}
	waitingKind, err := WaitingKind(a.WaitingKind)
	if err != nil {
		return a, err
	}
	a.Query = strings.ToLower(strings.TrimSpace(a.Query))
	a.Status, a.Kind, a.ConversationID, a.WaitingKind = status, kind, assistantwire.AssistantConversationID(convID), waitingKind
	a.Before, a.After = before, after
	if err := assistantwire.ValidateDepth(a.Depth); err != nil {
		return a, err
	}
	if a.View != "" {
		if a.View != "digest" && a.View != "decisions" {
			return a, fmt.Errorf("view must be digest or decisions")
		}
		if a.Status != "open" || a.Query != "" || a.Project != "" || a.Kind != "" || a.WithAgents != nil || a.Overdue || a.DueBefore != "" || a.DueAfter != "" || convID != "" || waitingKind != "" {
			return a, fmt.Errorf("only depth and limit apply to this view")
		}
	}
	return a, nil
}

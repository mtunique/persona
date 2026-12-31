package workspace

import (
	"bytes"
	"cmp"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"slices"
	"strings"
	"time"

	"github.com/nwverse/persona/server/internal/assistant/repository"
	"github.com/nwverse/persona/server/internal/assistant/task/taskapp"
	"github.com/nwverse/persona/server/internal/assistant/todo/projection"
	"github.com/nwverse/persona/server/internal/assistant/todolist"
	"github.com/nwverse/persona/server/internal/assistantwire"
	"github.com/nwverse/persona/server/internal/i18n"
	"github.com/nwverse/persona/server/internal/modapi"
)

// BoardRevisionDigest computes a lightweight revision hash for conditional GET /board validation
// without hydrating todo rows or building the workspace board projection.
func BoardRevisionDigest(
	ctx context.Context,
	source todolist.Source,
	instance string,
	now time.Time,
	loc *time.Location,
	prefs any,
	labels map[string]string,
	views projection.RevisionViews,
	taskFPs [][32]byte,
) (string, error) {
	sourceKey, _, ok, err := source.ValidatorSnapshot(ctx)
	if err != nil || !ok {
		return "", err
	}
	views.Sort()
	raw, _ := json.Marshal(struct {
		Instance string                   `json:"instance"`
		Source   string                   `json:"source"`
		Day      string                   `json:"day"`
		Lang     i18n.Lang                `json:"lang"`
		Prefs    any                      `json:"prefs"`
		Labels   map[string]string        `json:"labels"`
		Views    projection.RevisionViews `json:"views"`
	}{
		Instance: instance,
		Source:   sourceKey,
		Day:      now.In(loc).Format("2006-01-02"),
		Lang:     i18n.From(ctx),
		Prefs:    prefs,
		Labels:   labels,
		Views:    views,
	})
	digest := sha256.New()
	digest.Write(raw)
	if len(taskFPs) > 0 {
		sorted := slices.Clone(taskFPs)
		slices.SortFunc(sorted, func(a, b [32]byte) int { return bytes.Compare(a[:], b[:]) })
		for _, fp := range sorted {
			digest.Write(fp[:])
		}
	}
	return hex.EncodeToString(digest.Sum(nil)[:16]), nil
}

// StaleBoardExcluded reports whether an open board row is still fresh relative to staleAfter
// and registers its upcoming expiry deadline on the active todolist cache context.
func StaleBoardExcluded(
	ctx context.Context,
	facts *projection.Facts,
	reportedAt time.Time,
	progressLine, progressText string,
	hasResponsible bool,
	notes string,
	now time.Time,
	staleAfter time.Duration,
) bool {
	var reported time.Time
	if cmp.Or(strings.TrimSpace(progressLine), strings.TrimSpace(progressText)) != "" {
		reported = reportedAt
	}
	progress := taskapp.WorkspaceBoardProgressAt(facts, reported, hasResponsible && strings.TrimSpace(notes) != "")
	if !progress.Before(now.Add(-staleAfter)) {
		if inputs, ok := todolist.InputsFromContext(ctx); ok {
			inputs.Deadline(progress.Add(staleAfter).Add(time.Nanosecond))
		}
		return true
	}
	return false
}

// BoardFilterRow carries the fields FilterBoardRows needs to evaluate query and stale-window rules.
type BoardFilterRow struct {
	Listed       bool
	DirectionID  modapi.WorkspaceDirectionID
	Repos        []repository.TaskRepository
	Section      assistantwire.TodoBoardSectionKey
	ReportedAt   time.Time
	ProgressLine string
	ProgressText string
	HasOwner     bool
	Notes        string
}

// FilterBoardRows applies workspace board direction/repository and optional stale-window filters.
func FilterBoardRows[Row any](
	ctx context.Context,
	query modapi.WorkspaceBoardQuery,
	rows []Row,
	facts []projection.Facts,
	now time.Time,
	inspect func(i int, row Row) BoardFilterRow,
	clearChild func(*Row),
) ([]Row, []projection.Facts) {
	matches := taskapp.WorkspaceBoardFilter(query)
	matched := rows[:0]
	var keptFacts []projection.Facts
	for i, row := range rows {
		info := inspect(i, row)
		if !info.Listed || !matches(info.DirectionID, info.Repos) {
			continue
		}
		if query.StaleAfter != 0 && (!OpenSection(info.Section) ||
			StaleBoardExcluded(ctx, &facts[i], info.ReportedAt, info.ProgressLine, info.ProgressText, info.HasOwner, info.Notes, now, query.StaleAfter)) {
			continue
		}
		clearChild(&row)
		matched = append(matched, row)
		keptFacts = append(keptFacts, facts[i])
	}
	return matched, keptFacts
}

// HistoryItem builds a WorkspaceHistoryItem from projected closed-task fields.
func HistoryItem(id, title string, section assistantwire.TodoBoardSectionKey, updatedAt, createdAt time.Time, dirID, dirLabel, partOf, parentTitle string) modapi.WorkspaceHistoryItem {
	return modapi.WorkspaceHistoryItem{
		ID: modapi.WorkspaceTaskID(id), Title: assistantwire.TaskTitle(title), Phase: modapi.WorkspaceHistoryPhase(section),
		UpdatedAt: cmp.Or(updatedAt.UTC(), createdAt.UTC()), DirectionID: modapi.WorkspaceDirectionID(dirID),
		DirectionLabel: dirLabel, PartOf: modapi.WorkspaceTaskID(partOf), ParentTitle: parentTitle,
	}
}

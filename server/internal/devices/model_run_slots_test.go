package devices

import (
	"context"
	"net/http"
	"testing"
	"time"

	"github.com/nwverse/persona/server/internal/proto"
)

// A machine runs two model.run calls at once until the user says otherwise (#52264). The choice is per machine, within
// its range, kept in the hub's settings table and told to the node at once, with the directories it would forget.
func TestModelRunSlots(t *testing.T) {
	h := newTestDevices(t)
	m, seen := herdrMac(t, h, "mac", false)
	other, _ := herdrMac(t, h, "box", false)
	mux := h.Handler(http.NotFoundHandler())
	const route = "/api/v1/machines/mac/model-run-slots"

	if code, out := call(t, mux, "GET", route, ""); code != 200 || out["slots"] != float64(proto.DefaultModelRunSlots) {
		t.Fatalf("default: %d %v", code, out)
	}
	for _, bad := range []string{`{}`, `{"slots": 0}`, `{"slots": 17}`, `{"slots": 2.5}`, `{"slots": "8"}`} {
		if code, _ := call(t, mux, "PUT", route, bad); code != 400 {
			t.Errorf("%s: %d", bad, code)
		}
	}
	for _, slots := range []string{"16", "1"} {
		if code, _ := call(t, mux, "PUT", route, `{"slots": `+slots+`}`); code != 200 {
			t.Errorf("%s: %d", slots, code)
		}
	}
	if code, out := call(t, mux, "PUT", route, `{"slots": 8}`); code != 200 || out["slots"] != float64(8) {
		t.Fatalf("set: %d %v", code, out)
	}
	eventually(t, 2*time.Second, "the node being told, with its claude_dirs", func() bool {
		calls := seen()
		last := calls[len(calls)-1]
		_, dirs := last["claude_dirs"]
		return last["method"] == "node.configure" && last["model_run_slots"] == float64(8) && dirs
	})
	if code, out := call(t, mux, "GET", route, ""); code != 200 || out["slots"] != float64(8) {
		t.Fatalf("read back: %d %v", code, out)
	}
	if m.modelRunSlots(t.Context()) != 8 || other.modelRunSlots(t.Context()) != proto.DefaultModelRunSlots {
		t.Fatal("per machine: the other one keeps the default")
	}
}

// Connecting tells the node how many model.run calls it runs at once.
func TestConfigureNodeSaysModelRunSlots(t *testing.T) {
	_, _, m, _ := dirsHub(t)
	f := connectDirsNode(t, m)
	ctx := context.Background()
	m.configureNode(ctx, m.peer, nil, true)
	if err := m.d.opts.Store.PutSetting(ctx, modelRunSlotsKey(m.cfg.ID), 8); err != nil {
		t.Fatal(err)
	}
	m.configureNode(ctx, m.peer, nil, true)
	f.mu.Lock()
	defer f.mu.Unlock()
	if len(f.configure) != 2 || string(f.configure[0]["model_run_slots"]) != "2" || string(f.configure[1]["model_run_slots"]) != "8" {
		t.Fatalf("model_run_slots in node.configure: %v", f.configure)
	}
}

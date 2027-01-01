package devices

import (
	"context"
	"net/http"
	"sync/atomic"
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

// stallingStore holds the first call of op on a machine's slots, once it is done, until resume closes.
type stallingStore struct {
	dirsStore
	op              string
	stalled, resume chan struct{}
	once            atomic.Bool
}

func (s *stallingStore) stall(op, key string) {
	if op == s.op && key == modelRunSlotsKey("m1") && s.once.CompareAndSwap(false, true) {
		close(s.stalled)
		<-s.resume
	}
}

func (s *stallingStore) Setting(ctx context.Context, key string, out any) (bool, error) {
	defer s.stall("read", key)
	return s.dirsStore.Setting(ctx, key, out)
}

func (s *stallingStore) PutSetting(ctx context.Context, key string, v any) error {
	defer s.stall("write", key)
	return s.dirsStore.PutSetting(ctx, key, v)
}

// Of two changes at once the node ends on the one that is kept, wherever the first is held up: after its write, or after
// reading the value back, should it do that again before it sends.
func TestModelRunSlotsChangesKeepTheirOrder(t *testing.T) {
	for _, op := range []string{"read", "write"} {
		t.Run("held up after its "+op, func(t *testing.T) {
			d, st, m, _ := dirsHub(t)
			store := &stallingStore{dirsStore: dirsStore{st}, op: op, stalled: make(chan struct{}), resume: make(chan struct{})}
			d.opts.Store = store
			f := connectDirsNode(t, m)
			set := func(slots int) <-chan struct{} {
				done := make(chan struct{})
				go func() {
					defer close(done)
					if err := m.setModelRunSlots(t.Context(), slots); err != nil {
						t.Error(err)
					}
				}()
				return done
			}
			first := set(8)
			select {
			case <-store.stalled:
			case <-first: // it never does op
			}
			second := set(4)
			select {
			case <-second:
			case <-time.After(100 * time.Millisecond): // it waits for the first
			}
			close(store.resume)
			<-first
			<-second
			f.mu.Lock()
			defer f.mu.Unlock()
			if kept, sent := m.modelRunSlots(t.Context()), string(f.configure[len(f.configure)-1]["model_run_slots"]); kept != 4 || sent != "4" {
				t.Fatalf("kept %d, the node was last told %s; want 4 for both", kept, sent)
			}
		})
	}
}

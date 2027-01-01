package modelpool_test

import (
	"context"
	"math/rand/v2"
	"sync"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"github.com/nwverse/persona/server/internal/node/agentexec/modelpool"
	"github.com/nwverse/persona/server/internal/proto"
)

// Calls past the limit wait in the order they came. Raising the limit starts as many as now fit, lowering it starts none
// until enough running ones finish, and a call that stops waiting takes no slot with it.
func TestRunSlotsFollowTheLimit(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		slots := modelpool.NewRunSlots(2)
		var started []int
		call := func(ctx context.Context, id int) {
			go func() {
				if slots.Acquire(ctx) {
					started = append(started, id) // one call starts at a time below, or synctest.Wait comes between
				}
			}()
			synctest.Wait()
		}
		want := func(what string, n int) {
			t.Helper()
			synctest.Wait()
			if len(started) != n {
				t.Fatalf("%s: started %v, want %d calls", what, started, n)
			}
		}
		gone, leave := context.WithCancel(t.Context())
		call(t.Context(), 1)
		call(t.Context(), 2)
		call(gone, 3)
		call(t.Context(), 4)
		call(t.Context(), 5)
		call(t.Context(), 6)
		want("two slots", 2)
		leave()
		want("a waiting call gave up", 2)
		slots.Configure(new(3))
		want("raised to three", 3)
		if started[2] != 4 {
			t.Fatalf("started %v, want 4 third: it waited longest", started)
		}
		slots.Configure(new(1))
		slots.Release()
		slots.Release()
		want("lowered to one with one still running", 3)
		slots.Release()
		want("the last of the three finished", 4)
		slots.Release()
		want("one at a time", 5)
		slots.Release()
	})
}

// However calls, cancellations and changes of the limit meet, no more than the highest limit run at once and every slot
// comes back.
func TestRunSlotsLoseNone(t *testing.T) {
	const most = 8
	slots := modelpool.NewRunSlots(2)
	var running atomic.Int32
	var wg sync.WaitGroup
	for range 64 {
		wg.Go(func() {
			for range 200 {
				ctx, cancel := context.WithTimeout(t.Context(), time.Duration(rand.IntN(200))*time.Microsecond)
				if slots.Acquire(ctx) {
					if n := running.Add(1); n > most {
						t.Errorf("%d at once, want at most %d", n, most)
					}
					running.Add(-1)
					slots.Release()
				}
				cancel()
			}
		})
	}
	wg.Go(func() {
		for range 2000 {
			slots.Configure(new(1 + rand.IntN(most)))
		}
	})
	wg.Wait()

	slots.Configure(new(most))
	if free := freeSlots(t, slots); free != most {
		t.Fatalf("%d slots free in the end, want %d", free, most)
	}
}

// A node.configure that says nothing of the slots leaves them as they are, and a number out of range is taken as the
// nearest one in it.
func TestRunSlotsConfigure(t *testing.T) {
	slots := modelpool.NewRunSlots(proto.DefaultModelRunSlots)
	for _, tc := range []struct {
		limit *int
		want  int
	}{{nil, 2}, {new(3), 3}, {nil, 3}, {new(0), 1}, {new(100), 16}} {
		slots.Configure(tc.limit)
		if free := freeSlots(t, slots); free != tc.want {
			t.Errorf("want %d slots, got %d", tc.want, free)
		}
	}
}

// freeSlots counts the slots calls can get now, and gives them back.
func freeSlots(t *testing.T, slots *modelpool.RunSlots) int {
	ctx, cancel := context.WithTimeout(t.Context(), 100*time.Millisecond)
	defer cancel()
	free := 0
	for slots.Acquire(ctx) {
		free++
	}
	for range free {
		slots.Release()
	}
	return free
}

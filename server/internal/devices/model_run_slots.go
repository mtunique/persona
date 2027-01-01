package devices

import (
	"context"
	"encoding/json"
	"net/http"
	"time"

	"github.com/nwverse/persona/server/internal/i18n"
	"github.com/nwverse/persona/server/internal/proto"
)

// How many background model requests a machine's launchers answer at once (#52264, docs/assistant/model-config.md
// "Running API purposes on a launcher"): each model.run is a CLI process there, so a laptop keeps to two and a
// workstation may take more.

// modelRunSlotsKey is where a machine's choice is kept (the hub's settings table).
func modelRunSlotsKey(machine string) string { return "model_run_slots/" + machine }

// modelRunSlots is how many model.run calls the machine runs at once: what the user chose, else the default.
func (m *Machine) modelRunSlots(ctx context.Context) int {
	if m.d.opts.Store != nil {
		var slots int
		if ok, err := m.d.opts.Store.Setting(ctx, modelRunSlotsKey(m.cfg.ID), &slots); ok && err == nil {
			return slots
		}
	}
	return proto.DefaultModelRunSlots
}

// setModelRunSlots stores the machine's choice and hands it to the node, as configureNode does when it connects. It
// reaches the calls already waiting there.
func (m *Machine) setModelRunSlots(ctx context.Context, slots int) error {
	if m.d.opts.Store == nil {
		return i18n.Err("devices-api.no_store")
	}
	if err := m.d.opts.Store.PutSetting(ctx, modelRunSlotsKey(m.cfg.ID), slots); err != nil {
		return err
	}
	call, cancel := context.WithTimeout(context.WithoutCancel(ctx), 10*time.Second)
	defer cancel()
	// What is stored when this goes out, not slots: of two changes at once, the node ends on the one kept.
	if err := m.call(call, "node.configure", map[string]any{"model_run_slots": m.modelRunSlots(call)}, nil); err != nil {
		m.d.logf("[%s] configure model run slots: %v", m.cfg.ID, err)
	}
	return nil
}

// modelRunSlotsState is what GET / PUT /api/v1/machines/{mid}/model-run-slots answer: the setting in force.
type modelRunSlotsState struct {
	Slots int `json:"slots"`
}

// getModelRunSlots: GET /api/v1/machines/{mid}/model-run-slots.
func (d *Devices) getModelRunSlots(w http.ResponseWriter, r *http.Request, m *Machine) {
	writeJSON(w, modelRunSlotsState{Slots: m.modelRunSlots(r.Context())})
}

// putModelRunSlots: PUT /api/v1/machines/{mid}/model-run-slots {"slots": 1 to proto.MaxModelRunSlots}. Stored while the
// machine is offline too (sent when it connects).
func (d *Devices) putModelRunSlots(w http.ResponseWriter, r *http.Request, m *Machine) {
	var in modelRunSlotsState
	if err := json.NewDecoder(r.Body).Decode(&in); err != nil || in.Slots < 1 || in.Slots > proto.MaxModelRunSlots {
		writeErr(w, http.StatusBadRequest, i18n.Err("devices-api.model_run_slots_range", i18n.Args{"max": proto.MaxModelRunSlots}))
		return
	}
	if err := m.setModelRunSlots(r.Context(), in.Slots); err != nil {
		writeErr(w, http.StatusInternalServerError, err)
		return
	}
	writeJSON(w, modelRunSlotsState{Slots: m.modelRunSlots(r.Context())})
}

package health

import (
	"encoding/json"
	"net/http"
)

// Handler reserves the /api/v1/health/* namespace for Phase 2 (watch health telemetry).
type Handler struct{}

// NewHandler creates the Phase 2 health module handler.
func NewHandler() *Handler {
	return &Handler{}
}

// RegisterRoutes registers Phase 2 health placeholder endpoints.
func (h *Handler) RegisterRoutes(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/health/summary", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusNotImplemented)
		_ = json.NewEncoder(w).Encode(map[string]string{
			"status":  "phase2_pending",
			"message": "Modulo de Saude sera implementado na Fase 2",
		})
	})
}

package health

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/pely001/watch6-ios-bridge/server/internal/storage"
)

func TestHealthSyncSummaryAndPWAAssets(t *testing.T) {
	ctx := context.Background()
	store, err := storage.Open(ctx, t.TempDir())
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	defer func() { _ = store.Close() }()

	h := NewHandler(store)
	apiMux := http.NewServeMux()
	h.RegisterRoutes(apiMux)

	publicMux := http.NewServeMux()
	h.RegisterPublicRoutes(publicMux)

	now := time.Now().Unix()
	today := time.Unix(now, 0).Format("2006-01-02")
	payload, _ := json.Marshal(storage.HealthSyncInput{
		Day:            today,
		Steps:          5120,
		Calories:       290,
		DistanceMeters: 3750,
		HeartRateSamples: []storage.HeartRateSample{
			{BPM: 76, Timestamp: now - 60},
		},
	})

	syncReq := httptest.NewRequest(http.MethodPost, "/api/v1/health/sync", bytes.NewReader(payload))
	syncRec := httptest.NewRecorder()
	apiMux.ServeHTTP(syncRec, syncReq)
	if syncRec.Code != http.StatusOK {
		t.Fatalf("expected 200 on sync, got %d: %s", syncRec.Code, syncRec.Body.String())
	}

	sumReq := httptest.NewRequest(http.MethodGet, "/api/v1/health/summary?days=7", nil)
	sumRec := httptest.NewRecorder()
	apiMux.ServeHTTP(sumRec, sumReq)
	if sumRec.Code != http.StatusOK {
		t.Fatalf("expected 200 on summary, got %d: %s", sumRec.Code, sumRec.Body.String())
	}
	if !strings.Contains(sumRec.Body.String(), `"steps":5120`) {
		t.Fatalf("expected steps=5120 in summary, got %s", sumRec.Body.String())
	}

	// Verify embedded PWA shell assets serve properly.
	for _, tc := range []struct {
		path string
		ct   string
	}{
		{"/health/", "text/html"},
		{"/health/manifest.webmanifest", "application/manifest+json"},
		{"/health/sw.js", "application/javascript"},
		{"/health/icon.svg", "image/svg+xml"},
		{"/health/icon-192.png", "image/png"},
	} {
		req := httptest.NewRequest(http.MethodGet, tc.path, nil)
		rec := httptest.NewRecorder()
		publicMux.ServeHTTP(rec, req)
		if rec.Code != http.StatusOK || !strings.Contains(rec.Header().Get("Content-Type"), tc.ct) || rec.Body.Len() == 0 {
			t.Fatalf("asset %s failed: code=%d ct=%q len=%d", tc.path, rec.Code, rec.Header().Get("Content-Type"), rec.Body.Len())
		}
	}
}

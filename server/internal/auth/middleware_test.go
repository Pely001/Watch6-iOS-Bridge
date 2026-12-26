package auth

import (
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestBearerMiddleware(t *testing.T) {
	okHandler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
	})
	protected := BearerMiddleware([]string{"secret-token-123"}, okHandler)

	t.Run("missing header returns 401", func(t *testing.T) {
		req := httptest.NewRequest(http.MethodGet, "/api/v1/whatsapp/status", nil)
		req.RemoteAddr = "203.0.113.10:1234"
		rec := httptest.NewRecorder()
		protected.ServeHTTP(rec, req)
		if rec.Code != http.StatusUnauthorized {
			t.Fatalf("expected 401, got %d", rec.Code)
		}
	})

	t.Run("wrong token returns 401", func(t *testing.T) {
		req := httptest.NewRequest(http.MethodGet, "/api/v1/whatsapp/status", nil)
		req.RemoteAddr = "203.0.113.11:1234"
		req.Header.Set("Authorization", "Bearer wrong")
		rec := httptest.NewRecorder()
		protected.ServeHTTP(rec, req)
		if rec.Code != http.StatusUnauthorized {
			t.Fatalf("expected 401, got %d", rec.Code)
		}
	})

	t.Run("valid token passes", func(t *testing.T) {
		req := httptest.NewRequest(http.MethodGet, "/api/v1/whatsapp/status", nil)
		req.RemoteAddr = "203.0.113.12:1234"
		req.Header.Set("Authorization", "Bearer secret-token-123")
		rec := httptest.NewRecorder()
		protected.ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("expected 200, got %d", rec.Code)
		}
	})

	t.Run("rate limits repeated failures per forwarded IP", func(t *testing.T) {
		for i := 0; i < maxAuthFailures; i++ {
			req := httptest.NewRequest(http.MethodGet, "/api/v1/whatsapp/status", nil)
			req.RemoteAddr = "127.0.0.1:5000"
			req.Header.Set("X-Forwarded-For", "198.51.100.77")
			req.Header.Set("Authorization", "Bearer bad")
			rec := httptest.NewRecorder()
			protected.ServeHTTP(rec, req)
			if rec.Code != http.StatusUnauthorized {
				t.Fatalf("attempt %d expected 401, got %d", i+1, rec.Code)
			}
		}

		// Next attempt from blocked IP gets 429 even with valid token.
		blockedReq := httptest.NewRequest(http.MethodGet, "/api/v1/whatsapp/status", nil)
		blockedReq.RemoteAddr = "127.0.0.1:5001"
		blockedReq.Header.Set("X-Forwarded-For", "198.51.100.77")
		blockedReq.Header.Set("Authorization", "Bearer secret-token-123")
		blockedRec := httptest.NewRecorder()
		protected.ServeHTTP(blockedRec, blockedReq)
		if blockedRec.Code != http.StatusTooManyRequests {
			t.Fatalf("expected 429 for blocked IP, got %d", blockedRec.Code)
		}

		// Different IP continues working normally.
		otherReq := httptest.NewRequest(http.MethodGet, "/api/v1/whatsapp/status", nil)
		otherReq.RemoteAddr = "127.0.0.1:5002"
		otherReq.Header.Set("X-Forwarded-For", "198.51.100.88")
		otherReq.Header.Set("Authorization", "Bearer secret-token-123")
		otherRec := httptest.NewRecorder()
		protected.ServeHTTP(otherRec, otherReq)
		if otherRec.Code != http.StatusOK {
			t.Fatalf("expected 200 for other IP, got %d", otherRec.Code)
		}
	})
}

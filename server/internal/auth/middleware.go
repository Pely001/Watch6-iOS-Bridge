package auth

import (
	"crypto/subtle"
	"encoding/json"
	"log"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"
)

const (
	maxAuthFailures = 5
	failureWindow   = 5 * time.Minute
	blockDuration   = 15 * time.Minute
)

type failRecord struct {
	count        int
	windowStart  time.Time
	blockedUntil time.Time
}

type authLimiter struct {
	mu      sync.Mutex
	entries map[string]failRecord
}

func newAuthLimiter() *authLimiter {
	return &authLimiter{
		entries: make(map[string]failRecord),
	}
}

func (l *authLimiter) isBlocked(ip string, now time.Time) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	rec, ok := l.entries[ip]
	if !ok {
		return false
	}
	if !rec.blockedUntil.IsZero() && now.Before(rec.blockedUntil) {
		return true
	}
	if !rec.blockedUntil.IsZero() && !now.Before(rec.blockedUntil) {
		delete(l.entries, ip)
	}
	return false
}

func (l *authLimiter) recordFailure(ip string, now time.Time) bool {
	l.mu.Lock()
	defer l.mu.Unlock()

	// Bound memory if many random IPs probe the public endpoint.
	if len(l.entries) > 2048 {
		for k, v := range l.entries {
			if now.Sub(v.windowStart) > failureWindow && now.After(v.blockedUntil) {
				delete(l.entries, k)
			}
		}
	}

	rec := l.entries[ip]
	if rec.windowStart.IsZero() || now.Sub(rec.windowStart) > failureWindow {
		rec = failRecord{count: 1, windowStart: now}
	} else {
		rec.count++
	}

	justBlocked := false
	if rec.count >= maxAuthFailures {
		rec.blockedUntil = now.Add(blockDuration)
		justBlocked = true
	}
	l.entries[ip] = rec
	return justBlocked
}

func (l *authLimiter) reset(ip string) {
	l.mu.Lock()
	delete(l.entries, ip)
	l.mu.Unlock()
}

// BearerMiddleware enforces Authorization: Bearer <token> using constant-time comparison
// and temporarily rate-limits client IPs after repeated 401 failures.
func BearerMiddleware(tokens []string, next http.Handler) http.Handler {
	limiter := newAuthLimiter()
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if len(tokens) == 0 {
			writeJSONError(w, http.StatusServiceUnavailable, "server API_TOKEN not configured")
			return
		}

		ip := clientIP(r)
		now := time.Now()
		if limiter.isBlocked(ip, now) {
			writeJSONError(w, http.StatusTooManyRequests, "too many unauthorized attempts")
			return
		}

		header := strings.TrimSpace(r.Header.Get("Authorization"))
		const prefix = "Bearer "
		if len(header) <= len(prefix) || !strings.EqualFold(header[:len(prefix)], prefix) {
			if limiter.recordFailure(ip, now) {
				log.Printf("[auth] rate-limited ip=%s after %d failures", ip, maxAuthFailures)
			}
			writeJSONError(w, http.StatusUnauthorized, "missing or invalid bearer token")
			return
		}

		candidate := strings.TrimSpace(header[len(prefix):])
		matched := false
		for _, expected := range tokens {
			if len(candidate) == len(expected) &&
				subtle.ConstantTimeCompare([]byte(candidate), []byte(expected)) == 1 {
				matched = true
			}
		}

		if !matched {
			if limiter.recordFailure(ip, now) {
				log.Printf("[auth] rate-limited ip=%s after %d failures", ip, maxAuthFailures)
			}
			writeJSONError(w, http.StatusUnauthorized, "unauthorized")
			return
		}

		limiter.reset(ip)
		next.ServeHTTP(w, r)
	})
}

func clientIP(r *http.Request) string {
	host, _, err := net.SplitHostPort(strings.TrimSpace(r.RemoteAddr))
	if err != nil {
		host = strings.TrimSpace(r.RemoteAddr)
	}
	parsed := net.ParseIP(host)
	// Trust X-Forwarded-For only when traffic arrives from a local proxy (e.g., tailscaled / cloudflared).
	if parsed != nil && (parsed.IsLoopback() || parsed.IsPrivate()) {
		if xff := strings.TrimSpace(r.Header.Get("X-Forwarded-For")); xff != "" {
			first := strings.TrimSpace(strings.Split(xff, ",")[0])
			if first != "" {
				return first
			}
		}
		if xri := strings.TrimSpace(r.Header.Get("X-Real-IP")); xri != "" {
			return xri
		}
	}
	if host == "" {
		return "unknown"
	}
	return host
}

func writeJSONError(w http.ResponseWriter, code int, msg string) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(map[string]string{"error": msg})
}

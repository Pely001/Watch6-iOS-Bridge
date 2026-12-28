package gemini

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestNormalizeAudioMimeType(t *testing.T) {
	cases := []struct {
		in   string
		want string
	}{
		{"", "audio/ogg"},
		{"  ", "audio/ogg"},
		{"audio/ogg; codecs=opus", "audio/ogg"},
		{"AUDIO/MP4; codecs=mp4a.40.2", "audio/mp4"},
	}
	for _, tc := range cases {
		if got := NormalizeAudioMimeType(tc.in); got != tc.want {
			t.Fatalf("NormalizeAudioMimeType(%q) = %q, want %q", tc.in, got, tc.want)
		}
	}
}

func TestTranscribeAudioValidation(t *testing.T) {
	ctx := context.Background()

	unconfigured := NewTranscriber("", "")
	if _, err := unconfigured.TranscribeAudio(ctx, []byte("abc"), "audio/ogg"); !errors.Is(err, ErrNotConfigured) {
		t.Fatalf("expected ErrNotConfigured, got %v", err)
	}

	tr := NewTranscriber("test-key", "")
	if _, err := tr.TranscribeAudio(ctx, nil, "audio/ogg"); err == nil {
		t.Fatal("expected error for empty audio")
	}

	oversized := make([]byte, MaxAudioBytes+1)
	if _, err := tr.TranscribeAudio(ctx, oversized, "audio/ogg"); !errors.Is(err, ErrAudioTooLarge) {
		t.Fatalf("expected ErrAudioTooLarge, got %v", err)
	}
}

func TestTranscribeAudioSuccessAndError(t *testing.T) {
	ctx := context.Background()
	rawAudio := []byte("OggS-fake-opus-bytes")

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/v1beta/models/gemini-flash-latest:generateContent" {
			t.Fatalf("unexpected path: %s", r.URL.Path)
		}
		if got := r.Header.Get("x-goog-api-key"); got != "secret-key" {
			t.Fatalf("unexpected api key header: %q", got)
		}
		var req generateContentRequest
		if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
			t.Fatalf("decode req: %v", err)
		}
		if len(req.Contents) != 1 || len(req.Contents[0].Parts) != 2 {
			t.Fatalf("unexpected parts count: %+v", req)
		}
		inline := req.Contents[0].Parts[1].InlineData
		if inline == nil || inline.MimeType != "audio/ogg" {
			t.Fatalf("unexpected inlineData: %+v", inline)
		}
		if inline.Data != base64.StdEncoding.EncodeToString(rawAudio) {
			t.Fatalf("base64 mismatch")
		}

		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"candidates":[{"content":{"parts":[{"text":"  Oi, tudo bem por aí?  "}]}}]}`))
	}))
	defer srv.Close()

	tr := newTranscriberWithBaseURL("secret-key", "", srv.URL)
	got, err := tr.TranscribeAudio(ctx, rawAudio, "audio/ogg; codecs=opus")
	if err != nil {
		t.Fatalf("TranscribeAudio failed: %v", err)
	}
	if got != "Oi, tudo bem por aí?" {
		t.Fatalf("unexpected transcript: %q", got)
	}

	errSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusTooManyRequests)
		_, _ = w.Write([]byte(`{"error":{"code":429,"message":"Quota exceeded"}}`))
	}))
	defer errSrv.Close()

	errTr := newTranscriberWithBaseURL("secret-key", "gemini-3.5-flash-lite", errSrv.URL)
	_, err = errTr.TranscribeAudio(ctx, rawAudio, "audio/ogg")
	if err == nil || !strings.Contains(err.Error(), "Quota exceeded") {
		t.Fatalf("expected API error message, got %v", err)
	}
}

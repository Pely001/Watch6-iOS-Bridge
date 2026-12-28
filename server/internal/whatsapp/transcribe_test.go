package whatsapp

import (
	"context"
	"net/http"
	"testing"

	"github.com/pely001/watch6-ios-bridge/server/internal/gemini"
	"github.com/pely001/watch6-ios-bridge/server/internal/storage"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"google.golang.org/protobuf/proto"
)

func TestExtractAudioDetailsAndMetaRoundTrip(t *testing.T) {
	sec := uint32(75)
	ptt := true
	mime := "audio/ogg; codecs=opus"
	directPath := "/v/t62.7114-24/12345"
	length := uint64(4200)

	msg := &waE2E.Message{
		AudioMessage: &waE2E.AudioMessage{
			DirectPath:    proto.String(directPath),
			Mimetype:      proto.String(mime),
			MediaKey:      []byte("12345678901234567890123456789012"),
			FileSHA256:    []byte("sha256"),
			FileEncSHA256: []byte("encsha256"),
			FileLength:    proto.Uint64(length),
			Seconds:       proto.Uint32(sec),
			PTT:           proto.Bool(ptt),
			Waveform:      []byte{1, 2, 3, 4},
		},
	}

	msgType, body, encoded := extractMessageDetails(msg)
	if msgType != "audio" || body != "[Áudio 1:15]" {
		t.Fatalf("unexpected extracted content: type=%q body=%q", msgType, body)
	}
	if encoded == "" {
		t.Fatal("expected non-empty encoded audio metadata")
	}

	decoded, err := decodeAudioMeta(encoded)
	if err != nil {
		t.Fatalf("decodeAudioMeta failed: %v", err)
	}
	if decoded.GetDirectPath() != directPath || decoded.GetMimetype() != mime || decoded.GetFileLength() != length {
		t.Fatalf("decoded metadata mismatch: %+v", decoded)
	}
	if len(decoded.GetWaveform()) != 0 {
		t.Fatal("expected waveform to be stripped from stored audio metadata")
	}
}

func TestTranscribeAudioMessageValidationAndCache(t *testing.T) {
	ctx := context.Background()
	store, err := storage.Open(ctx, t.TempDir())
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	defer func() { _ = store.Close() }()

	if err := store.EnsureSession(ctx, "default", "Principal"); err != nil {
		t.Fatalf("ensure session: %v", err)
	}

	_ = store.SaveMessage(ctx, storage.MessageRecord{
		SessionID:  "default",
		ID:         "txt-1",
		ChatJID:    "5511999991111@s.whatsapp.net",
		MsgType:    "text",
		Body:       "Oi",
		Timestamp:  100,
	})
	_ = store.SaveMessage(ctx, storage.MessageRecord{
		SessionID:  "default",
		ID:         "aud-cached",
		ChatJID:    "5511999991111@s.whatsapp.net",
		MsgType:    "audio",
		Body:       "[Áudio 0:08]",
		Timestamp:  200,
		MediaMeta:  "unused-when-cached",
		Transcript: "Já transcrito antes",
	})

	sess := &Session{
		id:                 "default",
		appStore:           store,
		transcribeInFlight: make(map[string]*transcribeCall),
	}

	// Cached transcript succeeds even if Gemini transcriber is unconfigured and WhatsApp is offline.
	text, cached, err := sess.TranscribeAudioMessage(ctx, "aud-cached", nil)
	if err != nil || !cached || text != "Já transcrito antes" {
		t.Fatalf("unexpected cached transcribe result: text=%q cached=%v err=%v", text, cached, err)
	}

	if _, _, err := sess.TranscribeAudioMessage(ctx, "txt-1", nil); transcriptionErrorStatus(err) != http.StatusBadRequest {
		t.Fatalf("expected 400 for non-audio, got %v", err)
	}
	if _, _, err := sess.TranscribeAudioMessage(ctx, "missing", nil); transcriptionErrorStatus(err) != http.StatusNotFound {
		t.Fatalf("expected 404 for missing msg, got %v", err)
	}
	if transcriptionErrorStatus(gemini.ErrNotConfigured) != http.StatusServiceUnavailable {
		t.Fatalf("expected 503 for missing GEMINI_API_KEY")
	}
}

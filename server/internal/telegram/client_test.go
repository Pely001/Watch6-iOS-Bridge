package telegram

import (
	"context"
	"net/http"
	"testing"

	"github.com/gotd/td/tg"
	"github.com/pely001/watch6-ios-bridge/server/internal/gemini"
	"github.com/pely001/watch6-ios-bridge/server/internal/storage"
)

func TestResolveDialogPeerAndContent(t *testing.T) {
	users := map[int64]*tg.User{
		1: {ID: 1, FirstName: "Ana", LastName: "Lima", AccessHash: 99},
		2: {ID: 2, Self: true, FirstName: "Eu"},
	}
	chats := map[int64]*tg.Chat{
		10: {ID: 10, Title: "Grupo Família"},
	}
	channels := map[int64]*tg.Channel{
		20: {ID: 20, Title: "Canal Notícias", Broadcast: true},
		21: {ID: 21, Title: "Supergrupo Dev", Broadcast: false, AccessHash: 77},
	}

	key, name, isGroup, _, skip := resolveDialogPeer(&tg.PeerUser{UserID: 1}, users, chats, channels)
	if skip || isGroup || key != "u:1" || name != "Ana Lima" {
		t.Fatalf("unexpected user dialog: key=%s name=%s group=%v skip=%v", key, name, isGroup, skip)
	}

	key, name, isGroup, _, skip = resolveDialogPeer(&tg.PeerChat{ChatID: 10}, users, chats, channels)
	if skip || !isGroup || key != "c:10" || name != "Grupo Família" {
		t.Fatalf("unexpected chat dialog: key=%s name=%s group=%v skip=%v", key, name, isGroup, skip)
	}

	_, _, _, _, skip = resolveDialogPeer(&tg.PeerChannel{ChannelID: 20}, users, chats, channels)
	if !skip {
		t.Fatalf("expected broadcast channel to be skipped")
	}

	key, name, isGroup, _, skip = resolveDialogPeer(&tg.PeerChannel{ChannelID: 21}, users, chats, channels)
	if skip || !isGroup || key != "ch:21" || name != "Supergrupo Dev" {
		t.Fatalf("unexpected megagroup dialog: key=%s name=%s group=%v skip=%v", key, name, isGroup, skip)
	}

	msgType, body := extractTGMessageContent(&tg.Message{Message: "Oi!", Media: &tg.MessageMediaPhoto{}})
	if msgType != "media" || body != "[Imagem] Oi!" {
		t.Fatalf("unexpected media content: type=%s body=%s", msgType, body)
	}
}

func TestExtractTGAudioDetailsAndTranscribeCache(t *testing.T) {
	voiceMsg := &tg.Message{
		ID: 42,
		Media: &tg.MessageMediaDocument{
			Document: &tg.Document{
				ID:       9001,
				MimeType: "audio/ogg",
				Attributes: []tg.DocumentAttributeClass{
					&tg.DocumentAttributeAudio{Voice: true, Duration: 65},
				},
			},
		},
	}
	msgType, body, canTranscribe := extractTGMessageDetails(voiceMsg)
	if msgType != "audio" || body != "[Áudio 1:05]" || !canTranscribe {
		t.Fatalf("unexpected voice message extraction: type=%s body=%q can=%v", msgType, body, canTranscribe)
	}

	audioFileMsg := &tg.Message{
		ID:      43,
		Message: "Escuta isso",
		Media: &tg.MessageMediaDocument{
			Document: &tg.Document{
				ID:       9002,
				MimeType: "audio/mpeg",
			},
		},
	}
	msgType, body, canTranscribe = extractTGMessageDetails(audioFileMsg)
	if msgType != "audio" || body != "[Áudio] Escuta isso" || !canTranscribe {
		t.Fatalf("unexpected audio document extraction: type=%s body=%q can=%v", msgType, body, canTranscribe)
	}

	pdfMsg := &tg.Message{
		ID: 44,
		Media: &tg.MessageMediaDocument{
			Document: &tg.Document{
				ID:       9003,
				MimeType: "application/pdf",
			},
		},
	}
	msgType, body, canTranscribe = extractTGMessageDetails(pdfMsg)
	if msgType != "media" || body != "[Mídia/Arquivo]" || canTranscribe {
		t.Fatalf("expected non-audio document not transcribable: type=%s body=%q can=%v", msgType, body, canTranscribe)
	}

	ctx := context.Background()
	store, err := storage.Open(ctx, t.TempDir())
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	defer func() { _ = store.Close() }()

	if err := store.SaveTranscript(ctx, "tg:ch:77", "42", "Transcrição em cache"); err != nil {
		t.Fatalf("save transcript: %v", err)
	}

	svc := NewService(123, "hash", t.TempDir(), store)
	got, cached, err := svc.TranscribeMessage(ctx, "ch:77", "42", nil)
	if err != nil || !cached || got != "Transcrição em cache" {
		t.Fatalf("unexpected cached transcribe result: got=%q cached=%v err=%v", got, cached, err)
	}

	if _, _, err := svc.TranscribeMessage(ctx, "ch:77", "bad-id", nil); transcriptionErrorStatus(err) != http.StatusNotFound {
		t.Fatalf("expected 404 for invalid id, got %v", err)
	}
	if transcriptionErrorStatus(ErrMessageNotAudio) != http.StatusBadRequest {
		t.Fatalf("expected 400 for non-audio")
	}
	if transcriptionErrorStatus(gemini.ErrAudioTooLarge) != http.StatusRequestEntityTooLarge {
		t.Fatalf("expected 413 for oversized audio")
	}
	if transcriptionErrorStatus(gemini.ErrNotConfigured) != http.StatusServiceUnavailable {
		t.Fatalf("expected 503 for unconfigured gemini")
	}
}

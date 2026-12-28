package storage

import (
	"context"
	"testing"
)

func TestStoreChatsMessagesAndIdempotency(t *testing.T) {
	ctx := context.Background()
	store, err := Open(ctx, t.TempDir())
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	defer func() { _ = store.Close() }()

	if err := store.EnsureSession(ctx, "default", "Principal"); err != nil {
		t.Fatalf("ensure session: %v", err)
	}

	if err := store.UpsertChat(ctx, ChatRecord{
		SessionID:          "default",
		JID:                "5511999991111@s.whatsapp.net",
		Name:               "Maria",
		LastMessagePreview: "Oi!",
		LastTimestamp:      100,
		UnreadCount:        1,
	}); err != nil {
		t.Fatalf("upsert chat 1: %v", err)
	}
	if err := store.UpsertChat(ctx, ChatRecord{
		SessionID:          "default",
		JID:                "5511888882222@s.whatsapp.net",
		Name:               "João",
		LastMessagePreview: "Tudo bem?",
		LastTimestamp:      200,
		UnreadCount:        2,
	}); err != nil {
		t.Fatalf("upsert chat 2: %v", err)
	}

	chats, err := store.ListChats(ctx, "default", 10)
	if err != nil {
		t.Fatalf("list chats: %v", err)
	}
	if len(chats) != 2 || chats[0].JID != "5511888882222@s.whatsapp.net" {
		t.Fatalf("expected João first by timestamp, got %+v", chats)
	}

	if err := store.SaveMessage(ctx, MessageRecord{
		SessionID: "default",
		ID:        "m1",
		ChatJID:   "5511888882222@s.whatsapp.net",
		Body:      "Primeira",
		Timestamp: 150,
	}); err != nil {
		t.Fatalf("save m1: %v", err)
	}
	if err := store.SaveMessage(ctx, MessageRecord{
		SessionID: "default",
		ID:        "m2",
		ChatJID:   "5511888882222@s.whatsapp.net",
		FromMe:    true,
		Body:      "Segunda",
		Timestamp: 200,
		Status:    1,
	}); err != nil {
		t.Fatalf("save m2: %v", err)
	}
	if err := store.UpdateMessagesStatus(ctx, "default", []string{"m2"}, 3); err != nil {
		t.Fatalf("update status: %v", err)
	}

	msgs, err := store.ListMessages(ctx, "default", "5511888882222@s.whatsapp.net", 10)
	if err != nil {
		t.Fatalf("list messages: %v", err)
	}
	if len(msgs) != 2 || msgs[0].ID != "m1" || msgs[1].ID != "m2" || msgs[1].Status != 3 {
		t.Fatalf("expected chronological order m1->m2 with status=3, got %+v", msgs)
	}

	if err := store.SaveIdempotency(ctx, "default", "client-uuid-1", "wa-msg-99", 210); err != nil {
		t.Fatalf("save idempotency: %v", err)
	}
	msgID, ts, found, err := store.LookupIdempotency(ctx, "default", "client-uuid-1")
	if err != nil || !found || msgID != "wa-msg-99" || ts != 210 {
		t.Fatalf("unexpected idempotency lookup: id=%s ts=%d found=%v err=%v", msgID, ts, found, err)
	}

	if err := store.SaveMessage(ctx, MessageRecord{
		SessionID: "default",
		ID:        "aud-1",
		ChatJID:   "5511888882222@s.whatsapp.net",
		MsgType:   "audio",
		Body:      "[Áudio 0:12]",
		Timestamp: 250,
		MediaMeta: "base64-proto-meta",
	}); err != nil {
		t.Fatalf("save aud-1: %v", err)
	}

	if err := store.UpdateMessageTranscript(ctx, "default", "aud-1", "Chego em 10 minutos"); err != nil {
		t.Fatalf("update transcript: %v", err)
	}

	// Re-upserting message (e.g. history resync) must preserve media_meta and transcript.
	if err := store.SaveMessage(ctx, MessageRecord{
		SessionID: "default",
		ID:        "aud-1",
		ChatJID:   "5511888882222@s.whatsapp.net",
		MsgType:   "audio",
		Body:      "[Áudio 0:12]",
		Timestamp: 250,
	}); err != nil {
		t.Fatalf("re-save aud-1: %v", err)
	}

	rec, ok, err := store.GetMessageForTranscription(ctx, "default", "aud-1")
	if err != nil || !ok {
		t.Fatalf("get aud-1: ok=%v err=%v", ok, err)
	}
	if rec.MediaMeta != "base64-proto-meta" || rec.Transcript != "Chego em 10 minutos" || !rec.CanTranscribe {
		t.Fatalf("unexpected audio record state: %+v", rec)
	}

	if err := store.SaveTranscript(ctx, "tg:u:123", "42", "Áudio do Telegram transcrito"); err != nil {
		t.Fatalf("save generic transcript: %v", err)
	}
	txt, found, err := store.GetTranscript(ctx, "tg:u:123", "42")
	if err != nil || !found || txt != "Áudio do Telegram transcrito" {
		t.Fatalf("unexpected generic transcript: txt=%q found=%v err=%v", txt, found, err)
	}
	batch, err := store.ListTranscripts(ctx, "tg:u:123", []string{"42", "99"})
	if err != nil || len(batch) != 1 || batch["42"] != "Áudio do Telegram transcrito" {
		t.Fatalf("unexpected batch transcripts: %+v err=%v", batch, err)
	}
}

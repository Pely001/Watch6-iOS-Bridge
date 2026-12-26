package whatsapp

import (
	"testing"

	"github.com/pely001/watch6-ios-bridge/server/internal/storage"
)

func TestResolveAncsToChats(t *testing.T) {
	chats := []storage.ChatRecord{
		{
			JID:                "5511999991111@s.whatsapp.net",
			Name:               "Maria Silva",
			IsGroup:            false,
			LastMessagePreview: "Cheguei em casa!",
			LastTimestamp:      1700000200,
		},
		{
			JID:                "1203630000001@g.us",
			Name:               "Família",
			IsGroup:            true,
			LastMessagePreview: "Almoço domingo?",
			LastTimestamp:      1700000100,
		},
		{
			JID:                "5511988882222@s.whatsapp.net",
			Name:               "João Pedro",
			IsGroup:            false,
			LastMessagePreview: "Ok!",
			LastTimestamp:      1700000050,
		},
	}

	t.Run("exact direct contact match", func(t *testing.T) {
		res := ResolveAncsToChats(chats, "Maria Silva", "", "Cheguei em casa!")
		if res.Match != "exact" {
			t.Fatalf("expected exact, got %s (%+v)", res.Match, res.Candidates)
		}
		if res.Candidates[0].JID != "5511999991111@s.whatsapp.net" {
			t.Fatalf("unexpected jid: %s", res.Candidates[0].JID)
		}
	})

	t.Run("group notification sender @ group format", func(t *testing.T) {
		res := ResolveAncsToChats(chats, "Carlos @ Família", "", "Almoço domingo?")
		if res.Match != "exact" {
			t.Fatalf("expected exact, got %s (%+v)", res.Match, res.Candidates)
		}
		if res.Candidates[0].JID != "1203630000001@g.us" {
			t.Fatalf("unexpected jid: %s", res.Candidates[0].JID)
		}
	})

	t.Run("phone number fallback match", func(t *testing.T) {
		res := ResolveAncsToChats(chats, "+55 11 98888-2222", "", "")
		if res.Match != "exact" {
			t.Fatalf("expected exact, got %s", res.Match)
		}
		if res.Candidates[0].JID != "5511988882222@s.whatsapp.net" {
			t.Fatalf("unexpected jid: %s", res.Candidates[0].JID)
		}
	})

	t.Run("unknown contact returns none", func(t *testing.T) {
		res := ResolveAncsToChats(chats, "Desconhecido", "", "Mensagem qualquer")
		if res.Match != "none" || len(res.Candidates) != 0 {
			t.Fatalf("expected none, got %s (%+v)", res.Match, res.Candidates)
		}
	})
}

package telegram

import (
	"testing"

	"github.com/gotd/td/tg"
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

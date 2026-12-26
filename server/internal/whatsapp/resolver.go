package whatsapp

import (
	"github.com/pely001/watch6-ios-bridge/server/internal/chatmatch"
	"github.com/pely001/watch6-ios-bridge/server/internal/storage"
)

// ResolveCandidate aliases chatmatch.ResolveCandidate for WhatsApp ANCS resolution.
type ResolveCandidate = chatmatch.ResolveCandidate

// ResolveResult aliases chatmatch.ResolveResult for WhatsApp ANCS resolution.
type ResolveResult = chatmatch.ResolveResult

// ResolveAncsToChats delegates ANCS chat matching to the shared chatmatch package.
func ResolveAncsToChats(chats []storage.ChatRecord, title, subtitle, message string) ResolveResult {
	return chatmatch.ResolveAncsToChats(chats, title, subtitle, message)
}

func extractDigits(input string) string {
	return chatmatch.ExtractDigits(input)
}

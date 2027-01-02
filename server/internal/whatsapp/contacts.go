package whatsapp

import (
	"context"
	"sort"
	"strings"

	"github.com/pely001/watch6-ios-bridge/server/internal/chatmatch"
	"github.com/pely001/watch6-ios-bridge/server/internal/storage"
	"go.mau.fi/whatsmeow/types"
)

// CallerContact maps a normalized numeric phone string to a human-readable contact name.
type CallerContact struct {
	Digits string `json:"digits"`
	Name   string `json:"name"`
	Source string `json:"source,omitempty"`
}

type contactCandidate struct {
	digits   string
	name     string
	source   string
	priority int
}

// ListCallerContacts aggregates unique phone-to-name mappings from whatsmeow's synced
// address book (resolving LIDs when possible) plus known persisted WhatsApp chats.
func (s *Session) ListCallerContacts(ctx context.Context, chats []storage.ChatRecord) ([]CallerContact, error) {
	candidates := make([]contactCandidate, 0, len(chats)+128)

	s.mu.RLock()
	device := s.device
	s.mu.RUnlock()

	if device != nil && device.Contacts != nil {
		all, err := device.Contacts.GetAllContacts(ctx)
		if err != nil {
			return nil, err
		}
		for jid, info := range all {
			phoneJID := jid.ToNonAD()
			if phoneJID.Server == types.HiddenUserServer && device.LIDs != nil {
				if alt, altErr := device.LIDs.GetPNForLID(ctx, phoneJID); altErr == nil && !alt.IsEmpty() {
					phoneJID = alt.ToNonAD()
				}
			}
			if phoneJID.Server != types.DefaultUserServer {
				continue
			}
			digits := chatmatch.ExtractDigits(phoneJID.User)
			if len(digits) < 8 {
				continue
			}
			if saved := firstUsableName(info.FullName, info.BusinessName, info.FirstName); saved != "" && !isNumericOnly(saved) {
				candidates = append(candidates, contactCandidate{
					digits:   digits,
					name:     saved,
					source:   "whatsapp_saved",
					priority: 3,
				})
				continue
			}
			if push := firstUsableName(info.PushName); push != "" && !isNumericOnly(push) {
				candidates = append(candidates, contactCandidate{
					digits:   digits,
					name:     push,
					source:   "whatsapp_push",
					priority: 1,
				})
			}
		}
	}

	for _, chat := range chats {
		if chat.IsGroup || !strings.HasSuffix(chat.JID, "@"+types.DefaultUserServer) {
			continue
		}
		user := strings.SplitN(chat.JID, "@", 2)[0]
		digits := chatmatch.ExtractDigits(user)
		name := firstUsableName(chat.Name)
		if len(digits) < 8 || name == "" || isNumericOnly(name) {
			continue
		}
		candidates = append(candidates, contactCandidate{
			digits:   digits,
			name:     name,
			source:   "chat",
			priority: 2,
		})
	}

	return MergeCallerContacts(candidates), nil
}

// MergeCallerContacts deduplicates phone numbers, retaining the highest-priority usable name.
func MergeCallerContacts(candidates []contactCandidate) []CallerContact {
	bestByDigits := make(map[string]contactCandidate, len(candidates))
	for _, cand := range candidates {
		digits := chatmatch.ExtractDigits(cand.digits)
		name := firstUsableName(cand.name)
		if len(digits) < 8 || name == "" || isNumericOnly(name) {
			continue
		}
		prev, exists := bestByDigits[digits]
		if !exists || cand.priority > prev.priority {
			bestByDigits[digits] = contactCandidate{
				digits:   digits,
				name:     name,
				source:   cand.source,
				priority: cand.priority,
			}
		}
	}

	out := make([]CallerContact, 0, len(bestByDigits))
	for _, cand := range bestByDigits {
		out = append(out, CallerContact{
			Digits: cand.digits,
			Name:   cand.name,
			Source: cand.source,
		})
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].Digits != out[j].Digits {
			return out[i].Digits < out[j].Digits
		}
		return out[i].Name < out[j].Name
	})
	return out
}

// MatchCallerContact resolves a formatted or raw incoming phone string against contacts,
// supporting international prefixes, Brazilian DDD + 9th-digit variants, and 8-digit subscriber suffixes.
func MatchCallerContact(contacts []CallerContact, rawQuery string) (CallerContact, bool) {
	queryDigits := chatmatch.ExtractDigits(rawQuery)
	if len(queryDigits) < 7 || len(contacts) == 0 {
		return CallerContact{}, false
	}

	bestScore := 0
	var best CallerContact

	for _, contact := range contacts {
		cDigits := chatmatch.ExtractDigits(contact.Digits)
		score := scorePhoneMatch(queryDigits, cDigits)
		if score > bestScore {
			bestScore = score
			best = contact
		}
	}
	if bestScore < 80 {
		return CallerContact{}, false
	}
	return best, true
}

func scorePhoneMatch(queryDigits, candidateDigits string) int {
	if len(queryDigits) < 7 || len(candidateDigits) < 7 {
		return 0
	}
	if queryDigits == candidateDigits {
		return 100
	}
	if len(queryDigits) >= 11 && len(candidateDigits) >= 11 &&
		suffixStr(queryDigits, 11) == suffixStr(candidateDigits, 11) {
		return 95
	}
	if len(queryDigits) >= 10 && len(candidateDigits) >= 10 &&
		suffixStr(queryDigits, 10) == suffixStr(candidateDigits, 10) {
		return 92
	}
	// Handle Brazilian 9th-digit discrepancy (DDD+9+8 vs DDD+8) when both carry DDD + subscriber.
	if len(queryDigits) >= 10 && len(candidateDigits) >= 10 {
		qLocal := stripBRNine(suffixStr(queryDigits, minInt(11, len(queryDigits))))
		cLocal := stripBRNine(suffixStr(candidateDigits, minInt(11, len(candidateDigits))))
		if qLocal == cLocal && len(qLocal) == 10 {
			return 90
		}
	}
	if len(queryDigits) >= 8 && len(candidateDigits) >= 8 &&
		suffixStr(queryDigits, 8) == suffixStr(candidateDigits, 8) {
		return 82
	}
	return 0
}

func stripBRNine(localDigits string) string {
	if len(localDigits) == 11 && localDigits[2] == '9' {
		return localDigits[:2] + localDigits[3:]
	}
	return localDigits
}

func suffixStr(s string, n int) string {
	if len(s) <= n {
		return s
	}
	return s[len(s)-n:]
}

func minInt(a, b int) int {
	if a < b {
		return a
	}
	return b
}

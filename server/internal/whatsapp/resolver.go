package whatsapp

import (
	"sort"
	"strings"
	"unicode"

	"github.com/pely001/watch6-ios-bridge/server/internal/storage"
)

// ResolveCandidate represents a ranked chat match for an incoming ANCS notification.
type ResolveCandidate struct {
	JID                string `json:"jid"`
	Name               string `json:"name"`
	IsGroup            bool   `json:"isGroup"`
	Score              int    `json:"score"`
	LastMessagePreview string `json:"lastMessagePreview,omitempty"`
	LastTimestamp      int64  `json:"lastTimestamp"`
}

// ResolveResult classifies ANCS-to-chat resolution confidence.
type ResolveResult struct {
	Match      string             `json:"match"` // "exact", "ambiguous", "none"
	Candidates []ResolveCandidate `json:"candidates"`
}

// ResolveAncsToChats ranks known chats against ANCS notification fields (title, subtitle, message).
func ResolveAncsToChats(chats []storage.ChatRecord, title, subtitle, message string) ResolveResult {
	rawTitle := strings.TrimSpace(title)
	rawSubtitle := strings.TrimSpace(subtitle)
	rawMessage := strings.TrimSpace(message)

	if len(chats) == 0 || (rawTitle == "" && rawSubtitle == "" && rawMessage == "") {
		return ResolveResult{Match: "none", Candidates: []ResolveCandidate{}}
	}

	titleNorm := normalizeText(rawTitle)
	titleDigits := extractDigits(rawTitle)
	subNorm := normalizeText(rawSubtitle)
	msgNorm := normalizeText(rawMessage)

	// iOS WhatsApp group notifications may look like "Sender @ Group" or "Group: Sender".
	possibleGroupNames := []string{titleNorm}
	if idx := strings.Index(rawTitle, " @ "); idx > 0 {
		possibleGroupNames = append(possibleGroupNames, normalizeText(rawTitle[idx+3:]))
	}
	if idx := strings.Index(rawTitle, ": "); idx > 0 {
		possibleGroupNames = append(possibleGroupNames, normalizeText(rawTitle[:idx]))
	}
	if subNorm != "" {
		possibleGroupNames = append(possibleGroupNames, subNorm)
	}

	var candidates []ResolveCandidate
	for _, chat := range chats {
		nameNorm := normalizeText(chat.Name)
		jidUser := chat.JID
		if at := strings.IndexByte(jidUser, '@'); at > 0 {
			jidUser = jidUser[:at]
		}
		jidDigits := extractDigits(jidUser)

		score := 0

		if nameNorm != "" {
			if titleNorm != "" && nameNorm == titleNorm {
				score = maxInt(score, 100)
			}
			for _, groupHint := range possibleGroupNames {
				if groupHint != "" && chat.IsGroup && nameNorm == groupHint {
					score = maxInt(score, 95)
				}
			}
			if titleNorm != "" && len(titleNorm) >= 3 {
				if strings.Contains(nameNorm, titleNorm) || strings.Contains(titleNorm, nameNorm) {
					score = maxInt(score, 72)
				}
			}
		}

		if len(titleDigits) >= 8 && len(jidDigits) >= 8 {
			tailA := suffix(titleDigits, 8)
			tailB := suffix(jidDigits, 8)
			if tailA == tailB {
				score = maxInt(score, 92)
			}
		}

		previewNorm := normalizeText(chat.LastMessagePreview)
		if msgNorm != "" && previewNorm != "" {
			if previewNorm == msgNorm || strings.Contains(previewNorm, msgNorm) || strings.Contains(msgNorm, previewNorm) {
				if score > 0 {
					score += 10
				} else {
					score = 65
				}
			}
		}

		if score >= 60 {
			candidates = append(candidates, ResolveCandidate{
				JID:                chat.JID,
				Name:               chat.Name,
				IsGroup:            chat.IsGroup,
				Score:              score,
				LastMessagePreview: chat.LastMessagePreview,
				LastTimestamp:      chat.LastTimestamp,
			})
		}
	}

	if len(candidates) == 0 {
		return ResolveResult{Match: "none", Candidates: []ResolveCandidate{}}
	}

	sort.Slice(candidates, func(i, j int) bool {
		if candidates[i].Score != candidates[j].Score {
			return candidates[i].Score > candidates[j].Score
		}
		return candidates[i].LastTimestamp > candidates[j].LastTimestamp
	})

	if len(candidates) > 5 {
		candidates = candidates[:5]
	}

	top := candidates[0]
	if top.Score >= 90 {
		if len(candidates) == 1 || top.Score-candidates[1].Score >= 10 {
			return ResolveResult{Match: "exact", Candidates: candidates}
		}
	}

	return ResolveResult{Match: "ambiguous", Candidates: candidates}
}

func normalizeText(input string) string {
	var b strings.Builder
	b.Grow(len(input))
	prevSpace := false
	for _, r := range strings.ToLower(strings.TrimSpace(input)) {
		// Strip combining marks / variation selectors and keep letters, digits, spaces.
		if unicode.Is(unicode.Mn, r) || r == '\uFE0F' || r == '\u200D' {
			continue
		}
		if unicode.IsLetter(r) || unicode.IsDigit(r) {
			b.WriteRune(r)
			prevSpace = false
		} else if unicode.IsSpace(r) && !prevSpace {
			b.WriteByte(' ')
			prevSpace = true
		}
	}
	return strings.TrimSpace(b.String())
}

func extractDigits(input string) string {
	var b strings.Builder
	for _, r := range input {
		if r >= '0' && r <= '9' {
			b.WriteRune(r)
		}
	}
	return b.String()
}

func suffix(s string, n int) string {
	if len(s) <= n {
		return s
	}
	return s[len(s)-n:]
}

func maxInt(a, b int) int {
	if a > b {
		return a
	}
	return b
}

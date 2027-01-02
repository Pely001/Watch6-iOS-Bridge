package whatsapp

import "testing"

func TestMergeAndMatchCallerContacts(t *testing.T) {
	contacts := MergeCallerContacts([]contactCandidate{
		{digits: "5511987654321", name: "Push Name", source: "whatsapp_push", priority: 1},
		{digits: "+55 (11) 98765-4321", name: "Joao Silva", source: "whatsapp_saved", priority: 3},
		{digits: "5521999887766", name: "Maria Souza", source: "chat", priority: 2},
		{digits: "553100001111", name: "+55∙∙∙∙∙∙11", source: "whatsapp_push", priority: 1},
	})

	if len(contacts) != 2 {
		t.Fatalf("expected 2 merged contacts, got %d (%+v)", len(contacts), contacts)
	}
	if contacts[0].Name != "Joao Silva" {
		t.Fatalf("expected saved contact priority over push name, got %+v", contacts[0])
	}

	cases := []struct {
		query    string
		wantName string
		wantOK   bool
	}{
		{"+55 11 98765-4321", "Joao Silva", true},
		{"011 98765-4321", "Joao Silva", true},
		{"(11) 8765-4321", "Joao Silva", true}, // BR missing 9th digit
		{"99988-7766", "Maria Souza", true},    // 8/9-digit fallback
		{"123", "", false},                     // too short
		{"+55 11 90000-0000", "", false},       // unknown number
	}

	for _, tc := range cases {
		got, ok := MatchCallerContact(contacts, tc.query)
		if ok != tc.wantOK {
			t.Fatalf("query=%q ok=%v, want %v (got=%+v)", tc.query, ok, tc.wantOK, got)
		}
		if ok && got.Name != tc.wantName {
			t.Fatalf("query=%q name=%q, want %q", tc.query, got.Name, tc.wantName)
		}
	}
}

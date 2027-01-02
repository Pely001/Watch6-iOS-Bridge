package whatsapp

import (
	"encoding/json"
	"errors"
	"log"
	"net/http"
	"net/url"
	"strconv"
	"strings"

	"github.com/pely001/watch6-ios-bridge/server/internal/gemini"
	"github.com/pely001/watch6-ios-bridge/server/internal/storage"
)

// Handler exposes WhatsApp multi-session REST endpoints under /api/v1/whatsapp.
type Handler struct {
	mgr         *Manager
	appStore    *storage.Store
	transcriber *gemini.Transcriber
}

// NewHandler creates a Handler bound to the WhatsApp session manager, store, and optional transcriber.
func NewHandler(mgr *Manager, appStore *storage.Store, transcriber *gemini.Transcriber) *Handler {
	return &Handler{mgr: mgr, appStore: appStore, transcriber: transcriber}
}

// RegisterRoutes registers both default-session convenience routes and explicit multi-session routes.
func (h *Handler) RegisterRoutes(mux *http.ServeMux) {
	// Multi-session management
	mux.HandleFunc("GET /api/v1/whatsapp/sessions", h.handleListSessions)
	mux.HandleFunc("GET /api/v1/whatsapp/sessions/{sessionId}/status", h.handleStatus)
	mux.HandleFunc("POST /api/v1/whatsapp/sessions/{sessionId}/pair", h.handlePair)
	mux.HandleFunc("GET /api/v1/whatsapp/sessions/{sessionId}/chats", h.handleListChats)
	mux.HandleFunc("GET /api/v1/whatsapp/sessions/{sessionId}/chats/{jid}/messages", h.handleListMessages)
	mux.HandleFunc("GET /api/v1/whatsapp/sessions/{sessionId}/contacts", h.handleListContacts)
	mux.HandleFunc("GET /api/v1/whatsapp/sessions/{sessionId}/contacts/resolve", h.handleResolveContact)
	mux.HandleFunc("POST /api/v1/whatsapp/sessions/{sessionId}/resolve", h.handleResolve)
	mux.HandleFunc("POST /api/v1/whatsapp/sessions/{sessionId}/messages", h.handleSendMessage)
	mux.HandleFunc("POST /api/v1/whatsapp/sessions/{sessionId}/messages/{messageId}/transcribe", h.handleTranscribeMessage)

	// Default-session aliases (also accept ?session=<id>)
	mux.HandleFunc("GET /api/v1/whatsapp/status", h.handleStatus)
	mux.HandleFunc("POST /api/v1/whatsapp/pair", h.handlePair)
	mux.HandleFunc("GET /api/v1/whatsapp/chats", h.handleListChats)
	mux.HandleFunc("GET /api/v1/whatsapp/chats/{jid}/messages", h.handleListMessages)
	mux.HandleFunc("GET /api/v1/whatsapp/contacts", h.handleListContacts)
	mux.HandleFunc("GET /api/v1/whatsapp/contacts/resolve", h.handleResolveContact)
	mux.HandleFunc("POST /api/v1/whatsapp/resolve", h.handleResolve)
	mux.HandleFunc("POST /api/v1/whatsapp/messages", h.handleSendMessage)
	mux.HandleFunc("POST /api/v1/whatsapp/messages/{messageId}/transcribe", h.handleTranscribeMessage)
}

func (h *Handler) resolveSessionID(r *http.Request) string {
	if id := strings.TrimSpace(r.PathValue("sessionId")); id != "" {
		return id
	}
	if id := strings.TrimSpace(r.URL.Query().Get("session")); id != "" {
		return id
	}
	return h.mgr.DefaultSessionID()
}

func (h *Handler) handleListSessions(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"defaultSessionId": h.mgr.DefaultSessionID(),
		"sessions":         h.mgr.ListStatuses(),
	})
}

func (h *Handler) handleStatus(w http.ResponseWriter, r *http.Request) {
	sess, err := h.mgr.GetSession(h.resolveSessionID(r))
	if err != nil {
		writeErr(w, http.StatusNotFound, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, sess.Status())
}

type pairRequest struct {
	Phone string `json:"phone"`
	Label string `json:"label,omitempty"`
}

func (h *Handler) handlePair(w http.ResponseWriter, r *http.Request) {
	var req pairRequest
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "json invalido")
		return
	}

	sessionID := h.resolveSessionID(r)
	sess, err := h.mgr.EnsureAndGetSession(r.Context(), sessionID, req.Label)
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}

	code, err := sess.StartPairing(r.Context(), req.Phone)
	if err != nil {
		log.Printf("[wa:%s] pairing error: %v", sessionID, err)
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}

	writeJSON(w, http.StatusOK, map[string]interface{}{
		"sessionId":   sessionID,
		"pairingCode": code,
		"instructions": "No iPhone: WhatsApp > Ajustes > Dispositivos Conectados > Conectar um dispositivo > Conectar com numero de telefone",
	})
}

func (h *Handler) handleListChats(w http.ResponseWriter, r *http.Request) {
	sessionID := h.resolveSessionID(r)
	if _, err := h.mgr.GetSession(sessionID); err != nil {
		writeErr(w, http.StatusNotFound, err.Error())
		return
	}

	limit := parseLimit(r.URL.Query().Get("limit"), 20)
	chats, err := h.appStore.ListChats(r.Context(), sessionID, limit)
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	if chats == nil {
		chats = []storage.ChatRecord{}
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"sessionId": sessionID,
		"chats":     chats,
	})
}

func (h *Handler) handleListMessages(w http.ResponseWriter, r *http.Request) {
	sessionID := h.resolveSessionID(r)
	if _, err := h.mgr.GetSession(sessionID); err != nil {
		writeErr(w, http.StatusNotFound, err.Error())
		return
	}

	rawJID := r.PathValue("jid")
	if unescaped, err := url.PathUnescape(rawJID); err == nil {
		rawJID = unescaped
	}
	rawJID = strings.TrimSpace(rawJID)
	if rawJID == "" {
		writeErr(w, http.StatusBadRequest, "jid obrigatorio")
		return
	}

	limit := parseLimit(r.URL.Query().Get("limit"), 25)
	msgs, err := h.appStore.ListMessages(r.Context(), sessionID, rawJID, limit)
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	if msgs == nil {
		msgs = []storage.MessageRecord{}
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"sessionId": sessionID,
		"jid":       rawJID,
		"messages":  msgs,
	})
}

type resolveRequest struct {
	Title    string `json:"title"`
	Subtitle string `json:"subtitle"`
	Message  string `json:"message"`
}

func (h *Handler) handleResolve(w http.ResponseWriter, r *http.Request) {
	sessionID := h.resolveSessionID(r)
	if _, err := h.mgr.GetSession(sessionID); err != nil {
		writeErr(w, http.StatusNotFound, err.Error())
		return
	}

	var req resolveRequest
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 8192)).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "json invalido")
		return
	}

	chats, err := h.appStore.ListChats(r.Context(), sessionID, 100)
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}

	res := ResolveAncsToChats(chats, req.Title, req.Subtitle, req.Message)
	log.Printf("[wa:%s] resolve title=%q subtitle=%q -> match=%s candidates=%d", sessionID, req.Title, req.Subtitle, res.Match, len(res.Candidates))
	writeJSON(w, http.StatusOK, res)
}

type sendMessageRequest struct {
	JID         string `json:"jid"`
	Text        string `json:"text"`
	ClientMsgID string `json:"clientMsgId"`
}

func (h *Handler) handleSendMessage(w http.ResponseWriter, r *http.Request) {
	sessionID := h.resolveSessionID(r)
	sess, err := h.mgr.GetSession(sessionID)
	if err != nil {
		writeErr(w, http.StatusNotFound, err.Error())
		return
	}

	var req sendMessageRequest
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 16384)).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "json invalido")
		return
	}
	req.JID = strings.TrimSpace(req.JID)
	req.Text = strings.TrimSpace(req.Text)
	req.ClientMsgID = strings.TrimSpace(req.ClientMsgID)

	if req.JID == "" || req.Text == "" {
		writeErr(w, http.StatusBadRequest, "jid e text sao obrigatorios")
		return
	}

	msgID, ts, duplicate, err := sess.SendText(r.Context(), req.JID, req.Text, req.ClientMsgID)
	if err != nil {
		writeErr(w, http.StatusBadGateway, err.Error())
		return
	}

	writeJSON(w, http.StatusOK, map[string]interface{}{
		"sessionId": sessionID,
		"id":        msgID,
		"timestamp": ts,
		"duplicate": duplicate,
	})
}

func (h *Handler) handleListContacts(w http.ResponseWriter, r *http.Request) {
	sessionID, contacts, err := h.loadSessionContacts(r)
	if err != nil {
		writeErr(w, http.StatusNotFound, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"sessionId": sessionID,
		"count":     len(contacts),
		"contacts":  contacts,
	})
}

func (h *Handler) handleResolveContact(w http.ResponseWriter, r *http.Request) {
	sessionID, contacts, err := h.loadSessionContacts(r)
	if err != nil {
		writeErr(w, http.StatusNotFound, err.Error())
		return
	}
	query := strings.TrimSpace(r.URL.Query().Get("q"))
	if query == "" {
		writeErr(w, http.StatusBadRequest, "parametro q obrigatorio")
		return
	}
	contact, ok := MatchCallerContact(contacts, query)
	if !ok {
		writeJSON(w, http.StatusOK, map[string]interface{}{
			"sessionId": sessionID,
			"matched":   false,
		})
		return
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"sessionId": sessionID,
		"matched":   true,
		"contact":   contact,
	})
}

func (h *Handler) loadSessionContacts(r *http.Request) (string, []CallerContact, error) {
	sessionID := h.resolveSessionID(r)
	sess, err := h.mgr.GetSession(sessionID)
	if err != nil {
		return "", nil, err
	}
	chats, err := h.appStore.ListChats(r.Context(), sessionID, 500)
	if err != nil {
		return "", nil, err
	}
	contacts, err := sess.ListCallerContacts(r.Context(), chats)
	if err != nil {
		return "", nil, err
	}
	return sessionID, contacts, nil
}

func (h *Handler) handleTranscribeMessage(w http.ResponseWriter, r *http.Request) {
	sessionID := h.resolveSessionID(r)
	sess, err := h.mgr.GetSession(sessionID)
	if err != nil {
		writeErr(w, http.StatusNotFound, err.Error())
		return
	}

	rawID := r.PathValue("messageId")
	if unescaped, unescErr := url.PathUnescape(rawID); unescErr == nil {
		rawID = unescaped
	}
	messageID := strings.TrimSpace(rawID)
	if messageID == "" {
		writeErr(w, http.StatusBadRequest, "messageId obrigatorio")
		return
	}

	transcript, cached, err := sess.TranscribeAudioMessage(r.Context(), messageID, h.transcriber)
	if err != nil {
		log.Printf("[wa:%s] transcribe msg=%s error: %v", sessionID, messageID, err)
		writeErr(w, transcriptionErrorStatus(err), err.Error())
		return
	}

	writeJSON(w, http.StatusOK, map[string]interface{}{
		"sessionId":  sessionID,
		"id":         messageID,
		"transcript": transcript,
		"cached":     cached,
	})
}

func transcriptionErrorStatus(err error) int {
	switch {
	case errors.Is(err, ErrMessageNotFound):
		return http.StatusNotFound
	case errors.Is(err, ErrMessageNotAudio):
		return http.StatusBadRequest
	case errors.Is(err, ErrAudioMetaMissing):
		return http.StatusUnprocessableEntity
	case errors.Is(err, gemini.ErrAudioTooLarge):
		return http.StatusRequestEntityTooLarge
	case errors.Is(err, gemini.ErrNotConfigured), errors.Is(err, ErrSessionNotConnected):
		return http.StatusServiceUnavailable
	default:
		return http.StatusBadGateway
	}
}

func parseLimit(raw string, fallback int) int {
	if raw == "" {
		return fallback
	}
	v, err := strconv.Atoi(raw)
	if err != nil || v <= 0 {
		return fallback
	}
	if v > 100 {
		return 100
	}
	return v
}

func writeJSON(w http.ResponseWriter, code int, payload interface{}) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(payload)
}

func writeErr(w http.ResponseWriter, code int, message string) {
	writeJSON(w, code, map[string]string{"error": message})
}

package telegram

import (
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"
	"net/url"
	"strconv"
	"strings"

	"github.com/pely001/watch6-ios-bridge/server/internal/gemini"
)

// Handler exposes Telegram REST endpoints under /api/v1/telegram using the same
// JSON contract as the WhatsApp module for chats, messages, resolve, and send.
type Handler struct {
	svc         *Service
	transcriber *gemini.Transcriber
}

// NewHandler creates a Handler bound to the Telegram Service and optional Gemini transcriber.
func NewHandler(svc *Service, transcriber *gemini.Transcriber) *Handler {
	return &Handler{svc: svc, transcriber: transcriber}
}

// RegisterRoutes attaches Telegram endpoints to the protected API mux.
func (h *Handler) RegisterRoutes(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/telegram/status", h.handleStatus)
	mux.HandleFunc("POST /api/v1/telegram/auth/send-code", h.handleSendCode)
	mux.HandleFunc("POST /api/v1/telegram/auth/verify", h.handleVerify)
	mux.HandleFunc("GET /api/v1/telegram/chats", h.handleListChats)
	mux.HandleFunc("GET /api/v1/telegram/chats/{jid}/messages", h.handleListMessages)
	mux.HandleFunc("POST /api/v1/telegram/resolve", h.handleResolve)
	mux.HandleFunc("POST /api/v1/telegram/messages", h.handleSendMessage)
	mux.HandleFunc("POST /api/v1/telegram/messages/{messageId}/transcribe", h.handleTranscribeMessage)
	mux.HandleFunc("POST /api/v1/telegram/chats/{jid}/messages/{messageId}/transcribe", h.handleTranscribeMessage)
}

func (h *Handler) handleStatus(w http.ResponseWriter, r *http.Request) {
	st := h.svc.Status()
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"sessionId": "default",
		"label":     "Telegram",
		"state":     st.State,
		"phone":     st.Phone,
		"username":  st.Username,
		"firstName": st.FirstName,
		"lastError": st.LastError,
	})
}

type sendCodeRequest struct {
	Phone string `json:"phone"`
}

func (h *Handler) handleSendCode(w http.ResponseWriter, r *http.Request) {
	var req sendCodeRequest
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "json invalido")
		return
	}
	if err := h.svc.SendCode(r.Context(), req.Phone); err != nil {
		log.Printf("[tg] send-code error: %v", err)
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"state": StateWaitingCode,
	})
}

type verifyRequest struct {
	Code     string `json:"code"`
	Password string `json:"password,omitempty"`
}

func (h *Handler) handleVerify(w http.ResponseWriter, r *http.Request) {
	var req verifyRequest
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "json invalido")
		return
	}
	needsPassword, err := h.svc.VerifyCode(r.Context(), req.Code, req.Password)
	if err != nil {
		log.Printf("[tg] verify error: %v", err)
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	if needsPassword {
		writeJSON(w, http.StatusOK, map[string]interface{}{
			"state":         StateWaitingPassword,
			"needsPassword": true,
		})
		return
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"state":         StateConnected,
		"needsPassword": false,
	})
}

func (h *Handler) handleListChats(w http.ResponseWriter, r *http.Request) {
	limit := parseLimit(r.URL.Query().Get("limit"), 15)
	chats, err := h.svc.ListChats(r.Context(), limit)
	if err != nil {
		writeErr(w, http.StatusBadGateway, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"sessionId": "default",
		"chats":     chats,
	})
}

func (h *Handler) handleListMessages(w http.ResponseWriter, r *http.Request) {
	rawID := r.PathValue("jid")
	if unescaped, err := url.PathUnescape(rawID); err == nil {
		rawID = unescaped
	}
	rawID = strings.TrimSpace(rawID)
	if rawID == "" {
		writeErr(w, http.StatusBadRequest, "chat id obrigatorio")
		return
	}

	limit := parseLimit(r.URL.Query().Get("limit"), 20)
	msgs, err := h.svc.ListMessages(r.Context(), rawID, limit)
	if err != nil {
		writeErr(w, http.StatusBadGateway, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"sessionId": "default",
		"jid":       rawID,
		"messages":  msgs,
	})
}

type resolveRequest struct {
	Title    string `json:"title"`
	Subtitle string `json:"subtitle"`
	Message  string `json:"message"`
}

func (h *Handler) handleResolve(w http.ResponseWriter, r *http.Request) {
	var req resolveRequest
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 8192)).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "json invalido")
		return
	}
	res, err := h.svc.ResolveAncs(r.Context(), req.Title, req.Subtitle, req.Message)
	if err != nil {
		writeErr(w, http.StatusBadGateway, err.Error())
		return
	}
	log.Printf("[tg] resolve title=%q subtitle=%q -> match=%s candidates=%d", req.Title, req.Subtitle, res.Match, len(res.Candidates))
	writeJSON(w, http.StatusOK, res)
}

type sendMessageRequest struct {
	JID         string `json:"jid"`
	Text        string `json:"text"`
	ClientMsgID string `json:"clientMsgId"`
}

func (h *Handler) handleSendMessage(w http.ResponseWriter, r *http.Request) {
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

	msgID, ts, duplicate, err := h.svc.SendText(r.Context(), req.JID, req.Text, req.ClientMsgID)
	if err != nil {
		writeErr(w, http.StatusBadGateway, err.Error())
		return
	}

	writeJSON(w, http.StatusOK, map[string]interface{}{
		"sessionId": "default",
		"id":        msgID,
		"timestamp": ts,
		"duplicate": duplicate,
	})
}

type transcribeRequest struct {
	JID string `json:"jid"`
}

func (h *Handler) handleTranscribeMessage(w http.ResponseWriter, r *http.Request) {
	rawID := r.PathValue("messageId")
	if unescaped, err := url.PathUnescape(rawID); err == nil {
		rawID = unescaped
	}
	messageID := strings.TrimSpace(rawID)
	if messageID == "" {
		writeErr(w, http.StatusBadRequest, "messageId obrigatorio")
		return
	}

	chatID := strings.TrimSpace(r.PathValue("jid"))
	if unescaped, err := url.PathUnescape(chatID); err == nil {
		chatID = strings.TrimSpace(unescaped)
	}
	if chatID == "" {
		chatID = strings.TrimSpace(r.URL.Query().Get("jid"))
	}
	if chatID == "" && r.Body != nil {
		var req transcribeRequest
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&req); err != nil && !errors.Is(err, io.EOF) {
			writeErr(w, http.StatusBadRequest, "json invalido")
			return
		}
		chatID = strings.TrimSpace(req.JID)
	}

	transcript, cached, err := h.svc.TranscribeMessage(r.Context(), chatID, messageID, h.transcriber)
	if err != nil {
		log.Printf("[tg] transcribe chat=%s msg=%s error: %v", chatID, messageID, err)
		writeErr(w, transcriptionErrorStatus(err), err.Error())
		return
	}

	writeJSON(w, http.StatusOK, map[string]interface{}{
		"sessionId":  "default",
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
	case errors.Is(err, gemini.ErrAudioTooLarge):
		return http.StatusRequestEntityTooLarge
	case errors.Is(err, gemini.ErrNotConfigured), errors.Is(err, ErrNotConnected):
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
	if v > 80 {
		return 80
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

package telegram

import (
	"encoding/json"
	"log"
	"net/http"
	"net/url"
	"strconv"
	"strings"
)

// Handler exposes Telegram REST endpoints under /api/v1/telegram using the same
// JSON contract as the WhatsApp module for chats, messages, resolve, and send.
type Handler struct {
	svc *Service
}

// NewHandler creates a Handler bound to the Telegram Service.
func NewHandler(svc *Service) *Handler {
	return &Handler{svc: svc}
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

package whatsapp

import (
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"log"
	"strings"
	"sync"
	"time"

	"github.com/pely001/watch6-ios-bridge/server/internal/gemini"
	"github.com/pely001/watch6-ios-bridge/server/internal/storage"
	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/store/sqlstore"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	waLog "go.mau.fi/whatsmeow/util/log"
	"google.golang.org/protobuf/proto"
)

// SessionState represents the runtime lifecycle of a WhatsApp linked device.
type SessionState string

const (
	StateDisconnected SessionState = "disconnected"
	StateConnecting   SessionState = "connecting"
	StateNeedsPairing SessionState = "needs_pairing"
	StateConnected    SessionState = "connected"
	StateLoggedOut    SessionState = "logged_out"
)

// SessionStatus summarizes a single WhatsApp session for API consumers.
type SessionStatus struct {
	SessionID   string       `json:"sessionId"`
	Label       string       `json:"label"`
	State       SessionState `json:"state"`
	PhoneJID    string       `json:"phoneJid,omitempty"`
	PushName    string       `json:"pushName,omitempty"`
	PairingCode string       `json:"pairingCode,omitempty"`
	LastError   string       `json:"lastError,omitempty"`
	UptimeSec   int64        `json:"uptimeSec"`
}

// Session wraps a whatsmeow.Client and persists chats/messages into storage.Store.
type Session struct {
	id         string
	label      string
	appStore   *storage.Store
	waStore    *sqlstore.Container
	logLevel   string
	createdAt  time.Time

	mu          sync.RWMutex
	client      *whatsmeow.Client
	device      *store.Device
	state       SessionState
	pairingCode string
	lastError   string
	connectedAt time.Time
	qrReady     chan struct{}

	transcribeMu       sync.Mutex
	transcribeInFlight map[string]*transcribeCall
}

var (
	// ErrMessageNotFound indicates the target message is not in the local cache.
	ErrMessageNotFound = errors.New("mensagem nao encontrada")
	// ErrMessageNotAudio indicates transcription was requested for a non-audio message.
	ErrMessageNotAudio = errors.New("mensagem nao e um audio")
	// ErrAudioMetaMissing indicates the audio lacks WhatsApp media descriptors (e.g. synced before upgrade).
	ErrAudioMetaMissing = errors.New("audio sem metadados para download")
	// ErrSessionNotConnected indicates WhatsApp is offline and cannot fetch remote audio.
	ErrSessionNotConnected = errors.New("sessao WhatsApp desconectada")
)

type transcribeCall struct {
	done       chan struct{}
	transcript string
	err        error
}

func newSession(
	ctx context.Context,
	rec storage.SessionRecord,
	appStore *storage.Store,
	waStore *sqlstore.Container,
	logLevel string,
) (*Session, error) {
	s := &Session{
		id:                 rec.SessionID,
		label:              rec.Label,
		appStore:           appStore,
		waStore:            waStore,
		logLevel:           logLevel,
		createdAt:          time.Now(),
		state:              StateDisconnected,
		transcribeInFlight: make(map[string]*transcribeCall),
	}

	var dev *store.Device
	var err error
	if rec.DeviceJID != "" {
		parsed, parseErr := types.ParseJID(rec.DeviceJID)
		if parseErr == nil {
			dev, err = waStore.GetDevice(ctx, parsed)
			if err != nil {
				return nil, fmt.Errorf("load device %s: %w", rec.DeviceJID, err)
			}
		}
	}
	if dev == nil && rec.SessionID == "default" {
		dev, err = waStore.GetFirstDevice(ctx)
		if err != nil {
			return nil, fmt.Errorf("get first device: %w", err)
		}
	}
	if dev == nil {
		dev = waStore.NewDevice()
	}

	s.bindDevice(dev)
	return s, nil
}

func (s *Session) bindDevice(dev *store.Device) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.device = dev
	clientLog := waLog.Stdout("WA/"+s.id, s.logLevel, true)
	client := whatsmeow.NewClient(dev, clientLog)
	client.AddEventHandler(s.handleEvent)
	s.client = client
	if dev.ID == nil {
		s.state = StateNeedsPairing
	} else {
		s.state = StateDisconnected
	}
}

// Start connects an already-paired session, or optionally begins 8-digit phone pairing.
func (s *Session) Start(ctx context.Context, autoPairPhone string) {
	s.mu.RLock()
	hasID := s.device != nil && s.device.ID != nil
	client := s.client
	s.mu.RUnlock()

	if hasID {
		s.setState(StateConnecting, "")
		if err := client.Connect(); err != nil {
			s.setError(fmt.Sprintf("connect error: %v", err))
			log.Printf("[wa:%s] connect failed: %v", s.id, err)
		}
		return
	}

	if autoPairPhone != "" {
		code, err := s.StartPairing(ctx, autoPairPhone)
		if err != nil {
			log.Printf("[wa:%s] auto-pair failed: %v", s.id, err)
			return
		}
		log.Printf("==================================================")
		log.Printf("[wa:%s] CODIGO DE PAREAMENTO WHATSAPP (8 DIGITOS): %s", s.id, code)
		log.Printf("No iPhone: WhatsApp > Ajustes > Dispositivos Conectados > Conectar um dispositivo > Conectar com numero de telefone")
		log.Printf("==================================================")
	}
}

// StartPairing connects to WhatsApp and generates an 8-digit pairing code for the given phone number.
func (s *Session) StartPairing(ctx context.Context, rawPhone string) (string, error) {
	phone := extractDigits(rawPhone)
	if len(phone) < 10 {
		return "", fmt.Errorf("numero invalido: informe DDI + DDD + numero (ex: 5511999999999)")
	}

	s.mu.Lock()
	if s.device != nil && s.device.ID != nil && s.client.IsLoggedIn() {
		s.mu.Unlock()
		return "", fmt.Errorf("sessao '%s' ja esta conectada", s.id)
	}
	if s.state == StateLoggedOut {
		dev := s.waStore.NewDevice()
		s.device = dev
		clientLog := waLog.Stdout("WA/"+s.id, s.logLevel, true)
		s.client = whatsmeow.NewClient(dev, clientLog)
		s.client.AddEventHandler(s.handleEvent)
	}
	if s.client.IsConnected() {
		s.client.Disconnect()
	}
	s.qrReady = make(chan struct{})
	qrReady := s.qrReady
	client := s.client
	s.state = StateConnecting
	s.pairingCode = ""
	s.lastError = ""
	s.mu.Unlock()

	if err := client.Connect(); err != nil {
		s.setError(err.Error())
		return "", fmt.Errorf("connect before pairing: %w", err)
	}

	select {
	case <-qrReady:
	case <-time.After(10 * time.Second):
		// Fallback if QR event raced or took slightly longer
	case <-ctx.Done():
		return "", ctx.Err()
	}

	code, err := client.PairPhone(
		ctx,
		phone,
		true,
		whatsmeow.PairClientChrome,
		"Chrome (Linux)",
	)
	if err != nil {
		s.setError(err.Error())
		return "", fmt.Errorf("pair phone: %w", err)
	}

	s.mu.Lock()
	s.pairingCode = code
	s.state = StateNeedsPairing
	s.lastError = ""
	s.mu.Unlock()

	return code, nil
}

// Stop disconnects the WhatsApp client cleanly.
func (s *Session) Stop() {
	s.mu.RLock()
	client := s.client
	s.mu.RUnlock()
	if client != nil {
		client.Disconnect()
	}
}

// Status returns a thread-safe snapshot of the session status.
func (s *Session) Status() SessionStatus {
	s.mu.RLock()
	defer s.mu.RUnlock()

	var phoneJID, pushName string
	if s.device != nil && s.device.ID != nil {
		phoneJID = s.device.ID.ToNonAD().String()
		pushName = s.device.PushName
	}
	var uptime int64
	if !s.connectedAt.IsZero() && s.state == StateConnected {
		uptime = int64(time.Since(s.connectedAt).Seconds())
	}

	return SessionStatus{
		SessionID:   s.id,
		Label:       s.label,
		State:       s.state,
		PhoneJID:    phoneJID,
		PushName:    pushName,
		PairingCode: s.pairingCode,
		LastError:   s.lastError,
		UptimeSec:   uptime,
	}
}

// SendText sends a text message to targetJID and caches it locally.
func (s *Session) SendText(ctx context.Context, rawJID, text, clientMsgID string) (string, int64, bool, error) {
	if existingID, existingTS, found, err := s.appStore.LookupIdempotency(ctx, s.id, clientMsgID); err != nil {
		return "", 0, false, err
	} else if found {
		return existingID, existingTS, true, nil
	}

	targetJID, err := types.ParseJID(strings.TrimSpace(rawJID))
	if err != nil {
		return "", 0, false, fmt.Errorf("jid invalido: %w", err)
	}

	s.mu.RLock()
	client := s.client
	state := s.state
	s.mu.RUnlock()

	if client == nil || state != StateConnected {
		return "", 0, false, fmt.Errorf("sessao whatsapp '%s' nao esta conectada (estado: %s)", s.id, state)
	}

	msg := &waE2E.Message{
		Conversation: proto.String(text),
	}
	resp, err := client.SendMessage(ctx, targetJID, msg)
	if err != nil {
		return "", 0, false, fmt.Errorf("send message: %w", err)
	}

	ts := resp.Timestamp.Unix()
	if ts <= 0 {
		ts = time.Now().Unix()
	}

	chatJID := targetJID.ToNonAD().String()
	_ = s.appStore.SaveMessage(ctx, storage.MessageRecord{
		SessionID:  s.id,
		ID:         resp.ID,
		ChatJID:    chatJID,
		SenderJID:  s.selfJID(),
		SenderName: "Você",
		FromMe:     true,
		MsgType:    "text",
		Body:       text,
		Timestamp:  ts,
		Status:     1,
	})
	_ = s.appStore.UpsertChat(ctx, storage.ChatRecord{
		SessionID:          s.id,
		JID:                chatJID,
		Name:               s.resolveChatDisplayName(ctx, targetJID),
		IsGroup:            targetJID.Server == types.GroupServer,
		UnreadCount:        0,
		LastMessagePreview: text,
		LastTimestamp:      ts,
	})
	_ = s.appStore.SaveIdempotency(ctx, s.id, clientMsgID, resp.ID, ts)

	return resp.ID, ts, false, nil
}

func (s *Session) selfJID() string {
	s.mu.RLock()
	defer s.mu.RUnlock()
	if s.device != nil && s.device.ID != nil {
		return s.device.ID.ToNonAD().String()
	}
	return ""
}

func (s *Session) setState(state SessionState, errMsg string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.state = state
	s.lastError = errMsg
	if state == StateConnected {
		s.pairingCode = ""
		s.connectedAt = time.Now()
	}
}

func (s *Session) setError(errMsg string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.lastError = errMsg
	if s.device == nil || s.device.ID == nil {
		s.state = StateNeedsPairing
	} else {
		s.state = StateDisconnected
	}
}

func (s *Session) handleEvent(rawEvt interface{}) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	switch evt := rawEvt.(type) {
	case *events.QR:
		s.mu.Lock()
		if s.qrReady != nil {
			select {
			case <-s.qrReady:
			default:
				close(s.qrReady)
			}
		}
		s.mu.Unlock()

	case *events.Connected:
		s.setState(StateConnected, "")
		if jid := s.selfJID(); jid != "" {
			_ = s.appStore.UpdateSessionDeviceJID(ctx, s.id, jid)
		}
		go s.syncDirectoryNames()

	case *events.Disconnected:
		s.mu.Lock()
		if s.state != StateLoggedOut {
			if s.device == nil || s.device.ID == nil {
				s.state = StateNeedsPairing
			} else {
				s.state = StateDisconnected
			}
		}
		s.mu.Unlock()

	case *events.LoggedOut:
		s.mu.Lock()
		s.state = StateLoggedOut
		s.lastError = fmt.Sprintf("sessao desconectada pelo telefone (%s)", evt.Reason)
		s.pairingCode = ""
		s.mu.Unlock()
		_ = s.appStore.UpdateSessionDeviceJID(ctx, s.id, "")
		log.Printf("[wa:%s] logged out: %v", s.id, evt.Reason)

	case *events.Message:
		if evt.Info.IsFromMe && evt.Info.Chat.Server == types.BroadcastServer {
			return
		}
		if evt.Info.Chat.String() == "status@broadcast" || evt.Info.Chat.Server == types.NewsletterServer {
			return
		}
		msgType, body, mediaMeta := extractMessageDetails(evt.Message)
		if body == "" {
			return
		}
		chatJID := evt.Info.Chat.ToNonAD()
		chatJIDStr := chatJID.String()
		ts := evt.Info.Timestamp.Unix()
		if ts <= 0 {
			ts = time.Now().Unix()
		}
		senderName := strings.TrimSpace(evt.Info.PushName)
		if evt.Info.IsFromMe {
			senderName = "Você"
		} else if senderName == "" {
			senderName = s.resolveContactName(ctx, evt.Info.Sender.ToNonAD())
		}

		chatName := s.resolveChatDisplayName(ctx, chatJID)
		if chatName == chatJIDStr && !evt.Info.IsGroup && !evt.Info.IsFromMe && senderName != "" {
			chatName = senderName
		}

		_ = s.appStore.SaveMessage(ctx, storage.MessageRecord{
			SessionID:  s.id,
			ID:         evt.Info.ID,
			ChatJID:    chatJIDStr,
			SenderJID:  evt.Info.Sender.ToNonAD().String(),
			SenderName: senderName,
			FromMe:     evt.Info.IsFromMe,
			MsgType:    msgType,
			Body:       body,
			Timestamp:  ts,
			MediaMeta:  mediaMeta,
		})

		unread := -1
		if evt.Info.IsFromMe {
			unread = 0
		}
		_ = s.appStore.UpsertChat(ctx, storage.ChatRecord{
			SessionID:          s.id,
			JID:                chatJIDStr,
			Name:               chatName,
			IsGroup:            evt.Info.IsGroup,
			UnreadCount:        unread,
			LastMessagePreview: body,
			LastTimestamp:      ts,
		})
		if !evt.Info.IsFromMe {
			_ = s.appStore.IncrementUnread(ctx, s.id, chatJIDStr, 1)
		}

	case *events.Receipt:
		if evt.Type == types.ReceiptTypeReadSelf {
			_ = s.appStore.ClearUnread(ctx, s.id, evt.Chat.ToNonAD().String())
			return
		}
		ids := make([]string, 0, len(evt.MessageIDs))
		for _, id := range evt.MessageIDs {
			ids = append(ids, string(id))
		}
		switch evt.Type {
		case types.ReceiptTypeDelivered:
			_ = s.appStore.UpdateMessagesStatus(ctx, s.id, ids, 2)
		case types.ReceiptTypeRead, types.ReceiptTypePlayed:
			_ = s.appStore.UpdateMessagesStatus(ctx, s.id, ids, 3)
		}

	case *events.HistorySync:
		s.handleHistorySync(ctx, evt)
		go s.syncDirectoryNames()
	}
}

func (s *Session) handleHistorySync(ctx context.Context, evt *events.HistorySync) {
	if evt.Data == nil {
		return
	}
	pushNameByJID := make(map[string]string)
	for _, pn := range evt.Data.GetPushnames() {
		if name := firstUsableName(pn.GetPushname()); name != "" && pn.GetID() != "" {
			if jid, err := types.ParseJID(pn.GetID()); err == nil {
				pushNameByJID[jid.ToNonAD().String()] = name
			}
		}
	}

	for _, conv := range evt.Data.GetConversations() {
		rawID := strings.TrimSpace(conv.GetID())
		if rawID == "" || rawID == "status@broadcast" {
			continue
		}
		jid, err := types.ParseJID(rawID)
		if err != nil {
			continue
		}
		chatJID := jid.ToNonAD()
		if chatJID.Server == types.NewsletterServer || chatJID.Server == types.BroadcastServer {
			continue
		}
		chatJIDStr := chatJID.String()
		isGroup := chatJID.Server == types.GroupServer

		name := firstUsableName(conv.GetDisplayName(), conv.GetName(), pushNameByJID[chatJIDStr])
		if name == "" {
			name = s.resolveChatDisplayName(ctx, chatJID)
		}

		var latestPreview string
		var latestTS int64 = int64(conv.GetConversationTimestamp())
		var fallbackSenderName string

		msgs := conv.GetMessages()
		for _, item := range msgs {
			wmi := item.GetMessage()
			if wmi == nil || wmi.GetKey() == nil || wmi.GetMessage() == nil {
				continue
			}
			msgID := wmi.GetKey().GetID()
			if msgID == "" {
				continue
			}
			msgType, body, mediaMeta := extractMessageDetails(wmi.GetMessage())
			if body == "" {
				continue
			}
			fromMe := wmi.GetKey().GetFromMe()
			ts := int64(wmi.GetMessageTimestamp())
			senderName := firstUsableName(wmi.GetPushName())
			if fromMe {
				senderName = "Você"
			} else if senderName != "" && !isGroup {
				fallbackSenderName = senderName
			}
			senderJID := wmi.GetKey().GetParticipant()
			if senderJID == "" && !fromMe {
				senderJID = chatJIDStr
			}
			_ = s.appStore.SaveMessage(ctx, storage.MessageRecord{
				SessionID:  s.id,
				ID:         msgID,
				ChatJID:    chatJIDStr,
				SenderJID:  senderJID,
				SenderName: senderName,
				FromMe:     fromMe,
				MsgType:    msgType,
				Body:       body,
				Timestamp:  ts,
				Status:     2,
				MediaMeta:  mediaMeta,
			})
			if ts >= latestTS {
				latestTS = ts
				latestPreview = body
			}
		}

		if (name == "" || name == chatJID.User || name == chatJIDStr) && fallbackSenderName != "" && !isGroup {
			name = fallbackSenderName
		}

		_ = s.appStore.UpsertChat(ctx, storage.ChatRecord{
			SessionID:          s.id,
			JID:                chatJIDStr,
			Name:               name,
			IsGroup:            isGroup,
			UnreadCount:        int(conv.GetUnreadCount()),
			LastMessagePreview: latestPreview,
			LastTimestamp:      latestTS,
		})
	}
}

func (s *Session) syncDirectoryNames() {
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()

	s.mu.RLock()
	client := s.client
	device := s.device
	s.mu.RUnlock()
	if client == nil || device == nil {
		return
	}

	groupNames := make(map[string]string)
	if groups, err := client.GetJoinedGroups(ctx); err == nil {
		for _, g := range groups {
			if name := firstUsableName(g.GroupName.Name); name != "" {
				groupNames[g.JID.ToNonAD().String()] = name
			}
		}
	}

	chats, err := s.appStore.ListChats(ctx, s.id, 500)
	if err != nil {
		return
	}
	senderFallback, _ := s.appStore.ListLatestIncomingSenderNames(ctx, s.id)

	updated := 0
	for _, ch := range chats {
		if ch.IsGroup {
			if gName := groupNames[ch.JID]; gName != "" && gName != ch.Name {
				_ = s.appStore.UpdateChatName(ctx, s.id, ch.JID, gName)
				updated++
			}
			continue
		}

		parsed, parseErr := types.ParseJID(ch.JID)
		if parseErr != nil {
			continue
		}

		resolved := s.resolveChatDisplayName(ctx, parsed)
		if resolved == "" || resolved == parsed.User || resolved == ch.JID || strings.HasPrefix(resolved, "+") {
			if fb := firstUsableName(senderFallback[ch.JID]); fb != "" {
				resolved = fb
			}
		}

		needsUpdate := !isUsableName(ch.Name) ||
			isNumericOnly(ch.Name) ||
			ch.Name == ch.JID ||
			(resolved != "" && !strings.HasPrefix(resolved, "+") && resolved != ch.Name)

		if needsUpdate && resolved != "" && resolved != ch.Name {
			_ = s.appStore.UpdateChatName(ctx, s.id, ch.JID, resolved)
			updated++
		}
	}
	log.Printf("[wa:%s] directory name sync checked=%d updated=%d", s.id, len(chats), updated)
}

func (s *Session) resolveChatDisplayName(ctx context.Context, jid types.JID) string {
	s.mu.RLock()
	client := s.client
	device := s.device
	s.mu.RUnlock()

	nonAD := jid.ToNonAD()
	if nonAD.Server == types.GroupServer && client != nil {
		if info, err := client.GetGroupInfo(ctx, nonAD); err == nil && isUsableName(info.Name) {
			return strings.TrimSpace(info.Name)
		}
	} else if device != nil {
		alt, altErr := device.GetAltJID(ctx, nonAD)
		hasAlt := altErr == nil && !alt.IsEmpty()
		altNonAD := alt.ToNonAD()

		// 1. Prefer saved address-book names (FullName/BusinessName/FirstName) across JID and alt PN/LID.
		if name := lookupSavedName(ctx, device, nonAD); name != "" {
			return name
		}
		if hasAlt {
			if name := lookupSavedName(ctx, device, altNonAD); name != "" {
				return name
			}
		}

		// 2. Fallback to PushName across JID and alt PN/LID.
		if name := lookupPushName(ctx, device, nonAD); name != "" {
			return name
		}
		if hasAlt {
			if name := lookupPushName(ctx, device, altNonAD); name != "" {
				return name
			}
			if altNonAD.Server == types.DefaultUserServer && altNonAD.User != "" {
				return "+" + altNonAD.User
			}
		}
	}
	if nonAD.Server == types.DefaultUserServer && nonAD.User != "" {
		return "+" + nonAD.User
	}
	if nonAD.User != "" {
		return nonAD.User
	}
	return nonAD.String()
}

func (s *Session) resolveContactName(ctx context.Context, jid types.JID) string {
	s.mu.RLock()
	device := s.device
	s.mu.RUnlock()
	if device != nil {
		if name := lookupContactName(ctx, device, jid); name != "" {
			return name
		}
		if alt, err := device.GetAltJID(ctx, jid); err == nil && !alt.IsEmpty() {
			if name := lookupContactName(ctx, device, alt.ToNonAD()); name != "" {
				return name
			}
		}
	}
	return jid.User
}

func lookupSavedName(ctx context.Context, device *store.Device, jid types.JID) string {
	info, err := device.Contacts.GetContact(ctx, jid)
	if err != nil || !info.Found {
		return ""
	}
	return firstUsableName(info.FullName, info.BusinessName, info.FirstName)
}

func lookupPushName(ctx context.Context, device *store.Device, jid types.JID) string {
	info, err := device.Contacts.GetContact(ctx, jid)
	if err != nil || !info.Found {
		return ""
	}
	return firstUsableName(info.PushName)
}

func lookupContactName(ctx context.Context, device *store.Device, jid types.JID) string {
	if saved := lookupSavedName(ctx, device, jid); saved != "" {
		return saved
	}
	return lookupPushName(ctx, device, jid)
}

func isUsableName(v string) bool {
	t := strings.TrimSpace(v)
	if t == "" {
		return false
	}
	// WhatsApp redacts privacy-masked contacts with bullet/dot placeholders like "+55∙∙∙∙∙∙∙∙77".
	if strings.ContainsAny(t, "∙•*") {
		return false
	}
	return true
}

func firstUsableName(values ...string) string {
	for _, v := range values {
		if isUsableName(v) {
			return strings.TrimSpace(v)
		}
	}
	return ""
}

func isNumericOnly(s string) bool {
	if s == "" {
		return false
	}
	for _, r := range s {
		if (r < '0' || r > '9') && r != '+' && r != '-' && r != ' ' {
			return false
		}
	}
	return true
}

func extractMessageContent(msg *waE2E.Message) (string, string) {
	msgType, body, _ := extractMessageDetails(msg)
	return msgType, body
}

func extractMessageDetails(msg *waE2E.Message) (string, string, string) {
	if msg == nil {
		return "", "", ""
	}
	if c := strings.TrimSpace(msg.GetConversation()); c != "" {
		return "text", c, ""
	}
	if ext := msg.GetExtendedTextMessage(); ext != nil {
		if t := strings.TrimSpace(ext.GetText()); t != "" {
			return "text", t, ""
		}
	}
	if img := msg.GetImageMessage(); img != nil {
		if cap := strings.TrimSpace(img.GetCaption()); cap != "" {
			return "image", "[Imagem] " + cap, ""
		}
		return "image", "[Imagem]", ""
	}
	if vid := msg.GetVideoMessage(); vid != nil {
		if cap := strings.TrimSpace(vid.GetCaption()); cap != "" {
			return "video", "[Vídeo] " + cap, ""
		}
		return "video", "[Vídeo]", ""
	}
	if aud := msg.GetAudioMessage(); aud != nil {
		body := "[Áudio]"
		if sec := aud.GetSeconds(); sec > 0 {
			body = fmt.Sprintf("[Áudio %d:%02d]", sec/60, sec%60)
		}
		return "audio", body, encodeAudioMeta(aud)
	}
	if doc := msg.GetDocumentMessage(); doc != nil {
		if fn := strings.TrimSpace(doc.GetFileName()); fn != "" {
			return "document", "[Documento: " + fn + "]", ""
		}
		return "document", "[Documento]", ""
	}
	if msg.GetStickerMessage() != nil {
		return "sticker", "[Figurinha]", ""
	}
	if loc := msg.GetLocationMessage(); loc != nil {
		if name := strings.TrimSpace(loc.GetName()); name != "" {
			return "location", "[Localização: " + name + "]", ""
		}
		return "location", "[Localização]", ""
	}
	if msg.GetContactMessage() != nil {
		return "contact", "[Contato]", ""
	}
	return "", "", ""
}

// TranscribeAudioMessage downloads an audio message on demand, transcribes it with Gemini, and caches the result.
func (s *Session) TranscribeAudioMessage(ctx context.Context, messageID string, transcriber *gemini.Transcriber) (string, bool, error) {
	rec, found, err := s.appStore.GetMessageForTranscription(ctx, s.id, messageID)
	if err != nil {
		return "", false, err
	}
	if !found {
		return "", false, ErrMessageNotFound
	}
	if clean := strings.TrimSpace(rec.Transcript); clean != "" {
		return clean, true, nil
	}
	if rec.MsgType != "audio" {
		return "", false, ErrMessageNotAudio
	}
	if strings.TrimSpace(rec.MediaMeta) == "" {
		return "", false, ErrAudioMetaMissing
	}
	if transcriber == nil || !transcriber.Configured() {
		return "", false, gemini.ErrNotConfigured
	}

	s.transcribeMu.Lock()
	if call, active := s.transcribeInFlight[messageID]; active {
		s.transcribeMu.Unlock()
		select {
		case <-call.done:
			if call.err != nil {
				return "", false, call.err
			}
			return call.transcript, true, nil
		case <-ctx.Done():
			return "", false, ctx.Err()
		}
	}
	call := &transcribeCall{done: make(chan struct{})}
	s.transcribeInFlight[messageID] = call
	s.transcribeMu.Unlock()

	go func() {
		defer func() {
			close(call.done)
			s.transcribeMu.Lock()
			delete(s.transcribeInFlight, messageID)
			s.transcribeMu.Unlock()
		}()

		workCtx, cancel := context.WithTimeout(context.Background(), 50*time.Second)
		defer cancel()

		transcript, workErr := s.runAudioTranscription(workCtx, rec, transcriber)
		call.transcript = transcript
		call.err = workErr
	}()

	select {
	case <-call.done:
		if call.err != nil {
			return "", false, call.err
		}
		return call.transcript, false, nil
	case <-ctx.Done():
		return "", false, ctx.Err()
	}
}

func (s *Session) runAudioTranscription(ctx context.Context, rec storage.MessageRecord, transcriber *gemini.Transcriber) (string, error) {
	aud, err := decodeAudioMeta(rec.MediaMeta)
	if err != nil {
		return "", fmt.Errorf("metadados de audio invalidos: %w", err)
	}
	if aud.GetFileLength() > gemini.MaxAudioBytes {
		return "", gemini.ErrAudioTooLarge
	}

	s.mu.RLock()
	client := s.client
	connected := s.state == StateConnected
	s.mu.RUnlock()
	if client == nil || !connected {
		return "", ErrSessionNotConnected
	}

	audioBytes, err := client.Download(ctx, aud)
	if err != nil {
		return "", fmt.Errorf("baixar audio do whatsapp: %w", err)
	}
	if len(audioBytes) > gemini.MaxAudioBytes {
		return "", gemini.ErrAudioTooLarge
	}

	transcript, err := transcriber.TranscribeAudio(ctx, audioBytes, aud.GetMimetype())
	if err != nil {
		return "", err
	}
	if err := s.appStore.UpdateMessageTranscript(ctx, s.id, rec.ID, transcript); err != nil {
		log.Printf("[wa:%s] failed to persist transcript msg=%s: %v", s.id, rec.ID, err)
	}
	return transcript, nil
}

func encodeAudioMeta(aud *waE2E.AudioMessage) string {
	if aud == nil || len(aud.GetMediaKey()) == 0 || (aud.GetDirectPath() == "" && aud.GetURL() == "") {
		return ""
	}
	minimal := &waE2E.AudioMessage{
		URL:               aud.URL,
		Mimetype:          aud.Mimetype,
		FileSHA256:        aud.FileSHA256,
		FileLength:        aud.FileLength,
		Seconds:           aud.Seconds,
		PTT:               aud.PTT,
		MediaKey:          aud.MediaKey,
		FileEncSHA256:     aud.FileEncSHA256,
		DirectPath:        aud.DirectPath,
		MediaKeyTimestamp: aud.MediaKeyTimestamp,
	}
	raw, err := proto.Marshal(minimal)
	if err != nil {
		return ""
	}
	return base64.StdEncoding.EncodeToString(raw)
}

func decodeAudioMeta(encoded string) (*waE2E.AudioMessage, error) {
	raw, err := base64.StdEncoding.DecodeString(strings.TrimSpace(encoded))
	if err != nil {
		return nil, err
	}
	var aud waE2E.AudioMessage
	if err := proto.Unmarshal(raw, &aud); err != nil {
		return nil, err
	}
	if len(aud.GetMediaKey()) == 0 || (aud.GetDirectPath() == "" && aud.GetURL() == "") {
		return nil, errors.New("descritor de midia incompleto")
	}
	return &aud, nil
}

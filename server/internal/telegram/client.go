package telegram

import (
	"context"
	"errors"
	"fmt"
	"log"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/gotd/td/session"
	"github.com/gotd/td/telegram"
	"github.com/gotd/td/telegram/auth"
	"github.com/gotd/td/tg"
	"github.com/pely001/watch6-ios-bridge/server/internal/chatmatch"
	"github.com/pely001/watch6-ios-bridge/server/internal/storage"
)

// AuthState describes the lifecycle state of the Telegram MTProto session.
type AuthState string

const (
	StateNotConfigured   AuthState = "not_configured"
	StateConnecting      AuthState = "connecting"
	StateNeedsAuth       AuthState = "needs_auth"
	StateWaitingCode     AuthState = "waiting_code"
	StateWaitingPassword AuthState = "waiting_password"
	StateConnected       AuthState = "connected"
)

// StatusSnapshot summarizes Telegram session readiness for API consumers.
type StatusSnapshot struct {
	State     AuthState `json:"state"`
	Phone     string    `json:"phone,omitempty"`
	Username  string    `json:"username,omitempty"`
	FirstName string    `json:"firstName,omitempty"`
	LastError string    `json:"lastError,omitempty"`
}

type cachedPeer struct {
	inputPeer       tg.InputPeerClass
	name            string
	isGroup         bool
	readOutboxMaxID int
}

// Service owns a persistent gotd/td MTProto client and maps REST calls to Telegram API calls.
type Service struct {
	apiID    int
	apiHash  string
	dataDir  string
	appStore *storage.Store

	mu            sync.RWMutex
	client        *telegram.Client
	api           *tg.Client
	authCli       *auth.Client
	state         AuthState
	phone         string
	phoneCodeHash string
	username      string
	firstName     string
	lastError     string
	peers         map[string]cachedPeer

	cancel context.CancelFunc
}

// NewService creates a Telegram Service. If apiID/apiHash are unset, it stays in not_configured state.
func NewService(apiID int, apiHash, dataDir string, appStore *storage.Store) *Service {
	initialState := StateNeedsAuth
	if apiID <= 0 || strings.TrimSpace(apiHash) == "" {
		initialState = StateNotConfigured
	}
	return &Service{
		apiID:    apiID,
		apiHash:  strings.TrimSpace(apiHash),
		dataDir:  dataDir,
		appStore: appStore,
		state:    initialState,
		peers:    make(map[string]cachedPeer),
	}
}

// Start launches the MTProto background runner when TELEGRAM_API_ID and TELEGRAM_API_HASH are configured.
func (s *Service) Start(parentCtx context.Context) {
	if s.apiID <= 0 || s.apiHash == "" {
		return
	}

	ctx, cancel := context.WithCancel(parentCtx)
	s.mu.Lock()
	s.cancel = cancel
	s.state = StateConnecting
	s.mu.Unlock()

	sessionPath := filepath.Join(s.dataDir, "telegram-session.json")
	client := telegram.NewClient(s.apiID, s.apiHash, telegram.Options{
		SessionStorage: &session.FileStorage{Path: sessionPath},
	})

	s.mu.Lock()
	s.client = client
	s.mu.Unlock()

	go func() {
		for ctx.Err() == nil {
			err := client.Run(ctx, func(runCtx context.Context) error {
				s.mu.Lock()
				s.api = client.API()
				s.authCli = client.Auth()
				s.mu.Unlock()

				authStatus, err := client.Auth().Status(runCtx)
				if err != nil {
					return err
				}
				if authStatus.Authorized {
					s.markAuthorized(runCtx, client)
				} else {
					s.mu.Lock()
					if s.state == StateConnecting {
						s.state = StateNeedsAuth
					}
					s.mu.Unlock()
				}

				<-runCtx.Done()
				return runCtx.Err()
			})
			if ctx.Err() != nil {
				return
			}
			if err != nil {
				log.Printf("[tg] client loop error: %v", err)
				s.mu.Lock()
				s.lastError = err.Error()
				s.mu.Unlock()
			}
			select {
			case <-time.After(5 * time.Second):
			case <-ctx.Done():
				return
			}
		}
	}()
}

// Stop shuts down the background MTProto client.
func (s *Service) Stop() {
	s.mu.RLock()
	cancel := s.cancel
	s.mu.RUnlock()
	if cancel != nil {
		cancel()
	}
}

// Status returns the current Telegram session state.
func (s *Service) Status() StatusSnapshot {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return StatusSnapshot{
		State:     s.state,
		Phone:     s.phone,
		Username:  s.username,
		FirstName: s.firstName,
		LastError: s.lastError,
	}
}

// SendCode requests a login verification code for rawPhone (e.g. "+5581999999999").
func (s *Service) SendCode(ctx context.Context, rawPhone string) error {
	digits := chatmatch.ExtractDigits(rawPhone)
	if len(digits) < 10 {
		return fmt.Errorf("numero invalido: informe DDI + DDD + numero (ex: +5581999999999)")
	}
	phone := "+" + digits

	s.mu.RLock()
	authCli := s.authCli
	state := s.state
	s.mu.RUnlock()
	if state == StateNotConfigured {
		return fmt.Errorf("TELEGRAM_API_ID e TELEGRAM_API_HASH nao configurados no servidor")
	}
	if authCli == nil {
		return fmt.Errorf("cliente Telegram ainda conectando")
	}

	sent, err := authCli.SendCode(ctx, phone, auth.SendCodeOptions{})
	if err != nil {
		s.setError(err.Error())
		return fmt.Errorf("send code: %w", err)
	}
	sc, ok := sent.(*tg.AuthSentCode)
	if !ok {
		return fmt.Errorf("resposta inesperada ao enviar codigo (%T)", sent)
	}

	s.mu.Lock()
	s.phone = phone
	s.phoneCodeHash = sc.PhoneCodeHash
	s.state = StateWaitingCode
	s.lastError = ""
	s.mu.Unlock()
	return nil
}

// VerifyCode completes sign-in using the verification code and optional 2FA password.
// Returns (needsPassword, error).
func (s *Service) VerifyCode(ctx context.Context, code, password string) (bool, error) {
	code = strings.TrimSpace(code)
	password = strings.TrimSpace(password)

	s.mu.RLock()
	authCli := s.authCli
	client := s.client
	phone := s.phone
	hash := s.phoneCodeHash
	state := s.state
	s.mu.RUnlock()

	if authCli == nil || client == nil {
		return false, fmt.Errorf("cliente Telegram indisponivel")
	}

	if state == StateWaitingPassword {
		if password == "" {
			return true, fmt.Errorf("senha 2FA obrigatoria")
		}
		if _, err := authCli.Password(ctx, password); err != nil {
			s.setError(err.Error())
			return true, fmt.Errorf("senha 2FA invalida: %w", err)
		}
		s.markAuthorized(ctx, client)
		return false, nil
	}

	if code == "" {
		return false, fmt.Errorf("codigo de verificacao obrigatorio")
	}
	if phone == "" || hash == "" {
		return false, fmt.Errorf("solicite o codigo primeiro com o numero de telefone")
	}

	_, err := authCli.SignIn(ctx, phone, code, hash)
	if errors.Is(err, auth.ErrPasswordAuthNeeded) {
		if password != "" {
			if _, pErr := authCli.Password(ctx, password); pErr != nil {
				s.setError(pErr.Error())
				return true, fmt.Errorf("senha 2FA invalida: %w", pErr)
			}
			s.markAuthorized(ctx, client)
			return false, nil
		}
		s.mu.Lock()
		s.state = StateWaitingPassword
		s.lastError = ""
		s.mu.Unlock()
		return true, nil
	}
	if err != nil {
		s.setError(err.Error())
		return false, fmt.Errorf("falha no codigo: %w", err)
	}

	s.markAuthorized(ctx, client)
	return false, nil
}

// ListChats fetches the latest dialogs directly from Telegram and caches peer handles.
func (s *Service) ListChats(ctx context.Context, limit int) ([]storage.ChatRecord, error) {
	if limit <= 0 {
		limit = 20
	}
	if limit > 80 {
		limit = 80
	}

	api, err := s.requireAuthorizedAPI()
	if err != nil {
		return nil, err
	}

	resp, err := api.MessagesGetDialogs(ctx, &tg.MessagesGetDialogsRequest{
		OffsetPeer: &tg.InputPeerEmpty{},
		Limit:      limit,
	})
	if err != nil {
		return nil, fmt.Errorf("get dialogs: %w", err)
	}

	var (
		dialogs  []tg.DialogClass
		msgs     []tg.MessageClass
		users    []tg.UserClass
		chats    []tg.ChatClass
	)
	switch d := resp.(type) {
	case *tg.MessagesDialogs:
		dialogs, msgs, chats, users = d.Dialogs, d.Messages, d.Chats, d.Users
	case *tg.MessagesDialogsSlice:
		dialogs, msgs, chats, users = d.Dialogs, d.Messages, d.Chats, d.Users
	default:
		return []storage.ChatRecord{}, nil
	}

	userMap := buildUserMap(users)
	chatMap, channelMap := buildChatMaps(chats)
	topMsgMap := make(map[int]*tg.Message)
	for _, mc := range msgs {
		if m, ok := mc.(*tg.Message); ok {
			topMsgMap[m.ID] = m
		}
	}

	out := make([]storage.ChatRecord, 0, len(dialogs))
	newPeers := make(map[string]cachedPeer)

	for _, dc := range dialogs {
		dlg, ok := dc.(*tg.Dialog)
		if !ok {
			continue
		}

		peerKey, name, isGroup, inputPeer, skip := resolveDialogPeer(dlg.Peer, userMap, chatMap, channelMap)
		if skip || inputPeer == nil {
			continue
		}

		var preview string
		var ts int64
		if topMsg, ok := topMsgMap[dlg.TopMessage]; ok {
			_, preview = extractTGMessageContent(topMsg)
			ts = int64(topMsg.Date)
		}

		newPeers[peerKey] = cachedPeer{
			inputPeer:       inputPeer,
			name:            name,
			isGroup:         isGroup,
			readOutboxMaxID: dlg.ReadOutboxMaxID,
		}

		out = append(out, storage.ChatRecord{
			SessionID:          "default",
			JID:                peerKey,
			Name:               name,
			IsGroup:            isGroup,
			UnreadCount:        dlg.UnreadCount,
			LastMessagePreview: preview,
			LastTimestamp:      ts,
		})
	}

	s.mu.Lock()
	for k, v := range newPeers {
		s.peers[k] = v
	}
	s.mu.Unlock()

	return out, nil
}

// ListMessages fetches recent message history for chatID ordered oldest-to-newest.
func (s *Service) ListMessages(ctx context.Context, chatID string, limit int) ([]storage.MessageRecord, error) {
	if limit <= 0 {
		limit = 20
	}
	if limit > 80 {
		limit = 80
	}

	api, err := s.requireAuthorizedAPI()
	if err != nil {
		return nil, err
	}

	peer, err := s.resolveCachedPeer(ctx, chatID)
	if err != nil {
		return nil, err
	}

	resp, err := api.MessagesGetHistory(ctx, &tg.MessagesGetHistoryRequest{
		Peer:  peer.inputPeer,
		Limit: limit,
	})
	if err != nil {
		return nil, fmt.Errorf("get history: %w", err)
	}

	var (
		rawMsgs []tg.MessageClass
		users   []tg.UserClass
		chats   []tg.ChatClass
	)
	switch h := resp.(type) {
	case *tg.MessagesMessages:
		rawMsgs, chats, users = h.Messages, h.Chats, h.Users
	case *tg.MessagesMessagesSlice:
		rawMsgs, chats, users = h.Messages, h.Chats, h.Users
	case *tg.MessagesChannelMessages:
		rawMsgs, chats, users = h.Messages, h.Chats, h.Users
	default:
		return []storage.MessageRecord{}, nil
	}

	userMap := buildUserMap(users)
	_, channelMap := buildChatMaps(chats)

	out := make([]storage.MessageRecord, 0, len(rawMsgs))
	// Telegram returns newest-first; iterate backwards to emit oldest-to-newest.
	for i := len(rawMsgs) - 1; i >= 0; i-- {
		m, ok := rawMsgs[i].(*tg.Message)
		if !ok {
			continue
		}
		msgType, body := extractTGMessageContent(m)
		if body == "" {
			continue
		}

		senderName := peer.name
		if m.Out {
			senderName = "Você"
		} else if m.FromID != nil {
			if pu, ok := m.FromID.(*tg.PeerUser); ok {
				if u := userMap[pu.UserID]; u != nil {
					senderName = formatUserName(u)
				}
			} else if pc, ok := m.FromID.(*tg.PeerChannel); ok {
				if ch := channelMap[pc.ChannelID]; ch != nil && ch.Title != "" {
					senderName = ch.Title
				}
			}
		}

		status := 1
		if m.Out && peer.readOutboxMaxID > 0 && m.ID <= peer.readOutboxMaxID {
			status = 3
		}

		out = append(out, storage.MessageRecord{
			SessionID:  "default",
			ID:         strconv.Itoa(m.ID),
			ChatJID:    chatID,
			SenderName: senderName,
			FromMe:     m.Out,
			MsgType:    msgType,
			Body:       body,
			Timestamp:  int64(m.Date),
			Status:     status,
		})
	}
	return out, nil
}

// SendText sends a text message to chatID with idempotency protection.
func (s *Service) SendText(ctx context.Context, chatID, text, clientMsgID string) (string, int64, bool, error) {
	const idemScope = "tg:default"
	if existingID, existingTS, found, err := s.appStore.LookupIdempotency(ctx, idemScope, clientMsgID); err != nil {
		return "", 0, false, err
	} else if found {
		return existingID, existingTS, true, nil
	}

	api, err := s.requireAuthorizedAPI()
	if err != nil {
		return "", 0, false, err
	}

	peer, err := s.resolveCachedPeer(ctx, chatID)
	if err != nil {
		return "", 0, false, err
	}

	s.mu.RLock()
	client := s.client
	s.mu.RUnlock()
	if client == nil {
		return "", 0, false, fmt.Errorf("cliente Telegram indisponivel")
	}

	randID, err := client.RandInt64()
	if err != nil {
		return "", 0, false, err
	}

	upd, err := api.MessagesSendMessage(ctx, &tg.MessagesSendMessageRequest{
		Peer:     peer.inputPeer,
		Message:  text,
		RandomID: randID,
	})
	if err != nil {
		return "", 0, false, fmt.Errorf("send message: %w", err)
	}

	msgID := strconv.FormatInt(randID, 10)
	ts := time.Now().Unix()
	switch u := upd.(type) {
	case *tg.UpdateShortSentMessage:
		msgID = strconv.Itoa(u.ID)
		if u.Date > 0 {
			ts = int64(u.Date)
		}
	case *tg.Updates:
		for _, item := range u.Updates {
			if nm, ok := item.(*tg.UpdateNewMessage); ok {
				if m, ok := nm.Message.(*tg.Message); ok {
					msgID = strconv.Itoa(m.ID)
					if m.Date > 0 {
						ts = int64(m.Date)
					}
					break
				}
			}
		}
	}

	_ = s.appStore.SaveIdempotency(ctx, idemScope, clientMsgID, msgID, ts)
	return msgID, ts, false, nil
}

// ResolveAncs matches an incoming iOS ANCS Telegram notification to cached/live dialogs.
func (s *Service) ResolveAncs(ctx context.Context, title, subtitle, message string) (chatmatch.ResolveResult, error) {
	chats, err := s.ListChats(ctx, 50)
	if err != nil {
		return chatmatch.ResolveResult{}, err
	}
	return chatmatch.ResolveAncsToChats(chats, title, subtitle, message), nil
}

func (s *Service) resolveCachedPeer(ctx context.Context, chatID string) (cachedPeer, error) {
	s.mu.RLock()
	p, ok := s.peers[chatID]
	s.mu.RUnlock()
	if ok {
		return p, nil
	}
	if _, err := s.ListChats(ctx, 50); err != nil {
		return cachedPeer{}, err
	}
	s.mu.RLock()
	p, ok = s.peers[chatID]
	s.mu.RUnlock()
	if !ok {
		return cachedPeer{}, fmt.Errorf("chat '%s' nao encontrado no Telegram", chatID)
	}
	return p, nil
}

func (s *Service) requireAuthorizedAPI() (*tg.Client, error) {
	s.mu.RLock()
	state := s.state
	api := s.api
	s.mu.RUnlock()

	if state == StateNotConfigured {
		return nil, fmt.Errorf("TELEGRAM_API_ID e TELEGRAM_API_HASH nao configurados no servidor")
	}
	if state != StateConnected || api == nil {
		return nil, fmt.Errorf("sessao Telegram nao esta conectada (estado: %s)", state)
	}
	return api, nil
}

func (s *Service) markAuthorized(ctx context.Context, client *telegram.Client) {
	self, err := client.Self(ctx)
	s.mu.Lock()
	defer s.mu.Unlock()
	s.state = StateConnected
	s.lastError = ""
	s.phoneCodeHash = ""
	if err == nil && self != nil {
		if self.Phone != "" {
			s.phone = "+" + strings.TrimPrefix(self.Phone, "+")
		}
		s.username = self.Username
		s.firstName = formatUserName(self)
	}
}

func (s *Service) setError(msg string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.lastError = msg
}

func buildUserMap(users []tg.UserClass) map[int64]*tg.User {
	out := make(map[int64]*tg.User, len(users))
	for _, uc := range users {
		if u, ok := uc.(*tg.User); ok {
			out[u.ID] = u
		}
	}
	return out
}

func buildChatMaps(chats []tg.ChatClass) (map[int64]*tg.Chat, map[int64]*tg.Channel) {
	chatMap := make(map[int64]*tg.Chat)
	channelMap := make(map[int64]*tg.Channel)
	for _, cc := range chats {
		switch c := cc.(type) {
		case *tg.Chat:
			chatMap[c.ID] = c
		case *tg.Channel:
			channelMap[c.ID] = c
		}
	}
	return chatMap, channelMap
}

func resolveDialogPeer(
	peer tg.PeerClass,
	users map[int64]*tg.User,
	chats map[int64]*tg.Chat,
	channels map[int64]*tg.Channel,
) (key, name string, isGroup bool, inputPeer tg.InputPeerClass, skip bool) {
	switch p := peer.(type) {
	case *tg.PeerUser:
		u := users[p.UserID]
		if u == nil || u.Deleted {
			return "", "", false, nil, true
		}
		if u.Self {
			name = "Mensagens Salvas"
			inputPeer = &tg.InputPeerSelf{}
		} else {
			name = formatUserName(u)
			inputPeer = &tg.InputPeerUser{UserID: u.ID, AccessHash: u.AccessHash}
		}
		return "u:" + strconv.FormatInt(u.ID, 10), name, false, inputPeer, false

	case *tg.PeerChat:
		c := chats[p.ChatID]
		if c == nil || c.Deactivated {
			return "", "", false, nil, true
		}
		return "c:" + strconv.FormatInt(c.ID, 10), c.Title, true, &tg.InputPeerChat{ChatID: c.ID}, false

	case *tg.PeerChannel:
		ch := channels[p.ChannelID]
		if ch == nil || ch.Broadcast {
			// Skip read-only broadcast channels; keep interactive megagroups.
			return "", "", false, nil, true
		}
		return "ch:" + strconv.FormatInt(ch.ID, 10), ch.Title, true, &tg.InputPeerChannel{
			ChannelID:  ch.ID,
			AccessHash: ch.AccessHash,
		}, false
	}
	return "", "", false, nil, true
}

func formatUserName(u *tg.User) string {
	full := strings.TrimSpace(strings.TrimSpace(u.FirstName) + " " + strings.TrimSpace(u.LastName))
	if full != "" {
		return full
	}
	if u.Username != "" {
		return "@" + u.Username
	}
	if u.Phone != "" {
		return "+" + strings.TrimPrefix(u.Phone, "+")
	}
	return "Usuário " + strconv.FormatInt(u.ID, 10)
}

func extractTGMessageContent(m *tg.Message) (string, string) {
	if m == nil {
		return "", ""
	}
	txt := strings.TrimSpace(m.Message)
	if m.Media == nil {
		if txt == "" {
			return "", ""
		}
		return "text", txt
	}
	var tag string
	switch m.Media.(type) {
	case *tg.MessageMediaPhoto:
		tag = "[Imagem]"
	case *tg.MessageMediaDocument:
		tag = "[Mídia/Arquivo]"
	case *tg.MessageMediaGeo, *tg.MessageMediaGeoLive:
		tag = "[Localização]"
	case *tg.MessageMediaContact:
		tag = "[Contato]"
	case *tg.MessageMediaPoll:
		tag = "[Enquete]"
	default:
		tag = "[Mídia]"
	}
	if txt != "" {
		return "media", tag + " " + txt
	}
	return "media", tag
}

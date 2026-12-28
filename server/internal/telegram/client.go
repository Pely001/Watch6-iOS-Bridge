package telegram

import (
	"bytes"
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
	"github.com/gotd/td/telegram/downloader"
	"github.com/gotd/td/tg"
	"github.com/pely001/watch6-ios-bridge/server/internal/chatmatch"
	"github.com/pely001/watch6-ios-bridge/server/internal/gemini"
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

	transcribeMu       sync.Mutex
	transcribeInFlight map[string]*transcribeCall
}

var (
	// ErrMessageNotFound indicates the target Telegram message was not found.
	ErrMessageNotFound = errors.New("mensagem nao encontrada no Telegram")
	// ErrMessageNotAudio indicates transcription was requested for a non-audio Telegram message.
	ErrMessageNotAudio = errors.New("mensagem nao e um audio")
	// ErrNotConnected indicates Telegram session is not connected or not configured.
	ErrNotConnected = errors.New("sessao Telegram nao esta conectada")
)

type transcribeCall struct {
	done       chan struct{}
	transcript string
	err        error
}

// NewService creates a Telegram Service. If apiID/apiHash are unset, it stays in not_configured state.
func NewService(apiID int, apiHash, dataDir string, appStore *storage.Store) *Service {
	initialState := StateNeedsAuth
	if apiID <= 0 || strings.TrimSpace(apiHash) == "" {
		initialState = StateNotConfigured
	}
	return &Service{
		apiID:              apiID,
		apiHash:            strings.TrimSpace(apiHash),
		dataDir:            dataDir,
		appStore:           appStore,
		state:              initialState,
		peers:              make(map[string]cachedPeer),
		transcribeInFlight: make(map[string]*transcribeCall),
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
	audioIDs := make([]string, 0)
	// Telegram returns newest-first; iterate backwards to emit oldest-to-newest.
	for i := len(rawMsgs) - 1; i >= 0; i-- {
		m, ok := rawMsgs[i].(*tg.Message)
		if !ok {
			continue
		}
		msgType, body, canTranscribe := extractTGMessageDetails(m)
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

		msgIDStr := strconv.Itoa(m.ID)
		if canTranscribe {
			audioIDs = append(audioIDs, msgIDStr)
		}

		out = append(out, storage.MessageRecord{
			SessionID:     "default",
			ID:            msgIDStr,
			ChatJID:       chatID,
			SenderName:    senderName,
			FromMe:        m.Out,
			MsgType:       msgType,
			Body:          body,
			Timestamp:     int64(m.Date),
			Status:        status,
			CanTranscribe: canTranscribe,
		})
	}

	if len(audioIDs) > 0 && s.appStore != nil {
		if cached, err := s.appStore.ListTranscripts(ctx, tgTranscriptScope(chatID), audioIDs); err == nil && len(cached) > 0 {
			for i := range out {
				if t, ok := cached[out[i].ID]; ok {
					out[i].Transcript = t
				}
			}
		}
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
	_, api, err := s.requireAuthorizedClientAndAPI()
	return api, err
}

func (s *Service) requireAuthorizedClientAndAPI() (*telegram.Client, *tg.Client, error) {
	s.mu.RLock()
	state := s.state
	client := s.client
	api := s.api
	s.mu.RUnlock()

	if state == StateNotConfigured {
		return nil, nil, fmt.Errorf("%w: TELEGRAM_API_ID e TELEGRAM_API_HASH nao configurados no servidor", ErrNotConnected)
	}
	if state != StateConnected || api == nil || client == nil {
		return nil, nil, fmt.Errorf("%w (estado: %s)", ErrNotConnected, state)
	}
	return client, api, nil
}

// TranscribeMessage downloads a Telegram voice/audio document on demand, transcribes it via Gemini, and caches the result.
func (s *Service) TranscribeMessage(ctx context.Context, chatID, messageID string, transcriber *gemini.Transcriber) (string, bool, error) {
	cleanID := strings.TrimSpace(messageID)
	msgNumID, err := strconv.Atoi(cleanID)
	if err != nil || msgNumID <= 0 {
		return "", false, ErrMessageNotFound
	}
	cleanChatID := strings.TrimSpace(chatID)
	scope := tgTranscriptScope(cleanChatID)

	if s.appStore != nil {
		if cachedText, found, cacheErr := s.appStore.GetTranscript(ctx, scope, cleanID); cacheErr == nil && found {
			return cachedText, true, nil
		}
	}

	if transcriber == nil || !transcriber.Configured() {
		return "", false, gemini.ErrNotConfigured
	}

	inFlightKey := scope + ":" + cleanID
	s.transcribeMu.Lock()
	if call, active := s.transcribeInFlight[inFlightKey]; active {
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
	s.transcribeInFlight[inFlightKey] = call
	s.transcribeMu.Unlock()

	go func() {
		defer func() {
			close(call.done)
			s.transcribeMu.Lock()
			delete(s.transcribeInFlight, inFlightKey)
			s.transcribeMu.Unlock()
		}()

		workCtx, cancel := context.WithTimeout(context.Background(), 50*time.Second)
		defer cancel()

		transcript, workErr := s.runAudioTranscription(workCtx, cleanChatID, msgNumID, cleanID, scope, transcriber)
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

func (s *Service) runAudioTranscription(
	ctx context.Context,
	chatID string,
	msgNumID int,
	msgIDStr string,
	scope string,
	transcriber *gemini.Transcriber,
) (string, error) {
	client, api, err := s.requireAuthorizedClientAndAPI()
	if err != nil {
		return "", err
	}

	msg, err := s.fetchSingleMessage(ctx, api, chatID, msgNumID)
	if err != nil {
		return "", err
	}

	doc, mimeType, isAudio := extractTGAudioDocument(msg)
	if !isAudio || doc == nil {
		return "", ErrMessageNotAudio
	}
	if doc.GetSize() > gemini.MaxAudioBytes {
		return "", gemini.ErrAudioTooLarge
	}

	loc := doc.AsInputDocumentFileLocation("")
	buf := &limitedBuffer{max: gemini.MaxAudioBytes}
	if _, dlErr := downloader.NewDownloader().Download(api, loc).WithSize(doc.GetSize()).Stream(ctx, buf); dlErr != nil {
		if errors.Is(dlErr, gemini.ErrAudioTooLarge) {
			return "", gemini.ErrAudioTooLarge
		}
		if doc.GetDCID() > 0 && strings.Contains(dlErr.Error(), "FILE_MIGRATE") {
			dcInvoker, dcErr := client.DC(ctx, doc.GetDCID(), 1)
			if dcErr != nil {
				return "", fmt.Errorf("conectar dc %d do telegram: %w", doc.GetDCID(), dcErr)
			}
			defer func() { _ = dcInvoker.Close() }()
			buf.buf.Reset()
			if _, retryErr := downloader.NewDownloader().Download(tg.NewClient(dcInvoker), loc).WithSize(doc.GetSize()).Stream(ctx, buf); retryErr != nil {
				if errors.Is(retryErr, gemini.ErrAudioTooLarge) {
					return "", gemini.ErrAudioTooLarge
				}
				return "", fmt.Errorf("baixar audio do telegram: %w", retryErr)
			}
		} else {
			return "", fmt.Errorf("baixar audio do telegram: %w", dlErr)
		}
	}

	transcript, err := transcriber.TranscribeAudio(ctx, buf.buf.Bytes(), mimeType)
	if err != nil {
		return "", err
	}
	if s.appStore != nil {
		if err := s.appStore.SaveTranscript(ctx, scope, msgIDStr, transcript); err != nil {
			log.Printf("[tg] failed to persist transcript scope=%s msg=%s: %v", scope, msgIDStr, err)
		}
	}
	return transcript, nil
}

func (s *Service) fetchSingleMessage(ctx context.Context, api *tg.Client, chatID string, msgNumID int) (*tg.Message, error) {
	var resp tg.MessagesMessagesClass
	var err error
	if strings.HasPrefix(chatID, "ch:") {
		peer, peerErr := s.resolveCachedPeer(ctx, chatID)
		if peerErr != nil {
			return nil, peerErr
		}
		chPeer, ok := peer.inputPeer.(*tg.InputPeerChannel)
		if !ok {
			return nil, ErrMessageNotFound
		}
		resp, err = api.ChannelsGetMessages(ctx, &tg.ChannelsGetMessagesRequest{
			Channel: &tg.InputChannel{
				ChannelID:  chPeer.ChannelID,
				AccessHash: chPeer.AccessHash,
			},
			ID: []tg.InputMessageClass{&tg.InputMessageID{ID: msgNumID}},
		})
	} else {
		resp, err = api.MessagesGetMessages(ctx, []tg.InputMessageClass{&tg.InputMessageID{ID: msgNumID}})
	}
	if err != nil {
		return nil, fmt.Errorf("buscar mensagem no telegram: %w", err)
	}

	var msgs []tg.MessageClass
	switch h := resp.(type) {
	case *tg.MessagesMessages:
		msgs = h.Messages
	case *tg.MessagesMessagesSlice:
		msgs = h.Messages
	case *tg.MessagesChannelMessages:
		msgs = h.Messages
	}
	for _, mc := range msgs {
		if m, ok := mc.(*tg.Message); ok && m.ID == msgNumID {
			return m, nil
		}
	}
	return nil, ErrMessageNotFound
}

func tgTranscriptScope(chatID string) string {
	clean := strings.TrimSpace(chatID)
	if clean == "" {
		return "tg:default"
	}
	return "tg:" + clean
}

type limitedBuffer struct {
	buf bytes.Buffer
	max int
}

func (l *limitedBuffer) Write(p []byte) (int, error) {
	if l.buf.Len()+len(p) > l.max {
		return 0, gemini.ErrAudioTooLarge
	}
	return l.buf.Write(p)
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
	msgType, body, _ := extractTGMessageDetails(m)
	return msgType, body
}

func extractTGMessageDetails(m *tg.Message) (string, string, bool) {
	if m == nil {
		return "", "", false
	}
	txt := strings.TrimSpace(m.Message)
	if m.Media == nil {
		if txt == "" {
			return "", "", false
		}
		return "text", txt, false
	}
	if doc, _, isAudio := extractTGAudioDocument(m); isAudio {
		tag := formatTGAudioTag(doc)
		if txt != "" {
			return "audio", tag + " " + txt, doc != nil && doc.GetID() != 0
		}
		return "audio", tag, doc != nil && doc.GetID() != 0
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
		return "media", tag + " " + txt, false
	}
	return "media", tag, false
}

func extractTGAudioDocument(m *tg.Message) (*tg.Document, string, bool) {
	if m == nil {
		return nil, "", false
	}
	mediaDoc, ok := m.Media.(*tg.MessageMediaDocument)
	if !ok || mediaDoc.Document == nil {
		return nil, "", false
	}
	doc, ok := mediaDoc.Document.(*tg.Document)
	if !ok || doc == nil {
		return nil, "", false
	}
	for _, attr := range doc.GetAttributes() {
		if _, isAud := attr.(*tg.DocumentAttributeAudio); isAud {
			mime := strings.TrimSpace(doc.GetMimeType())
			if mime == "" {
				mime = "audio/ogg"
			}
			return doc, mime, true
		}
	}
	mime := strings.TrimSpace(doc.GetMimeType())
	if strings.HasPrefix(strings.ToLower(mime), "audio/") {
		return doc, mime, true
	}
	return nil, "", false
}

func formatTGAudioTag(doc *tg.Document) string {
	if doc == nil {
		return "[Áudio]"
	}
	for _, attr := range doc.GetAttributes() {
		if aud, ok := attr.(*tg.DocumentAttributeAudio); ok && aud.GetDuration() > 0 {
			sec := aud.GetDuration()
			return fmt.Sprintf("[Áudio %d:%02d]", sec/60, sec%60)
		}
	}
	return "[Áudio]"
}

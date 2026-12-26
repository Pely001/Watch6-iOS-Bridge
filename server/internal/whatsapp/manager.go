package whatsapp

import (
	"context"
	"fmt"
	"path/filepath"
	"sync"

	"github.com/pely001/watch6-ios-bridge/server/internal/storage"
	"go.mau.fi/whatsmeow/store/sqlstore"
	waLog "go.mau.fi/whatsmeow/util/log"
)

// Manager owns one or more WhatsApp sessions backed by a shared whatsmeow sqlstore.
type Manager struct {
	appStore         *storage.Store
	waStore          *sqlstore.Container
	defaultSessionID string
	logLevel         string

	mu       sync.RWMutex
	sessions map[string]*Session
}

// NewManager initializes the whatsmeow SQLite store and restores all persisted sessions.
func NewManager(
	ctx context.Context,
	appStore *storage.Store,
	dataDir string,
	defaultSessionID string,
	logLevel string,
) (*Manager, error) {
	waDBPath := filepath.Join(dataDir, "whatsmeow.db")
	dsn := fmt.Sprintf("file:%s?_pragma=foreign_keys(1)&_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)", waDBPath)
	dbLog := waLog.Stdout("WAStore", logLevel, true)

	waStore, err := sqlstore.New(ctx, "sqlite", dsn, dbLog)
	if err != nil {
		return nil, fmt.Errorf("init whatsmeow sqlstore: %w", err)
	}

	if err := appStore.EnsureSession(ctx, defaultSessionID, "WhatsApp Principal"); err != nil {
		return nil, fmt.Errorf("ensure default session: %w", err)
	}

	recs, err := appStore.ListSessions(ctx)
	if err != nil {
		return nil, fmt.Errorf("list sessions: %w", err)
	}

	mgr := &Manager{
		appStore:         appStore,
		waStore:          waStore,
		defaultSessionID: defaultSessionID,
		logLevel:         logLevel,
		sessions:         make(map[string]*Session),
	}

	for _, rec := range recs {
		sess, err := newSession(ctx, rec, appStore, waStore, logLevel)
		if err != nil {
			return nil, fmt.Errorf("restore session %s: %w", rec.SessionID, err)
		}
		mgr.sessions[rec.SessionID] = sess
	}

	return mgr, nil
}

// StartAll connects every configured session; autoPairPhone applies to the default session if unpaired.
func (m *Manager) StartAll(ctx context.Context, autoPairPhone string) {
	m.mu.RLock()
	defer m.mu.RUnlock()
	for id, sess := range m.sessions {
		phone := ""
		if id == m.defaultSessionID {
			phone = autoPairPhone
		}
		sess.Start(ctx, phone)
	}
}

// StopAll disconnects all active sessions cleanly.
func (m *Manager) StopAll() {
	m.mu.RLock()
	defer m.mu.RUnlock()
	for _, sess := range m.sessions {
		sess.Stop()
	}
}

// DefaultSessionID returns the configured default session key.
func (m *Manager) DefaultSessionID() string {
	return m.defaultSessionID
}

// GetSession returns an existing session by ID (or default if empty).
func (m *Manager) GetSession(sessionID string) (*Session, error) {
	if sessionID == "" {
		sessionID = m.defaultSessionID
	}
	m.mu.RLock()
	sess, ok := m.sessions[sessionID]
	m.mu.RUnlock()
	if !ok {
		return nil, fmt.Errorf("sessao '%s' nao encontrada", sessionID)
	}
	return sess, nil
}

// EnsureAndGetSession returns an existing session or provisions a new named session for multi-account support.
func (m *Manager) EnsureAndGetSession(ctx context.Context, sessionID, label string) (*Session, error) {
	if sessionID == "" {
		sessionID = m.defaultSessionID
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if sess, ok := m.sessions[sessionID]; ok {
		return sess, nil
	}
	if label == "" {
		label = sessionID
	}
	if err := m.appStore.EnsureSession(ctx, sessionID, label); err != nil {
		return nil, err
	}
	rec := storage.SessionRecord{
		SessionID: sessionID,
		Label:     label,
	}
	sess, err := newSession(ctx, rec, m.appStore, m.waStore, m.logLevel)
	if err != nil {
		return nil, err
	}
	m.sessions[sessionID] = sess
	return sess, nil
}

// ListStatuses returns status snapshots for every registered session.
func (m *Manager) ListStatuses() []SessionStatus {
	m.mu.RLock()
	defer m.mu.RUnlock()
	out := make([]SessionStatus, 0, len(m.sessions))
	for _, sess := range m.sessions {
		out = append(out, sess.Status())
	}
	return out
}

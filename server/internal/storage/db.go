package storage

import (
	"context"
	"database/sql"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"

	_ "modernc.org/sqlite"
)

// Store manages the application SQLite database (sessions, chats, messages, idempotency).
// Designed to host future Phase 2 (health) tables in the same migration lifecycle.
type Store struct {
	DB *sql.DB
}

// SessionRecord persists metadata for each configured WhatsApp session.
type SessionRecord struct {
	SessionID string
	Label     string
	DeviceJID string
	CreatedAt int64
}

// ChatRecord represents a cached WhatsApp conversation.
type ChatRecord struct {
	SessionID          string `json:"sessionId"`
	JID                string `json:"jid"`
	Name               string `json:"name"`
	IsGroup            bool   `json:"isGroup"`
	UnreadCount        int    `json:"unreadCount"`
	LastMessagePreview string `json:"lastMessagePreview"`
	LastTimestamp      int64  `json:"lastTimestamp"`
}

// MessageRecord represents a cached text or media-placeholder WhatsApp message.
// Status follows WhatsApp receipts: 0 = pending, 1 = sent (✓), 2 = delivered (✓✓), 3 = read (✓✓ blue).
type MessageRecord struct {
	SessionID  string `json:"sessionId"`
	ID         string `json:"id"`
	ChatJID    string `json:"chatJid"`
	SenderJID  string `json:"senderJid"`
	SenderName string `json:"senderName"`
	FromMe     bool   `json:"fromMe"`
	MsgType       string `json:"type"`
	Body          string `json:"text"`
	Timestamp     int64  `json:"timestamp"`
	Status        int    `json:"status"`
	Transcript    string `json:"transcript,omitempty"`
	CanTranscribe bool   `json:"canTranscribe,omitempty"`
	MediaMeta     string `json:"-"`
}

// Open initializes the SQLite database in dataDir and applies schema migrations.
func Open(ctx context.Context, dataDir string) (*Store, error) {
	if err := os.MkdirAll(dataDir, 0o755); err != nil {
		return nil, fmt.Errorf("create data dir: %w", err)
	}

	dbPath := filepath.Join(dataDir, "bridge.db")
	dsn := fmt.Sprintf("file:%s?_pragma=foreign_keys(1)&_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)", dbPath)
	db, err := sql.Open("sqlite", dsn)
	if err != nil {
		return nil, fmt.Errorf("open sqlite: %w", err)
	}
	db.SetMaxOpenConns(1)

	store := &Store{DB: db}
	if err := store.migrate(ctx); err != nil {
		_ = db.Close()
		return nil, err
	}
	return store, nil
}

// Close closes the underlying database handle.
func (s *Store) Close() error {
	return s.DB.Close()
}

func (s *Store) migrate(ctx context.Context) error {
	const ddl = `
CREATE TABLE IF NOT EXISTS sessions (
	session_id TEXT PRIMARY KEY,
	label TEXT NOT NULL,
	device_jid TEXT NOT NULL DEFAULT '',
	created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS chats (
	session_id TEXT NOT NULL,
	jid TEXT NOT NULL,
	name TEXT NOT NULL,
	is_group INTEGER NOT NULL DEFAULT 0,
	unread_count INTEGER NOT NULL DEFAULT 0,
	last_message_preview TEXT NOT NULL DEFAULT '',
	last_timestamp INTEGER NOT NULL DEFAULT 0,
	PRIMARY KEY (session_id, jid)
);

CREATE INDEX IF NOT EXISTS idx_chats_session_ts ON chats (session_id, last_timestamp DESC);

CREATE TABLE IF NOT EXISTS messages (
	session_id TEXT NOT NULL,
	id TEXT NOT NULL,
	chat_jid TEXT NOT NULL,
	sender_jid TEXT NOT NULL DEFAULT '',
	sender_name TEXT NOT NULL DEFAULT '',
	from_me INTEGER NOT NULL DEFAULT 0,
	msg_type TEXT NOT NULL DEFAULT 'text',
	body TEXT NOT NULL DEFAULT '',
	timestamp INTEGER NOT NULL,
	status INTEGER NOT NULL DEFAULT 1,
	media_meta TEXT NOT NULL DEFAULT '',
	transcript TEXT NOT NULL DEFAULT '',
	PRIMARY KEY (session_id, id)
);

CREATE INDEX IF NOT EXISTS idx_messages_chat_ts ON messages (session_id, chat_jid, timestamp DESC);

CREATE TABLE IF NOT EXISTS idempotency (
	session_id TEXT NOT NULL,
	client_msg_id TEXT NOT NULL,
	message_id TEXT NOT NULL,
	timestamp INTEGER NOT NULL,
	PRIMARY KEY (session_id, client_msg_id)
);

CREATE TABLE IF NOT EXISTS transcript_cache (
	scope TEXT NOT NULL,
	message_id TEXT NOT NULL,
	transcript TEXT NOT NULL,
	updated_at INTEGER NOT NULL,
	PRIMARY KEY (scope, message_id)
);
`
	if _, err := s.DB.ExecContext(ctx, ddl); err != nil {
		return fmt.Errorf("migrate sqlite schema: %w", err)
	}
	// Backfill columns on databases created by earlier versions.
	_, _ = s.DB.ExecContext(ctx, `ALTER TABLE messages ADD COLUMN status INTEGER NOT NULL DEFAULT 1`)
	_, _ = s.DB.ExecContext(ctx, `ALTER TABLE messages ADD COLUMN media_meta TEXT NOT NULL DEFAULT ''`)
	_, _ = s.DB.ExecContext(ctx, `ALTER TABLE messages ADD COLUMN transcript TEXT NOT NULL DEFAULT ''`)
	// Remove empty non-group contact rows inserted by earlier directory sync.
	_, _ = s.DB.ExecContext(ctx, `DELETE FROM chats WHERE is_group = 0 AND last_timestamp = 0 AND last_message_preview = ''`)
	if err := s.migrateHealth(ctx); err != nil {
		return err
	}
	return nil
}

// EnsureSession inserts a session row if missing and returns all persisted sessions.
func (s *Store) EnsureSession(ctx context.Context, sessionID, label string) error {
	_, err := s.DB.ExecContext(
		ctx,
		`INSERT OR IGNORE INTO sessions (session_id, label, device_jid, created_at) VALUES (?, ?, '', ?)`,
		sessionID,
		label,
		time.Now().Unix(),
	)
	return err
}

// ListSessions returns all stored sessions ordered by creation time.
func (s *Store) ListSessions(ctx context.Context) ([]SessionRecord, error) {
	rows, err := s.DB.QueryContext(
		ctx,
		`SELECT session_id, label, device_jid, created_at FROM sessions ORDER BY created_at ASC`,
	)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var out []SessionRecord
	for rows.Next() {
		var rec SessionRecord
		if err := rows.Scan(&rec.SessionID, &rec.Label, &rec.DeviceJID, &rec.CreatedAt); err != nil {
			return nil, err
		}
		out = append(out, rec)
	}
	return out, rows.Err()
}

// UpdateSessionDeviceJID updates the linked WhatsApp device JID for a session.
func (s *Store) UpdateSessionDeviceJID(ctx context.Context, sessionID, deviceJID string) error {
	_, err := s.DB.ExecContext(
		ctx,
		`UPDATE sessions SET device_jid = ? WHERE session_id = ?`,
		deviceJID,
		sessionID,
	)
	return err
}

// UpsertChat creates or updates a chat summary, keeping non-empty names and the newest timestamp.
func (s *Store) UpsertChat(ctx context.Context, chat ChatRecord) error {
	isGroup := 0
	if chat.IsGroup {
		isGroup = 1
	}
	_, err := s.DB.ExecContext(
		ctx,
		`INSERT INTO chats (session_id, jid, name, is_group, unread_count, last_message_preview, last_timestamp)
		 VALUES (?, ?, ?, ?, ?, ?, ?)
		 ON CONFLICT(session_id, jid) DO UPDATE SET
		   name = CASE
		     WHEN excluded.name != '' AND excluded.name != excluded.jid AND (
		       chats.name = '' OR chats.name = chats.jid OR chats.name LIKE '+%∙%' OR chats.name GLOB '[0-9]*'
		     ) THEN excluded.name
		     ELSE chats.name
		   END,
		   is_group = CASE WHEN excluded.is_group = 1 THEN 1 ELSE chats.is_group END,
		   unread_count = CASE WHEN excluded.unread_count >= 0 THEN excluded.unread_count ELSE chats.unread_count END,
		   last_message_preview = CASE WHEN excluded.last_timestamp >= chats.last_timestamp AND excluded.last_message_preview != '' THEN excluded.last_message_preview ELSE chats.last_message_preview END,
		   last_timestamp = MAX(chats.last_timestamp, excluded.last_timestamp)`,
		chat.SessionID,
		chat.JID,
		chat.Name,
		isGroup,
		chat.UnreadCount,
		chat.LastMessagePreview,
		chat.LastTimestamp,
	)
	return err
}

// IncrementUnread increments unread_count by delta (can be negative, clamped at 0) when a live message arrives.
func (s *Store) IncrementUnread(ctx context.Context, sessionID, jid string, delta int) error {
	_, err := s.DB.ExecContext(
		ctx,
		`UPDATE chats SET unread_count = MAX(0, unread_count + ?) WHERE session_id = ? AND jid = ?`,
		delta,
		sessionID,
		jid,
	)
	return err
}

// ClearUnread resets unread_count to 0 for a chat.
func (s *Store) ClearUnread(ctx context.Context, sessionID, jid string) error {
	_, err := s.DB.ExecContext(
		ctx,
		`UPDATE chats SET unread_count = 0 WHERE session_id = ? AND jid = ?`,
		sessionID,
		jid,
	)
	return err
}

// UpdateChatName updates a chat's display name directly when resolved from contacts or groups.
func (s *Store) UpdateChatName(ctx context.Context, sessionID, jid, name string) error {
	_, err := s.DB.ExecContext(
		ctx,
		`UPDATE chats SET name = ? WHERE session_id = ? AND jid = ?`,
		name,
		sessionID,
		jid,
	)
	return err
}

// ListChats returns the most recently active chats for a session.
func (s *Store) ListChats(ctx context.Context, sessionID string, limit int) ([]ChatRecord, error) {
	if limit <= 0 {
		limit = 20
	}
	if limit > 100 {
		limit = 100
	}

	rows, err := s.DB.QueryContext(
		ctx,
		`SELECT session_id, jid, name, is_group, unread_count, last_message_preview, last_timestamp
		 FROM chats
		 WHERE session_id = ?
		   AND jid NOT LIKE '%@newsletter'
		   AND jid NOT LIKE '%@broadcast'
		 ORDER BY last_timestamp DESC
		 LIMIT ?`,
		sessionID,
		limit,
	)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var out []ChatRecord
	for rows.Next() {
		var c ChatRecord
		var isGroupInt int
		if err := rows.Scan(
			&c.SessionID,
			&c.JID,
			&c.Name,
			&isGroupInt,
			&c.UnreadCount,
			&c.LastMessagePreview,
			&c.LastTimestamp,
		); err != nil {
			return nil, err
		}
		c.IsGroup = isGroupInt == 1
		out = append(out, c)
	}
	return out, rows.Err()
}

// SaveMessage inserts or updates a message record.
func (s *Store) SaveMessage(ctx context.Context, msg MessageRecord) error {
	fromMe := 0
	if msg.FromMe {
		fromMe = 1
	}
	status := msg.Status
	if status <= 0 {
		status = 1
	}
	_, err := s.DB.ExecContext(
		ctx,
		`INSERT INTO messages (session_id, id, chat_jid, sender_jid, sender_name, from_me, msg_type, body, timestamp, status, media_meta, transcript)
		 VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
		 ON CONFLICT(session_id, id) DO UPDATE SET
		   sender_name = CASE WHEN excluded.sender_name != '' THEN excluded.sender_name ELSE messages.sender_name END,
		   body = CASE WHEN excluded.body != '' THEN excluded.body ELSE messages.body END,
		   status = MAX(messages.status, excluded.status),
		   media_meta = CASE WHEN excluded.media_meta != '' THEN excluded.media_meta ELSE messages.media_meta END,
		   transcript = CASE WHEN excluded.transcript != '' THEN excluded.transcript ELSE messages.transcript END`,
		msg.SessionID,
		msg.ID,
		msg.ChatJID,
		msg.SenderJID,
		msg.SenderName,
		fromMe,
		msg.MsgType,
		msg.Body,
		msg.Timestamp,
		status,
		msg.MediaMeta,
		msg.Transcript,
	)
	return err
}

// UpdateMessagesStatus advances delivery/read receipt status for outgoing messages.
func (s *Store) UpdateMessagesStatus(ctx context.Context, sessionID string, ids []string, status int) error {
	if len(ids) == 0 || status <= 0 {
		return nil
	}
	for _, id := range ids {
		if id == "" {
			continue
		}
		if _, err := s.DB.ExecContext(
			ctx,
			`UPDATE messages SET status = MAX(status, ?) WHERE session_id = ? AND id = ? AND from_me = 1`,
			status,
			sessionID,
			id,
		); err != nil {
			return err
		}
	}
	return nil
}

// ListLatestIncomingSenderNames returns the most recent non-fromMe sender_name per 1:1 chat for name backfill.
func (s *Store) ListLatestIncomingSenderNames(ctx context.Context, sessionID string) (map[string]string, error) {
	rows, err := s.DB.QueryContext(
		ctx,
		`SELECT chat_jid, sender_name
		 FROM messages
		 WHERE session_id = ? AND from_me = 0 AND sender_name != ''
		 ORDER BY timestamp DESC`,
		sessionID,
	)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	out := make(map[string]string)
	for rows.Next() {
		var jid, name string
		if err := rows.Scan(&jid, &name); err != nil {
			return nil, err
		}
		if _, exists := out[jid]; !exists {
			out[jid] = name
		}
	}
	return out, rows.Err()
}

// ListMessages returns the latest limit messages for a chat, ordered oldest-to-newest for UI rendering.
func (s *Store) ListMessages(ctx context.Context, sessionID, chatJID string, limit int) ([]MessageRecord, error) {
	if limit <= 0 {
		limit = 20
	}
	if limit > 100 {
		limit = 100
	}

	rows, err := s.DB.QueryContext(
		ctx,
		`SELECT session_id, id, chat_jid, sender_jid, sender_name, from_me, msg_type, body, timestamp, status, media_meta, transcript
		 FROM (
			SELECT session_id, id, chat_jid, sender_jid, sender_name, from_me, msg_type, body, timestamp, status, media_meta, transcript
			FROM messages
			WHERE session_id = ? AND chat_jid = ?
			ORDER BY timestamp DESC
			LIMIT ?
		 )
		 ORDER BY timestamp ASC`,
		sessionID,
		chatJID,
		limit,
	)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var out []MessageRecord
	for rows.Next() {
		var m MessageRecord
		var fromMeInt int
		var mediaMeta string
		if err := rows.Scan(
			&m.SessionID,
			&m.ID,
			&m.ChatJID,
			&m.SenderJID,
			&m.SenderName,
			&fromMeInt,
			&m.MsgType,
			&m.Body,
			&m.Timestamp,
			&m.Status,
			&mediaMeta,
			&m.Transcript,
		); err != nil {
			return nil, err
		}
		m.FromMe = fromMeInt == 1
		m.CanTranscribe = m.MsgType == "audio" && mediaMeta != ""
		out = append(out, m)
	}
	return out, rows.Err()
}

// GetMessageForTranscription returns a stored message including its internal media descriptor and cached transcript.
func (s *Store) GetMessageForTranscription(ctx context.Context, sessionID, messageID string) (MessageRecord, bool, error) {
	var m MessageRecord
	var fromMeInt int
	err := s.DB.QueryRowContext(
		ctx,
		`SELECT session_id, id, chat_jid, sender_jid, sender_name, from_me, msg_type, body, timestamp, status, media_meta, transcript
		 FROM messages
		 WHERE session_id = ? AND id = ?`,
		sessionID,
		messageID,
	).Scan(
		&m.SessionID,
		&m.ID,
		&m.ChatJID,
		&m.SenderJID,
		&m.SenderName,
		&fromMeInt,
		&m.MsgType,
		&m.Body,
		&m.Timestamp,
		&m.Status,
		&m.MediaMeta,
		&m.Transcript,
	)
	if err == sql.ErrNoRows {
		return MessageRecord{}, false, nil
	}
	if err != nil {
		return MessageRecord{}, false, err
	}
	m.FromMe = fromMeInt == 1
	m.CanTranscribe = m.MsgType == "audio" && m.MediaMeta != ""
	return m, true, nil
}

// UpdateMessageTranscript stores the cached transcription text for a message.
func (s *Store) UpdateMessageTranscript(ctx context.Context, sessionID, messageID, transcript string) error {
	_, err := s.DB.ExecContext(
		ctx,
		`UPDATE messages SET transcript = ? WHERE session_id = ? AND id = ?`,
		transcript,
		sessionID,
		messageID,
	)
	return err
}

// GetTranscript returns a cached audio transcript for a generic scope/message pair (e.g. Telegram chats).
func (s *Store) GetTranscript(ctx context.Context, scope, messageID string) (string, bool, error) {
	if scope == "" || messageID == "" {
		return "", false, nil
	}
	var transcript string
	err := s.DB.QueryRowContext(
		ctx,
		`SELECT transcript FROM transcript_cache WHERE scope = ? AND message_id = ?`,
		scope,
		messageID,
	).Scan(&transcript)
	if err == sql.ErrNoRows {
		return "", false, nil
	}
	if err != nil {
		return "", false, err
	}
	return transcript, transcript != "", nil
}

// ListTranscripts returns cached transcripts indexed by message ID for the given scope and IDs.
func (s *Store) ListTranscripts(ctx context.Context, scope string, messageIDs []string) (map[string]string, error) {
	out := make(map[string]string)
	if scope == "" || len(messageIDs) == 0 {
		return out, nil
	}
	placeholders := make([]string, 0, len(messageIDs))
	args := make([]interface{}, 0, len(messageIDs)+1)
	args = append(args, scope)
	for _, id := range messageIDs {
		if id == "" {
			continue
		}
		placeholders = append(placeholders, "?")
		args = append(args, id)
	}
	if len(placeholders) == 0 {
		return out, nil
	}

	query := `SELECT message_id, transcript FROM transcript_cache WHERE scope = ? AND message_id IN (` + strings.Join(placeholders, ",") + `)`
	rows, err := s.DB.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	for rows.Next() {
		var id, transcript string
		if err := rows.Scan(&id, &transcript); err != nil {
			return nil, err
		}
		if transcript != "" {
			out[id] = transcript
		}
	}
	return out, rows.Err()
}

// SaveTranscript upserts a cached audio transcript for a generic scope/message pair.
func (s *Store) SaveTranscript(ctx context.Context, scope, messageID, transcript string) error {
	if scope == "" || messageID == "" || transcript == "" {
		return nil
	}
	_, err := s.DB.ExecContext(
		ctx,
		`INSERT INTO transcript_cache (scope, message_id, transcript, updated_at)
		 VALUES (?, ?, ?, ?)
		 ON CONFLICT(scope, message_id) DO UPDATE SET
		   transcript = excluded.transcript,
		   updated_at = excluded.updated_at`,
		scope,
		messageID,
		transcript,
		time.Now().Unix(),
	)
	return err
}

// LookupIdempotency checks whether a clientMsgId was already processed.
func (s *Store) LookupIdempotency(ctx context.Context, sessionID, clientMsgID string) (messageID string, timestamp int64, found bool, err error) {
	if clientMsgID == "" {
		return "", 0, false, nil
	}
	row := s.DB.QueryRowContext(
		ctx,
		`SELECT message_id, timestamp FROM idempotency WHERE session_id = ? AND client_msg_id = ?`,
		sessionID,
		clientMsgID,
	)
	err = row.Scan(&messageID, &timestamp)
	if err == sql.ErrNoRows {
		return "", 0, false, nil
	}
	if err != nil {
		return "", 0, false, err
	}
	return messageID, timestamp, true, nil
}

// SaveIdempotency records a processed clientMsgId to prevent duplicate message sends on retries.
func (s *Store) SaveIdempotency(ctx context.Context, sessionID, clientMsgID, messageID string, timestamp int64) error {
	if clientMsgID == "" {
		return nil
	}
	_, err := s.DB.ExecContext(
		ctx,
		`INSERT OR IGNORE INTO idempotency (session_id, client_msg_id, message_id, timestamp) VALUES (?, ?, ?, ?)`,
		sessionID,
		clientMsgID,
		messageID,
		timestamp,
	)
	return err
}

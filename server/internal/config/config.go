package config

import (
	"os"
	"path/filepath"
	"strconv"
	"strings"
)

// Config holds runtime configuration loaded from environment variables.
type Config struct {
	Port             string
	DataDir          string
	APITokens        []string
	DefaultPairPhone string
	DefaultSessionID string
	LogLevel         string
	TelegramAPIID    int
	TelegramAPIHash  string
	GeminiAPIKey     string
	GeminiModel      string
}

// Load reads server configuration from environment variables with safe defaults.
func Load() Config {
	port := strings.TrimSpace(os.Getenv("PORT"))
	if port == "" {
		port = "8080"
	}

	dataDir := strings.TrimSpace(os.Getenv("DATA_DIR"))
	if dataDir == "" {
		dataDir = "/data"
	}

	var tokens []string
	for _, raw := range strings.Split(os.Getenv("API_TOKENS"), ",") {
		if t := strings.TrimSpace(raw); t != "" {
			tokens = append(tokens, t)
		}
	}
	if single := strings.TrimSpace(os.Getenv("API_TOKEN")); single != "" {
		tokens = append(tokens, single)
	}

	defaultSession := strings.TrimSpace(os.Getenv("DEFAULT_SESSION_ID"))
	if defaultSession == "" {
		defaultSession = "default"
	}

	logLevel := strings.ToUpper(strings.TrimSpace(os.Getenv("LOG_LEVEL")))
	if logLevel == "" {
		logLevel = "INFO"
	}

	tgID, _ := strconv.Atoi(strings.TrimSpace(os.Getenv("TELEGRAM_API_ID")))
	tgHash := strings.TrimSpace(os.Getenv("TELEGRAM_API_HASH"))
	geminiKey := strings.TrimSpace(os.Getenv("GEMINI_API_KEY"))
	geminiModel := strings.TrimSpace(os.Getenv("GEMINI_MODEL"))

	return Config{
		Port:             port,
		DataDir:          filepath.Clean(dataDir),
		APITokens:        tokens,
		DefaultPairPhone: strings.TrimSpace(os.Getenv("WHATSAPP_PAIR_PHONE")),
		DefaultSessionID: defaultSession,
		LogLevel:         logLevel,
		TelegramAPIID:    tgID,
		TelegramAPIHash:  tgHash,
		GeminiAPIKey:     geminiKey,
		GeminiModel:      geminiModel,
	}
}

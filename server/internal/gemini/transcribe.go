package gemini

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"
)

const (
	// DefaultModel uses Google's rolling stable Flash alias for low-latency audio transcription.
	DefaultModel = "gemini-flash-latest"
	// DefaultBaseURL points to the public Gemini Developer REST API.
	DefaultBaseURL = "https://generativelanguage.googleapis.com"
	// MaxAudioBytes caps in-memory audio payloads to protect 1 GB RAM environments and watch latency.
	MaxAudioBytes = 10 * 1024 * 1024

	transcriptionPrompt = "Transcreva fielmente o áudio a seguir no idioma em que foi falado (geralmente português do Brasil). Retorne apenas o texto transcrito, com pontuação natural e sem comentários extras. Se houver apenas silêncio, ruído ou fala incompreensível, responda exatamente: [Áudio inaudível]."
)

var (
	// ErrNotConfigured indicates GEMINI_API_KEY is missing.
	ErrNotConfigured = errors.New("GEMINI_API_KEY nao configurada no servidor")
	// ErrAudioTooLarge indicates the downloaded or declared audio exceeds MaxAudioBytes.
	ErrAudioTooLarge = errors.New("audio excede o limite de 10 MB para transcricao")
)

// Transcriber calls the Gemini REST generateContent API to transcribe short audio messages on demand.
type Transcriber struct {
	apiKey     string
	model      string
	baseURL    string
	httpClient *http.Client
}

// NewTranscriber builds a Gemini audio transcriber from environment configuration.
func NewTranscriber(apiKey, model string) *Transcriber {
	return newTranscriberWithBaseURL(apiKey, model, DefaultBaseURL)
}

func newTranscriberWithBaseURL(apiKey, model, baseURL string) *Transcriber {
	cleanModel := strings.TrimSpace(model)
	if cleanModel == "" {
		cleanModel = DefaultModel
	}
	cleanBase := strings.TrimRight(strings.TrimSpace(baseURL), "/")
	if cleanBase == "" {
		cleanBase = DefaultBaseURL
	}
	return &Transcriber{
		apiKey:  strings.TrimSpace(apiKey),
		model:   cleanModel,
		baseURL: cleanBase,
		httpClient: &http.Client{
			Timeout: 45 * time.Second,
		},
	}
}

// Configured reports whether an API key is present.
func (t *Transcriber) Configured() bool {
	return t != nil && t.apiKey != ""
}

// TranscribeAudio sends audio bytes inline to Gemini and returns the plain transcription text.
func (t *Transcriber) TranscribeAudio(ctx context.Context, audioBytes []byte, mimeType string) (string, error) {
	if !t.Configured() {
		return "", ErrNotConfigured
	}
	if len(audioBytes) == 0 {
		return "", errors.New("audio vazio")
	}
	if len(audioBytes) > MaxAudioBytes {
		return "", ErrAudioTooLarge
	}

	reqPayload := generateContentRequest{
		Contents: []contentItem{
			{
				Parts: []partItem{
					{Text: transcriptionPrompt},
					{
						InlineData: &inlineData{
							MimeType: NormalizeAudioMimeType(mimeType),
							Data:     base64.StdEncoding.EncodeToString(audioBytes),
						},
					},
				},
			},
		},
		GenerationConfig: &generationConfig{
			Temperature: 0,
		},
	}

	bodyBytes, err := json.Marshal(reqPayload)
	if err != nil {
		return "", fmt.Errorf("serializar requisicao gemini: %w", err)
	}

	endpoint := fmt.Sprintf("%s/v1beta/models/%s:generateContent", t.baseURL, url.PathEscape(t.model))
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(bodyBytes))
	if err != nil {
		return "", fmt.Errorf("criar requisicao gemini: %w", err)
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("x-goog-api-key", t.apiKey)

	resp, err := t.httpClient.Do(req)
	if err != nil {
		return "", fmt.Errorf("chamar gemini api: %w", err)
	}
	defer resp.Body.Close()

	respBytes, err := io.ReadAll(io.LimitReader(resp.Body, 2*1024*1024))
	if err != nil {
		return "", fmt.Errorf("ler resposta gemini: %w", err)
	}

	var parsed generateContentResponse
	if err := json.Unmarshal(respBytes, &parsed); err != nil {
		if resp.StatusCode >= 400 {
			return "", fmt.Errorf("gemini api HTTP %d", resp.StatusCode)
		}
		return "", fmt.Errorf("decodificar resposta gemini: %w", err)
	}

	if parsed.Error != nil {
		msg := strings.TrimSpace(parsed.Error.Message)
		if msg == "" {
			msg = fmt.Sprintf("HTTP %d", resp.StatusCode)
		}
		return "", fmt.Errorf("gemini api: %s", msg)
	}
	if resp.StatusCode >= 400 {
		return "", fmt.Errorf("gemini api HTTP %d", resp.StatusCode)
	}

	var parts []string
	for _, cand := range parsed.Candidates {
		for _, p := range cand.Content.Parts {
			if txt := strings.TrimSpace(p.Text); txt != "" {
				parts = append(parts, txt)
			}
		}
		if len(parts) > 0 {
			break
		}
	}

	transcript := strings.TrimSpace(strings.Join(parts, "\n"))
	if transcript == "" {
		return "", errors.New("gemini retornou transcricao vazia")
	}
	return transcript, nil
}

// NormalizeAudioMimeType strips codec parameters (e.g. "audio/ogg; codecs=opus" -> "audio/ogg").
func NormalizeAudioMimeType(raw string) string {
	base := strings.TrimSpace(strings.Split(raw, ";")[0])
	if base == "" {
		return "audio/ogg"
	}
	return strings.ToLower(base)
}

type generateContentRequest struct {
	Contents         []contentItem     `json:"contents"`
	GenerationConfig *generationConfig `json:"generationConfig,omitempty"`
}

type contentItem struct {
	Parts []partItem `json:"parts"`
}

type partItem struct {
	Text       string      `json:"text,omitempty"`
	InlineData *inlineData `json:"inlineData,omitempty"`
}

type inlineData struct {
	MimeType string `json:"mimeType"`
	Data     string `json:"data"`
}

type generationConfig struct {
	Temperature float64 `json:"temperature"`
}

type generateContentResponse struct {
	Candidates []struct {
		Content struct {
			Parts []struct {
				Text string `json:"text"`
			} `json:"parts"`
		} `json:"content"`
	} `json:"candidates"`
	Error *struct {
		Code    int    `json:"code"`
		Message string `json:"message"`
		Status  string `json:"status"`
	} `json:"error"`
}

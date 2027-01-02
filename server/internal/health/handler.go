package health

import (
	"bytes"
	"embed"
	"encoding/json"
	"image"
	"image/color"
	"image/png"
	"io/fs"
	"math"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/pely001/watch6-ios-bridge/server/internal/storage"
)

//go:embed pwa/*
var pwaFS embed.FS

var pwaIcon192PNG = buildHealthIconPNG(192)

// Handler exposes Phase 2 health telemetry APIs and the embedded iPhone PWA shell.
type Handler struct {
	store *storage.Store
}

// NewHandler creates the Phase 2 health handler bound to the SQLite store.
func NewHandler(store *storage.Store) *Handler {
	return &Handler{store: store}
}

// RegisterRoutes attaches bearer-protected health REST endpoints to the API mux.
func (h *Handler) RegisterRoutes(mux *http.ServeMux) {
	mux.HandleFunc("POST /api/v1/health/sync", h.handleSync)
	mux.HandleFunc("GET /api/v1/health/summary", h.handleSummary)
}

// RegisterPublicRoutes attaches the unauthenticated static PWA shell at /health/.
// All user health data remains behind /api/v1/health/* Bearer token authentication.
func (h *Handler) RegisterPublicRoutes(mux *http.ServeMux) {
	sub, err := fs.Sub(pwaFS, "pwa")
	if err != nil {
		return
	}

	mux.HandleFunc("GET /health", func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, "/health/", http.StatusFound)
	})
	mux.HandleFunc("GET /health/", func(w http.ResponseWriter, r *http.Request) {
		serveEmbeddedAsset(w, sub, "index.html", "text/html; charset=utf-8", false)
	})
	mux.HandleFunc("GET /health/manifest.webmanifest", func(w http.ResponseWriter, r *http.Request) {
		serveEmbeddedAsset(w, sub, "manifest.webmanifest", "application/manifest+json; charset=utf-8", false)
	})
	mux.HandleFunc("GET /health/sw.js", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Service-Worker-Allowed", "/health/")
		serveEmbeddedAsset(w, sub, "sw.js", "application/javascript; charset=utf-8", false)
	})
	mux.HandleFunc("GET /health/icon.svg", func(w http.ResponseWriter, r *http.Request) {
		serveEmbeddedAsset(w, sub, "icon.svg", "image/svg+xml", true)
	})
	mux.HandleFunc("GET /health/icon-192.png", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "image/png")
		w.Header().Set("Cache-Control", "public, max-age=86400")
		_, _ = w.Write(pwaIcon192PNG)
	})
}

func (h *Handler) handleSync(w http.ResponseWriter, r *http.Request) {
	if h.store == nil {
		writeErr(w, http.StatusServiceUnavailable, "storage indisponivel")
		return
	}
	var input storage.HealthSyncInput
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 128*1024)).Decode(&input); err != nil {
		writeErr(w, http.StatusBadRequest, "json invalido")
		return
	}
	input.Day = strings.TrimSpace(input.Day)
	input.Source = strings.TrimSpace(input.Source)

	rec, err := h.store.SaveHealthSync(r.Context(), input)
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"ok":    true,
		"today": rec,
	})
}

func (h *Handler) handleSummary(w http.ResponseWriter, r *http.Request) {
	if h.store == nil {
		writeErr(w, http.StatusServiceUnavailable, "storage indisponivel")
		return
	}
	daysLimit := 14
	if raw := strings.TrimSpace(r.URL.Query().Get("days")); raw != "" {
		if v, err := strconv.Atoi(raw); err == nil && v > 0 && v <= 90 {
			daysLimit = v
		}
	}

	todayStr := time.Now().Format("2006-01-02")
	today, err := h.store.GetDailyHealth(r.Context(), todayStr)
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	days, err := h.store.ListDailyHealth(r.Context(), daysLimit)
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	if days == nil {
		days = []storage.DailyHealthRecord{}
	}
	recentHR, err := h.store.ListRecentHeartRateSamples(r.Context(), 48)
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	if recentHR == nil {
		recentHR = []storage.HeartRateSample{}
	}

	writeJSON(w, http.StatusOK, map[string]interface{}{
		"today":            today,
		"days":             days,
		"recentHeartRates": recentHR,
		"serverTime":       time.Now().Unix(),
	})
}

func serveEmbeddedAsset(w http.ResponseWriter, sub fs.FS, name, contentType string, cacheLong bool) {
	data, err := fs.ReadFile(sub, name)
	if err != nil {
		http.NotFound(w, &http.Request{})
		return
	}
	w.Header().Set("Content-Type", contentType)
	if cacheLong {
		w.Header().Set("Cache-Control", "public, max-age=86400")
	} else {
		w.Header().Set("Cache-Control", "no-cache")
	}
	_, _ = w.Write(data)
}

func buildHealthIconPNG(size int) []byte {
	img := image.NewRGBA(image.Rect(0, 0, size, size))
	cx, cy := float64(size)/2.0, float64(size)/2.0
	outerR := float64(size) * 0.36
	innerR := float64(size) * 0.28

	bgTop := color.RGBA{R: 0x11, G: 0x2A, B: 0x24, A: 0xFF}
	bgBottom := color.RGBA{R: 0x0B, G: 0x11, B: 0x16, A: 0xFF}
	green := color.RGBA{R: 0x25, G: 0xD3, B: 0x66, A: 0xFF}
	blue := color.RGBA{R: 0x2A, G: 0xAB, B: 0xEE, A: 0xFF}
	white := color.RGBA{R: 0xF4, G: 0xFB, B: 0xF8, A: 0xFF}

	for y := 0; y < size; y++ {
		t := float64(y) / float64(size)
		bg := color.RGBA{
			R: uint8(float64(bgTop.R)*(1-t) + float64(bgBottom.R)*t),
			G: uint8(float64(bgTop.G)*(1-t) + float64(bgBottom.G)*t),
			B: uint8(float64(bgTop.B)*(1-t) + float64(bgBottom.B)*t),
			A: 0xFF,
		}
		for x := 0; x < size; x++ {
			dx := float64(x) - cx
			dy := float64(y) - cy
			dist := math.Hypot(dx, dy)
			c := bg
			if dist <= outerR && dist >= innerR {
				mix := float64(x) / float64(size)
				c = color.RGBA{
					R: uint8(float64(green.R)*(1-mix) + float64(blue.R)*mix),
					G: uint8(float64(green.G)*(1-mix) + float64(blue.G)*mix),
					B: uint8(float64(green.B)*(1-mix) + float64(blue.B)*mix),
					A: 0xFF,
				}
			}
			img.Set(x, y, c)
		}
	}

	// Draw crisp ECG pulse line across center.
	pts := [][2]float64{
		{0.27, 0.52}, {0.38, 0.52}, {0.44, 0.37},
		{0.52, 0.65}, {0.60, 0.46}, {0.65, 0.52}, {0.73, 0.52},
	}
	for i := 0; i < len(pts)-1; i++ {
		drawThickLine(img,
			pts[i][0]*float64(size), pts[i][1]*float64(size),
			pts[i+1][0]*float64(size), pts[i+1][1]*float64(size),
			float64(size)*0.025, white,
		)
	}

	var buf bytes.Buffer
	_ = png.Encode(&buf, img)
	return buf.Bytes()
}

func drawThickLine(img *image.RGBA, x0, y0, x1, y1, radius float64, c color.RGBA) {
	steps := int(math.Ceil(math.Hypot(x1-x0, y1-y0) * 2))
	if steps < 1 {
		steps = 1
	}
	rInt := int(math.Ceil(radius))
	b := img.Bounds()
	for i := 0; i <= steps; i++ {
		t := float64(i) / float64(steps)
		px := x0 + (x1-x0)*t
		py := y0 + (y1-y0)*t
		for dy := -rInt; dy <= rInt; dy++ {
			for dx := -rInt; dx <= rInt; dx++ {
				if math.Hypot(float64(dx), float64(dy)) <= radius {
					ix, iy := int(math.Round(px))+dx, int(math.Round(py))+dy
					if ix >= b.Min.X && ix < b.Max.X && iy >= b.Min.Y && iy < b.Max.Y {
						img.Set(ix, iy, c)
					}
				}
			}
		}
	}
}

func writeJSON(w http.ResponseWriter, code int, payload interface{}) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(payload)
}

func writeErr(w http.ResponseWriter, code int, msg string) {
	writeJSON(w, code, map[string]string{"error": msg})
}

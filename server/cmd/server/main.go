package main

import (
	"context"
	"encoding/json"
	"errors"
	"log"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/pely001/watch6-ios-bridge/server/internal/auth"
	"github.com/pely001/watch6-ios-bridge/server/internal/config"
	"github.com/pely001/watch6-ios-bridge/server/internal/health"
	"github.com/pely001/watch6-ios-bridge/server/internal/storage"
	"github.com/pely001/watch6-ios-bridge/server/internal/telegram"
	"github.com/pely001/watch6-ios-bridge/server/internal/whatsapp"
)

const version = "1.0.0"

func main() {
	cfg := config.Load()
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	if len(cfg.APITokens) == 0 {
		log.Println("[warn] API_TOKEN nao configurado! Rotas protegidas responderao 503 ate definir API_TOKEN.")
	}

	appStore, err := storage.Open(ctx, cfg.DataDir)
	if err != nil {
		log.Fatalf("falha ao abrir storage SQLite: %v", err)
	}
	defer func() { _ = appStore.Close() }()

	waMgr, err := whatsapp.NewManager(ctx, appStore, cfg.DataDir, cfg.DefaultSessionID, cfg.LogLevel)
	if err != nil {
		log.Fatalf("falha ao inicializar whatsmeow manager: %v", err)
	}

	go waMgr.StartAll(ctx, cfg.DefaultPairPhone)

	tgSvc := telegram.NewService(cfg.TelegramAPIID, cfg.TelegramAPIHash, cfg.DataDir, appStore)
	tgSvc.Start(ctx)

	protectedMux := http.NewServeMux()
	whatsapp.NewHandler(waMgr, appStore).RegisterRoutes(protectedMux)
	telegram.NewHandler(tgSvc).RegisterRoutes(protectedMux)
	health.NewHandler().RegisterRoutes(protectedMux)

	rootMux := http.NewServeMux()
	// Unauthenticated liveness probe for Docker HEALTHCHECK and quick reachability check.
	rootMux.HandleFunc("GET /api/v1/health", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]interface{}{
			"ok":      true,
			"version": version,
		})
	})
	rootMux.Handle("/api/v1/", auth.BearerMiddleware(cfg.APITokens, protectedMux))

	srv := &http.Server{
		Addr:              ":" + cfg.Port,
		Handler:           rootMux,
		ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout:       20 * time.Second,
		WriteTimeout:      25 * time.Second,
		IdleTimeout:       60 * time.Second,
	}

	go func() {
		log.Printf("bridge-server v%s ouvindo em :%s (data=%s)", version, cfg.Port, cfg.DataDir)
		if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
			log.Fatalf("erro no servidor HTTP: %v", err)
		}
	}()

	<-ctx.Done()
	log.Println("encerrando bridge-server...")

	shutdownCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	_ = srv.Shutdown(shutdownCtx)
	tgSvc.Stop()
	waMgr.StopAll()
}

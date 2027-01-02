# Watch6 Bridge Server (`/server`)

> **Uso pessoal / experimental:** este backend complementa a branch `feat/whatsapp-homeserver` do Watch6 iOS Bridge. Nunca publique seu `.env`, seu `API_TOKEN` ou o endereço real do seu servidor em repositórios públicos.

Backend modular em Go (`whatsmeow` + `gotd/td` + SQLite via `modernc.org/sqlite`) para o servidor pessoal do **Watch6-iOS-Bridge** (WhatsApp, Telegram, Transcrição Gemini, Agenda de Contatos e Saúde + PWA).

## 1. Subir no Servidor (Docker)

```bash
cd server
cp .env.example .env
# Gere um token forte (64 hex chars) e coloque em API_TOKEN no .env:
openssl rand -hex 32
```

Opcionalmente, preencha `WHATSAPP_PAIR_PHONE` no `.env` (ex.: `5511999999999`) para gerar o código de pareamento de 8 dígitos automaticamente no primeiro boot:

```bash
docker compose up -d --build
docker compose logs -f bridge-server
```

Nos logs aparecerá o código de 8 dígitos (`XXXX-XXXX`). No iPhone:
**WhatsApp > Ajustes > Dispositivos Conectados > Conectar um dispositivo > Conectar com número de telefone**.

## 2. Segurança recomendada na exposição de rede

- Mantenha `BIND_ADDR=127.0.0.1` no `.env` e exponha apenas via túnel HTTPS privado/controlado (**Tailscale Serve/Funnel** ou **Cloudflare Tunnel** com firewall bloqueando acesso direto na porta `8080`).
- Todas as rotas `/api/v1/*` (exceto `/api/v1/health` que retorna apenas `{"ok":true}`) exigem `Authorization: Bearer <API_TOKEN>` e possuem rate limit contra força bruta.
- A shell estática do PWA em `/health/` não contém nem exibe dados sem o `API_TOKEN`.
- Para envio rápido ao relógio via ADB local durante setup:
  ```bash
  adb shell am start -n com.pmwatch.iosbridge/.MainActivity \
    --es wa_setup_url "https://seu-host.sua-tailnet.ts.net" \
    --es wa_setup_token "SEU_TOKEN_AQUI"
  ```

## 3. Endpoints REST (`/api/v1`)

Todas as rotas abaixo (exceto `/api/v1/health`) exigem `Authorization: Bearer <API_TOKEN>`:

- `GET /api/v1/health` — liveness check (`{"ok":true}`)
- **WhatsApp:**
  - `GET /api/v1/whatsapp/sessions`, `GET /api/v1/whatsapp/status`, `POST /api/v1/whatsapp/pair`
  - `GET /api/v1/whatsapp/chats`, `GET /api/v1/whatsapp/chats/{jid}/messages`
  - `POST /api/v1/whatsapp/resolve`, `POST /api/v1/whatsapp/messages`
  - `POST /api/v1/whatsapp/messages/{messageId}/transcribe` — transcrição sob demanda via Gemini
  - `GET /api/v1/whatsapp/contacts` e `GET /api/v1/whatsapp/contacts/resolve?q=...` — agenda do WhatsApp para identificar chamadas no relógio
- **Telegram:**
  - `GET /api/v1/telegram/status`, `POST /api/v1/telegram/auth/send-code`, `POST /api/v1/telegram/auth/verify`
  - `GET /api/v1/telegram/chats`, `GET /api/v1/telegram/chats/{jid}/messages`
  - `POST /api/v1/telegram/resolve`, `POST /api/v1/telegram/messages`
  - `POST /api/v1/telegram/messages/{messageId}/transcribe`
- **Saúde & PWA:**
  - `POST /api/v1/health/sync` — grava métricas diárias e amostras de BPM
  - `GET /api/v1/health/summary?days=14` — resumo para o PWA e relógio
  - `GET /health/` — PWA estático para acompanhamento no iPhone Safari

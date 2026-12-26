# Watch6 Bridge Server (`/server`)

Backend modular em Go (`whatsmeow` + SQLite via `modernc.org/sqlite`) para o módulo **WhatsApp via Homeserver** do **Watch6-iOS-Bridge**, já estruturado com namespace reservado para a futura **Fase 2 (Saúde)**.

## 1. Subir no Homeserver (Docker)

```bash
cd server
cp .env.example .env
# Gere um token forte e coloque em API_TOKEN no .env:
openssl rand -hex 32
```

Opcionalmente, preencha `WHATSAPP_PAIR_PHONE` no `.env` (ex.: `5511999999999`) para gerar o código de pareamento de 8 dígitos automaticamente no primeiro boot:

```bash
docker compose up -d --build
docker compose logs -f bridge-server
```

Nos logs aparecerá o código de 8 dígitos (`XXXX-XXXX`). No iPhone:
**WhatsApp > Ajustes > Dispositivos Conectados > Conectar um dispositivo > Conectar com número de telefone**.

> Também é possível parear a qualquer momento via API (ou direto pela tela do relógio em **Servidor WhatsApp > Parear**):
> `POST /api/v1/whatsapp/sessions/default/pair` com `{"phone":"5511999999999"}`.

## 2. Conexão via LAN / Tailscale / Dev (`adb reverse`)

- **LAN do Homeserver:** `http://192.168.1.200:8080`
- **Tailscale do Homeserver:** `http://100.102.191.3:8080`
- **Dev local via USB/Wi-Fi ADB:** `adb reverse tcp:8080 tcp:8080` (`http://127.0.0.1:8080`)

Para enviar a URL e o Bearer Token ao relógio sem digitar tudo na tela pequena (abre uma confirmação de 1 toque no relógio):

```bash
adb shell am start -n com.pmwatch.iosbridge/.MainActivity \
  --es wa_setup_url "http://192.168.1.200:8080" \
  --es wa_setup_token "SEU_TOKEN_AQUI"
```

## 3. Produção (Tailscale Funnel ou Cloudflare Tunnel)

### Opção A — Tailscale Funnel (HTTPS automático sem domínio próprio)

1. Habilite **HTTPS Certificates** e **Funnel** no painel do Tailscale (`login.tailscale.com/admin`).
2. No homeserver, exponha a porta local `8080` via Funnel:
   ```bash
   tailscale funnel --bg 8080
   ```
3. Defina `BIND_ADDR=127.0.0.1` no `.env` (`docker compose up -d`) para restringir a porta `8080` apenas ao proxy local do Tailscale.
4. No relógio, configure `https://seu-host.sua-tailnet.ts.net` com o mesmo `API_TOKEN`.

### Opção B — Cloudflare Tunnel

Aponte o `cloudflared` para `http://127.0.0.1:8080` (ou `http://watch6-bridge-server:8080` na mesma rede Docker), defina `BIND_ADDR=127.0.0.1` no `.env` e configure no relógio a URL `https://seu-subdominio.seudominio.com` com o mesmo `API_TOKEN`.

## 4. Endpoints REST (`/api/v1`)

Todas as rotas abaixo (exceto `/api/v1/health`) exigem `Authorization: Bearer <API_TOKEN>`:

- `GET /api/v1/health` — liveness check (`{"ok":true}`)
- `GET /api/v1/whatsapp/sessions` — lista sessões configuradas
- `GET /api/v1/whatsapp/status` (ou `/sessions/{sessionId}/status`)
- `POST /api/v1/whatsapp/pair` (ou `/sessions/{sessionId}/pair`) — gera código de 8 dígitos
- `GET /api/v1/whatsapp/chats?limit=15` (ou `/sessions/{sessionId}/chats`)
- `GET /api/v1/whatsapp/chats/{jid}/messages?limit=20` (ou `/sessions/{sessionId}/chats/{jid}/messages`)
- `POST /api/v1/whatsapp/resolve` (ou `/sessions/{sessionId}/resolve`) — resolve notificação ANCS para JID
- `POST /api/v1/whatsapp/messages` (ou `/sessions/{sessionId}/messages`) — envia texto idempotente (`clientMsgId`)
- `GET /api/v1/telegram/status` — estado da sessão MTProto (requer `TELEGRAM_API_ID` e `TELEGRAM_API_HASH` no `.env`)
- `POST /api/v1/telegram/auth/send-code` e `POST /api/v1/telegram/auth/verify` — login via código + 2FA
- `GET /api/v1/telegram/chats`, `GET /api/v1/telegram/chats/{jid}/messages`, `POST /api/v1/telegram/resolve`, `POST /api/v1/telegram/messages`
- `GET /api/v1/health/summary` — reservado para a Fase 2 (Saúde)

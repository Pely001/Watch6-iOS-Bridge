# Watch6 iOS Bridge — Edição Pessoal com Servidor (`feat/whatsapp-homeserver`)

> ⚠️ **Aviso importante:** esta branch contém recursos **experimentais**, pensados para **uso pessoal**, e **exige um servidor próprio rodando** (código em [`server/`](server/README.md)) para a maioria das funções extras abaixo.
>
> 👉 **Procurando a versão pública e estável só via Bluetooth (sem precisar de servidor)?** Use a branch principal **[`main`](../../tree/main)**!

---

## O que esta versão adiciona além da branch `main`

Além de toda a ponte Bluetooth **ANCS** (notificações, chamadas Atender/Recusar e Player offline com controle de volume pelo arco), esta branch implementa módulos conectados ao seu servidor pessoal em Go:

- **WhatsApp e Telegram no relógio (com atalhos próprios):** lista de conversas, visualização de mensagens, resposta por voz/ditado e sincronização de leitura com o servidor (`whatsmeow` e `gotd/td`).
- **Transcrição de áudio sob demanda (experimental):** usa a API do Gemini no servidor para transcrever áudios recebidos no WhatsApp e Telegram direto na tela do relógio.
- **Identificador de chamadas pela agenda do WhatsApp:** cruza o número recebido via ANCS com o cache offline sincronizado do `whatsmeow` no servidor (além de fallback opcional para a agenda local do relógio).
- **Módulo Saúde + PWA (`/health/`) (experimental):** coleta passos (`TYPE_STEP_COUNTER` + Health Services), calorias, distância, andares, elevação, sono básico e batimentos cardíacos (passivo + medição sob demanda), exibindo tudo em um painel **PWA** acessível pelo Safari do iPhone.

---

## Pré-requisitos obrigatórios desta branch

1. **Subir o servidor Go em [`server/`](server/README.md):** via Docker em VPS/VM (ex.: Google Cloud `e2-micro`) ou homeserver com túnel HTTPS privado (Tailscale Serve/Funnel ou Cloudflare Tunnel).
2. **Configurar segredos apenas localmente:** crie seu `.env` fora do Git com `API_TOKEN` forte (e, opcionalmente, `TELEGRAM_API_ID`, `TELEGRAM_API_HASH` e `GEMINI_API_KEY`). **Nunca** exponha sua URL real, tokens ou porta `8080` aberta publicamente sem autenticação/túnel.
3. **Compilar e instalar no relógio via ADB:**
   ```bash
   cd wear-app
   ./gradlew testDebugUnitTest assembleRelease
   ```
   E configurar URL + `API_TOKEN` na tela **Servidor WhatsApp** do relógio (ou via intent `wa_setup_url` / `wa_setup_token` documentado em [`server/README.md`](server/README.md)).

---

## Testes

```bash
# Backend Go (dentro de server/)
CGO_ENABLED=0 go test -v ./... && CGO_ENABLED=0 go vet ./...

# App Wear OS (dentro de wear-app/)
cd wear-app && ./gradlew testDebugUnitTest assembleRelease
```

# Watch6 iOS Bridge

Receba as notificações, controle suas músicas e atenda chamadas do seu **iPhone (iOS)** direto no **Samsung Galaxy Watch** (ou qualquer relógio **Wear OS 3+**) **100% via Bluetooth**, **sem precisar instalar nenhum aplicativo no iPhone** e **sem servidor**.

O aplicativo roda inteiramente no relógio usando os protocolos nativos da Apple via Bluetooth Low Energy (BLE): **ANCS** (*Apple Notification Center Service*) e **AMS** (*Apple Media Service*).

> 💡 Quer apenas a versão estável e direta só via Bluetooth? Você está no lugar certo (`main`).
> *(Recursos experimentais de uso pessoal que dependem de servidor próprio — como WhatsApp/Telegram/Saúde/PWA — ficam separados em outra branch.)*

---

## Recursos (`v1.2.0`)

- **Zero app no iPhone e zero internet:** tudo funciona direto pelos Ajustes de Bluetooth do iOS.
- **Notificações em tempo real (ANCS):** alertas por app com ícone, cor, **Somente Novas** (ignora histórico antigo ao conectar) e **Marcar lida** sincronizado com a Central de Notificações do iPhone.
- **Chamadas recebidas com tela cheia:** toca/vibra no relógio com botões **Atender** e **Recusar** direto no iPhone *(com suporte opcional à agenda de contatos do próprio relógio se a permissão Contatos for concedida)*.
- **Player offline Bluetooth (AMS) com atalho próprio (`Player`):** controle Spotify, Apple Music e outros players do iPhone (`Play/Pause`, `Próxima`, `Anterior`, `Aleatório`), veja faixa/artista/progresso na tela e **gire o arco/bisel do relógio para aumentar e abaixar o volume**.
- **Conexão automática e estável:** reconecta ao iPhone pareado ao iniciar ou reiniciar o relógio, protege contra desconexões e oferece atalho **Liberar 2º Plano**.
- **Assinatura Release única:** atualizações podem ser instaladas por cima sem perder pareamento ou configurações.

---

## Download

Baixe a versão mais recente na página de **Releases**:

- [**Baixar `Watch6-iOS-Bridge-v1.2.0.apk` (Releases)**](https://github.com/Pely001/Watch6-iOS-Bridge/releases/latest)
- Scripts instaladores automáticos no repositório:
  - Windows: [`installer/instalar-windows.bat`](installer/instalar-windows.bat)
  - Mac / Linux: [`installer/instalar-mac-linux.sh`](installer/instalar-mac-linux.sh)

---

## Passo 1 — Preparar o relógio (1 minuto)

1. Conecte o relógio no **mesmo Wi-Fi** que você vai usar na instalação.
2. No relógio, vá em **Configurações > Sobre o relógio > Informações do software**.
3. Toque **7 vezes seguidas** em **Número da versão** até aparecer *"Modo desenvolvedor ativado"*.
4. Volte para **Configurações**, role até o final e abra **Opções do desenvolvedor**.
5. Ative **Depuração ADB** e depois **Depuração por Wi-Fi**.

---

## Passo 2 — Escolher como instalar no relógio

### Opção 1 — Computador (Windows, Mac ou Linux) — *Mais fácil e rápido*

Os scripts abaixo baixam o **ADB oficial do Google** e o **APK** automaticamente e guiam todo o processo em português:

- **Windows:** baixe [`instalar-windows.bat`](installer/instalar-windows.bat) (ou baixe nos Releases) e dê **dois cliques**.
- **Mac / Linux:** baixe [`instalar-mac-linux.sh`](installer/instalar-mac-linux.sh) e execute no terminal:
  ```bash
  chmod +x instalar-mac-linux.sh
  ./instalar-mac-linux.sh
  ```

> **Dica importante:** durante o pareamento (*Depuração por Wi-Fi > Parear novo dispositivo*), mantenha a tela do relógio acesa tocando nela de leve — se a tela apagar, o relógio cancela o código na hora.

---

### Opção 2 — Sem PC e sem celular Android (direto pelo Relógio + Safari do iPhone)

> **Aviso transparente:** em alguns modelos com **Wear OS 4 / One UI 5+**, a Samsung bloqueia o instalador local quando não iniciado via ADB. Se o passo final abaixo der erro de permissão no seu relógio, use a **Opção 1 (PC)** ou a **Opção 3 (celular Android emprestado por 2 min)**.

1. No **iPhone**, baixe o arquivo [`Watch6-iOS-Bridge-v1.2.0.apk`](https://github.com/Pely001/Watch6-iOS-Bridge/releases/latest) pelo Safari (ele ficará salvo no app **Arquivos > Downloads**).
2. No **Galaxy Watch**, abra a **Google Play Store do relógio** e instale o app gratuito **AnExplorer File Manager**.
3. Conecte o iPhone e o relógio no **mesmo Wi-Fi**.
4. Abra o **AnExplorer** no relógio, vá na opção **Transferência / Wi-Fi Share** e ligue o servidor (ele mostrará um endereço como `http://192.168.x.x:xxxx`).
5. No **Safari do iPhone**, abra esse endereço e faça upload do `Watch6-iOS-Bridge-v1.2.0.apk` para o relógio.
6. No **AnExplorer** do relógio, abra a pasta **Download**, toque no APK, permita **Instalar apps desconhecidos** quando o sistema pedir e toque em **Instalar**.

---

### Opção 3 — Sem PC (usando qualquer celular Android emprestado por 2 minutos)

1. No celular Android, instale **Wear Installer 2** ou **Bugjaeger** pela Google Play Store e baixe o `Watch6-iOS-Bridge-v1.2.0.apk`.
2. Conecte no IP e porta de **Depuração por Wi-Fi** do relógio e envie o APK direto para o relógio.

*(Depois de instalar, você já pode desligar a **Depuração por Wi-Fi** e **Depuração ADB** no relógio para economizar bateria.)*

---

## Passo 3 — Conectar o relógio ao iPhone

1. No relógio, ligue **Bluetooth** e **Localização (GPS)**.
2. No iPhone, deixe a tela **desbloqueada** em **Ajustes > Bluetooth** perto do relógio.
3. Abra o app **iOS Bridge** no relógio e toque em **Buscar iPhone** (aceite todas as permissões de Dispositivos Próximos, Localização e Notificações).
4. Quando o **iPhone** aparecer na lista do relógio, toque nele para conectar.
5. Aceite o **Pedido de Emparelhamento Bluetooth** tanto no relógio quanto no iPhone.
6. Quando o iOS perguntar **"Permitir que [Relógio] receba suas notificações do iPhone?"**, toque em **Permitir**.
   - Se não aparecer o pop-up, entre em **Ajustes > Bluetooth** no iPhone, toque no **`(i)`** ao lado do relógio e ative **Compartilhar Notificações do Sistema**.
7. Quando o card principal ficar verde com **Conectado**, já está funcionando! Recomenda-se tocar também em **Liberar 2º Plano** nos Ajustes Rápidos para evitar que o relógio desconecte quando a tela apagar.

---

## Como usar o Player e Chamadas

- **Player offline (`Player`):** depois de conectado ao iPhone, dê play no Spotify/Apple Music no iPhone e abra o atalho **Player** na gaveta do relógio (ou **Player Bluetooth** no app principal). Gire o arco físico do relógio para ajustar o volume no iPhone.
- **Chamadas:** ao receber ligação no iPhone, a tela cheia aparece no relógio com **Atender** e **Recusar**. *(Opcional: nas configurações de Permissões do app **iOS Bridge** no relógio, você pode liberar **Contatos** se tiver contatos sincronizados na agenda local do relógio.)*
- **Testar notificações:** toque em **Testar Alerta** dentro do app ou bloqueie a tela do iPhone e mande uma notificação (o iOS não envia notificações ao relógio enquanto o app está aberto em primeiro plano no iPhone).

---

## Para desenvolvedores (compilar a partir do código-fonte)

```bash
cd wear-app
./gradlew testDebugUnitTest assembleDebug
```

Para assinar uma build `release` otimizada com R8 (`isMinifyEnabled = true`, `isShrinkResources = true`), crie `wear-app/keystore.properties` (ignorado pelo Git) apontando para sua keystore `.jks` e execute `./gradlew assembleRelease`.

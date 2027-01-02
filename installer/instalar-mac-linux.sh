#!/usr/bin/env bash
set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APK_URL="https://github.com/Pely001/Watch6-iOS-Bridge/releases/latest/download/Watch6-iOS-Bridge-v1.2.0.apk"

echo "=================================================="
echo "  Watch6 iOS Bridge - Instalador (Mac / Linux)"
echo "=================================================="
echo

APK_FILE=""
for candidate in "$SCRIPT_DIR"/Watch6-iOS-Bridge*.apk "$SCRIPT_DIR"/*.apk "$SCRIPT_DIR/../dist/Watch6-iOS-Bridge-v1.2.0.apk"; do
    if [ -f "$candidate" ]; then
        APK_FILE="$candidate"
        break
    fi
done

if [ -z "$APK_FILE" ]; then
    echo "[1/4] Baixando Watch6-iOS-Bridge-v1.2.0.apk do GitHub..."
    APK_FILE="$SCRIPT_DIR/Watch6-iOS-Bridge-v1.2.0.apk"
    if ! curl -fL "$APK_URL" -o "$APK_FILE"; then
        rm -f "$APK_FILE"
        echo "ERRO: Não foi possível baixar o APK automaticamente."
        echo "Baixe manualmente em: https://github.com/Pely001/Watch6-iOS-Bridge/releases/latest"
        exit 1
    fi
fi

ADB_BIN=""
for candidate in \
    "$SCRIPT_DIR/platform-tools/adb" \
    "$HOME/Android/Sdk/platform-tools/adb" \
    "$HOME/Library/Android/sdk/platform-tools/adb"; do
    if [ -x "$candidate" ]; then
        ADB_BIN="$candidate"
        break
    fi
done

if [ -z "$ADB_BIN" ]; then
    OS_NAME="$(uname -s)"
    case "$OS_NAME" in
        Darwin) PT_ZIP_URL="https://dl.google.com/android/repository/platform-tools-latest-darwin.zip" ;;
        Linux)  PT_ZIP_URL="https://dl.google.com/android/repository/platform-tools-latest-linux.zip" ;;
        *)
            echo "Sistema não suportado automaticamente ($OS_NAME). Instale o ADB oficial e rode manualmente."
            exit 1
            ;;
    esac

    echo "[2/4] Baixando Android Platform Tools oficial do Google (ADB)..."
    PT_ZIP="$SCRIPT_DIR/platform-tools.zip"
    if ! curl -fL "$PT_ZIP_URL" -o "$PT_ZIP"; then
        rm -f "$PT_ZIP"
        echo "ERRO: Falha ao baixar Platform Tools."
        exit 1
    fi
    if command -v unzip >/dev/null 2>&1; then
        unzip -oq "$PT_ZIP" -d "$SCRIPT_DIR"
    else
        python3 -m zipfile -e "$PT_ZIP" "$SCRIPT_DIR"
    fi
    rm -f "$PT_ZIP"
    chmod +x "$SCRIPT_DIR/platform-tools/adb"
    ADB_BIN="$SCRIPT_DIR/platform-tools/adb"
fi

echo "Usando APK: $APK_FILE"
echo "Usando ADB: $ADB_BIN"
echo
echo "IMPORTANTE no Galaxy Watch antes de continuar:"
echo "  1. Conecte o relógio no MESMO Wi-Fi deste computador."
echo "  2. Ative Configurações > Opções do desenvolvedor > Depuração ADB e Depuração por Wi-Fi."
echo "  3. Mantenha a tela do relógio acesa durante o processo."
echo

read -r -p "Digite o IP do relógio (ex: 192.168.1.15): " WATCH_IP
if [ -z "$WATCH_IP" ]; then
    echo "IP inválido."
    exit 1
fi

read -r -p "Primeira vez neste computador? Deseja parear com código? [s/N]: " NEED_PAIR
if [[ "$NEED_PAIR" =~ ^[Ss]$ ]]; then
    echo
    echo "No relógio, entre em: Depuração por Wi-Fi > Parear novo dispositivo"
    read -r -p "Digite a PORTA de pareamento: " PAIR_PORT
    read -r -p "Digite o CÓDIGO de 6 dígitos: " PAIR_CODE
    if ! "$ADB_BIN" pair "${WATCH_IP}:${PAIR_PORT}" "$PAIR_CODE"; then
        echo "ERRO: O pareamento falhou. Confira se a tela do relógio não apagou e tente novamente."
        exit 1
    fi
    echo "Volte uma tela no relógio (Depuração por Wi-Fi) para ver a porta principal."
    echo
fi

read -r -p "Digite a PORTA principal exibida em 'Endereço IP e porta': " CONN_PORT
if [ -z "$CONN_PORT" ]; then
    echo "Porta inválida."
    exit 1
fi

TARGET="${WATCH_IP}:${CONN_PORT}"
echo "[3/4] Conectando em $TARGET..."
"$ADB_BIN" connect "$TARGET"

echo "[4/4] Instalando Watch6 iOS Bridge no relógio..."
INSTALL_OUT="$("$ADB_BIN" -s "$TARGET" install -r "$APK_FILE" 2>&1)"
echo "$INSTALL_OUT"

if echo "$INSTALL_OUT" | grep -q "Success"; then
    echo
    echo "=================================================="
    echo "  INSTALAÇÃO CONCLUÍDA COM SUCESSO!"
    echo "  Já pode abrir o app 'iOS Bridge' no relógio."
    echo "=================================================="
    exit 0
fi

if echo "$INSTALL_OUT" | grep -q "INSTALL_FAILED_UPDATE_INCOMPATIBLE"; then
    echo
    echo "Existe uma versão antiga (Debug) instalada com outra assinatura."
    read -r -p "Deseja desinstalar a versão antiga e instalar a Release agora? [s/N]: " DO_UNINSTALL
    if [[ "$DO_UNINSTALL" =~ ^[Ss]$ ]]; then
        "$ADB_BIN" -s "$TARGET" uninstall com.pmwatch.iosbridge
        "$ADB_BIN" -s "$TARGET" install -r "$APK_FILE"
        exit $?
    fi
fi

exit 1

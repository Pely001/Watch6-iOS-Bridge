@echo off
chcp 65001 >nul
setlocal EnableDelayedExpansion
cd /d "%~dp0"

set "APK_URL=https://github.com/Pely001/Watch6-iOS-Bridge/releases/latest/download/Watch6-iOS-Bridge-v1.2.0.apk"
set "PT_URL=https://dl.google.com/android/repository/platform-tools-latest-windows.zip"
set "APK_FILE="
set "ADB_BIN="

echo ==================================================
echo   Watch6 iOS Bridge - Instalador para Windows
echo ==================================================
echo.

for %%F in ("%~dp0Watch6-iOS-Bridge*.apk") do set "APK_FILE=%%~fF"
if "%APK_FILE%"=="" (
    for %%F in ("%~dp0*.apk") do set "APK_FILE=%%~fF"
)
if "%APK_FILE%"=="" (
    if exist "%~dp0..\dist\Watch6-iOS-Bridge-v1.2.0.apk" (
        set "APK_FILE=%~dp0..\dist\Watch6-iOS-Bridge-v1.2.0.apk"
    )
)

if not "%APK_FILE%"=="" goto :check_adb

echo [1/4] Baixando Watch6-iOS-Bridge-v1.2.0.apk do GitHub...
set "APK_FILE=%~dp0Watch6-iOS-Bridge-v1.2.0.apk"
powershell -NoProfile -ExecutionPolicy Bypass -Command "[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12; Invoke-WebRequest -Uri '%APK_URL%' -OutFile '%APK_FILE%'"
if errorlevel 1 (
    echo ERRO: Nao foi possivel baixar o APK automaticamente.
    echo Baixe manualmente em: https://github.com/Pely001/Watch6-iOS-Bridge/releases/latest
    echo e coloque o arquivo .apk na mesma pasta deste script.
    pause
    exit /b 1
)

:check_adb
if exist "%~dp0platform-tools\adb.exe" (
    set "ADB_BIN=%~dp0platform-tools\adb.exe"
    goto :adb_ready
)
if exist "%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe" (
    set "ADB_BIN=%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe"
    goto :adb_ready
)
where adb.exe >nul 2>&1
if not errorlevel 1 (
    set "ADB_BIN=adb.exe"
    goto :adb_ready
)

echo [2/4] Baixando Android Platform Tools oficial do Google (ADB)...
powershell -NoProfile -ExecutionPolicy Bypass -Command "[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12; Invoke-WebRequest -Uri '%PT_URL%' -OutFile '%~dp0platform-tools.zip'; Expand-Archive -Path '%~dp0platform-tools.zip' -DestinationPath '%~dp0' -Force; Remove-Item '%~dp0platform-tools.zip' -Force"
if errorlevel 1 (
    echo ERRO: Falha ao baixar Platform Tools. Baixe manualmente em:
    echo https://developer.android.com/tools/releases/platform-tools
    pause
    exit /b 1
)
set "ADB_BIN=%~dp0platform-tools\adb.exe"

:adb_ready
echo Usando APK: "%APK_FILE%"
echo Usando ADB: "%ADB_BIN%"
echo.
echo IMPORTANTE no Galaxy Watch antes de continuar:
echo  1. Conecte o relogio no MESMO Wi-Fi deste computador.
echo  2. Ative Configuracoes ^> Opcoes do desenvolvedor ^> Depuracao ADB e Depuracao por Wi-Fi.
echo  3. Mantenha a tela do relogio acesa durante o processo.
echo.

set /p "WATCH_IP=Digite o IP do relogio (ex: 192.168.1.15): "
if "%WATCH_IP%"=="" (
    echo IP invalido.
    pause
    exit /b 1
)

set /p "NEED_PAIR=Primeira vez neste PC? Deseja parear com codigo? [S/N]: "
if /i "%NEED_PAIR%"=="S" goto :do_pair
goto :do_connect

:do_pair
echo.
echo No relogio, entre em: Depuracao por Wi-Fi ^> Parear novo dispositivo
set /p "PAIR_PORT=Digite a PORTA de pareamento: "
set /p "PAIR_CODE=Digite o CODIGO de 6 digitos: "
"%ADB_BIN%" pair %WATCH_IP%:%PAIR_PORT% %PAIR_CODE%
if errorlevel 1 (
    echo Aviso: o pareamento falhou. Confira se o codigo nao expirou e tente novamente.
    pause
    exit /b 1
)
echo Volte uma tela no relogio (Depuracao por Wi-Fi) para ver a porta principal.
echo.

:do_connect
set /p "CONN_PORT=Digite a PORTA principal exibida em 'Endereco IP e porta': "
if "%CONN_PORT%"=="" (
    echo Porta invalida.
    pause
    exit /b 1
)

echo [3/4] Conectando em %WATCH_IP%:%CONN_PORT%...
"%ADB_BIN%" connect %WATCH_IP%:%CONN_PORT%
echo.
echo [4/4] Instalando Watch6 iOS Bridge no relogio...
"%ADB_BIN%" -s %WATCH_IP%:%CONN_PORT% install -r "%APK_FILE%" > "%~dp0install_log.txt" 2>&1
type "%~dp0install_log.txt"

findstr /C:"Success" "%~dp0install_log.txt" >nul
if not errorlevel 1 (
    del "%~dp0install_log.txt" >nul 2>&1
    echo.
    echo ==================================================
    echo   INSTALACAO CONCLUIDA COM SUCESSO!
    echo   Ja pode abrir o app 'iOS Bridge' no relogio.
    echo ==================================================
    pause
    exit /b 0
)

findstr /C:"INSTALL_FAILED_UPDATE_INCOMPATIBLE" "%~dp0install_log.txt" >nul
if not errorlevel 1 (
    del "%~dp0install_log.txt" >nul 2>&1
    echo.
    echo Existe uma versao antiga (Debug) instalada com outra assinatura.
    set /p "DO_UNINSTALL=Deseja desinstalar a versao antiga e instalar a Release agora? [S/N]: "
    if /i "!DO_UNINSTALL!"=="S" (
        "%ADB_BIN%" -s %WATCH_IP%:%CONN_PORT% uninstall com.pmwatch.iosbridge
        "%ADB_BIN%" -s %WATCH_IP%:%CONN_PORT% install -r "%APK_FILE%"
        pause
        exit /b 0
    )
)

del "%~dp0install_log.txt" >nul 2>&1
echo.
echo Falha na instalacao. Verifique se o relogio esta no mesmo Wi-Fi e tente novamente.
pause
exit /b 1

@echo off
setlocal
cd /d "%~dp0"
if not defined TELEGRAM_BOT_TOKEN_FILE if exist "telegram-data\pc-token-path.txt" set /p TELEGRAM_BOT_TOKEN_FILE=<"telegram-data\pc-token-path.txt"
if not defined MANGA_DL_PC_QUEUE if exist "G:\Meu Drive\" set "MANGA_DL_PC_QUEUE=G:\Meu Drive\MangaDL-Fila"
if not defined MANGA_DL_PC_QUEUE (
    echo Defina MANGA_DL_PC_QUEUE com a pasta sincronizada da VM.
    exit /b 1
)
if not exist "%MANGA_DL_PC_QUEUE%\" mkdir "%MANGA_DL_PC_QUEUE%" || exit /b 1
set "LAUNCHER=build\install\manga-dl\bin\manga-dl.bat"
if not exist "%LAUNCHER%" set "LAUNCHER=bin\manga-dl.bat"
if not exist "%LAUNCHER%" (
    echo Instale a distribuicao com gradlew.bat installDist ou extraia o ZIP completo.
    exit /b 1
)
call "%LAUNCHER%" --receber-pc %*
exit /b %errorlevel%

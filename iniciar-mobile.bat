@echo off
setlocal
cd /d "%~dp0"
if not defined TELEGRAM_BOT_TOKEN_FILE if exist "telegram-data\pc-token-path.txt" set /p TELEGRAM_BOT_TOKEN_FILE=<"telegram-data\pc-token-path.txt"
set "LAUNCHER=build\install\manga-dl\bin\manga-dl.bat"
if not exist "%LAUNCHER%" set "LAUNCHER=bin\manga-dl.bat"
call "%LAUNCHER%" --mobile
pause

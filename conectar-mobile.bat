@echo off
setlocal
where.exe cloudflared.exe >nul 2>&1
if errorlevel 1 (
    echo Instale o cloudflared no PC ou use seu proprio proxy HTTPS.
    pause
    exit /b 1
)
curl.exe --noproxy "*" -sS --max-time 5 -D - -o NUL http://127.0.0.1:8787/ | findstr.exe /I /C:"Manga DL" >nul
if errorlevel 1 (
    echo Abra iniciar-mobile.bat primeiro. O leitor protegido deve estar na porta 8787.
    pause
    exit /b 1
)
echo Isto cria uma URL publica temporaria via Cloudflare para o leitor protegido por senha.
echo A Cloudflare intermedia as conexoes. Nao compartilhe a senha com desconhecidos.
echo Feche o tunel com Ctrl+C antes de encerrar o leitor.
choice /C SN /N /M "Criar link HTTPS temporario? [S/N] "
if not "%ERRORLEVEL%"=="1" exit /b 0
cloudflared.exe tunnel --url http://127.0.0.1:8787
pause

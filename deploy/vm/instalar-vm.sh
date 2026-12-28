#!/usr/bin/env bash
# Instala o manga-dl + bot do Telegram numa VM Linux (Oracle Cloud Always Free, Google e2-micro etc).
# Uso: sudo bash instalar-vm.sh   (prepara o servico e deixa a partida manual)
# O token NAO fica neste script: ele e lido de /etc/manga-dl.env (criado aqui com pergunta) ou da variavel TELEGRAM_BOT_TOKEN.
set -euo pipefail

APP_DIR="${APP_DIR:-/opt/manga-dl}"
ENV_FILE="${ENV_FILE:-/etc/manga-dl.env}"
SERVICE_USER="${SERVICE_USER:-mangadl}"
SRC_DIR="$(cd "$(dirname "$0")/../.." && pwd)"
JAVA_MAJOR=21

log() { echo "[manga-dl] $*"; }
die() { echo "[manga-dl] ERRO: $*" >&2; exit 1; }
SUDO=""
if [ "$(id -u)" -ne 0 ]; then SUDO="sudo"; fi

case "${1:-}" in
  "") START=0 ;;
  --start) START=1 ;;
  *) die "Uso: sudo bash instalar-vm.sh [--start]" ;;
esac
umask 077
command -v systemctl >/dev/null || die "Esta instalacao requer systemd."
if $SUDO systemctl is-active --quiet manga-dl; then
  die "Servico ativo. Aguarde a fila, pare o servico e salve os dados da VM antes de atualizar."
fi
[ "$SRC_DIR" != "$APP_DIR" ] || die "Extraia o pacote em uma pasta separada."
[ -d "$SRC_DIR/build/install/manga-dl/bin" ] || die "Distribuicao ausente. Extraia o pacote completo."

# 1) Java 21+
if ! command -v java >/dev/null 2>&1 || [ "$(java -version 2>&1 | awk -F'"' '/version/ {split($2,a,"."); print a[1]}')" -lt "$JAVA_MAJOR" ]; then
  log "Instalando Java ${JAVA_MAJOR}..."
  if command -v apt-get >/dev/null 2>&1; then
    $SUDO apt-get update -y && $SUDO apt-get install -y openjdk-21-jre-headless unzip curl
  elif command -v dnf >/dev/null 2>&1; then
    $SUDO dnf install -y java-21-openjdk-headless unzip curl
  elif command -v yum >/dev/null 2>&1; then
    $SUDO yum install -y java-21-openjdk-headless unzip curl
  else
    die "Gerenciador de pacotes nao reconhecido. Instale Java ${JAVA_MAJOR}+ manualmente."
  fi
fi
log "Java: $(java -version 2>&1 | head -1)"

# 2) Substitua somente os executaveis. Mantenha a versao anterior separada.
$SUDO mkdir -p "$APP_DIR"
if $SUDO test -e "$APP_DIR/bin" || $SUDO test -e "$APP_DIR/lib"; then
  PREVIOUS="$APP_DIR/versao-$(date +%Y%m%d-%H%M%S)"
  $SUDO mkdir "$PREVIOUS"
  for sub in bin lib; do
    if $SUDO test -e "$APP_DIR/$sub"; then $SUDO mv "$APP_DIR/$sub" "$PREVIOUS/"; fi
  done
  if $SUDO test -f /etc/systemd/system/manga-dl.service; then
    $SUDO cp -a /etc/systemd/system/manga-dl.service "$PREVIOUS/"
  fi
  log "Versao anterior em $PREVIOUS"
fi
$SUDO cp -a "$SRC_DIR/build/install/manga-dl/." "$APP_DIR/"
$SUDO cp -a "$SRC_DIR/deploy" "$APP_DIR/"
$SUDO chmod +x "$APP_DIR/bin/manga-dl"
for worker in "$APP_DIR"/bin/manga-pages-linux-*; do
  if [ -f "$worker" ]; then $SUDO chmod +x "$worker"; fi
done

# 3) Usuario do servico
if ! id "$SERVICE_USER" >/dev/null 2>&1; then
  $SUDO useradd --system --home-dir "$APP_DIR" --shell /usr/sbin/nologin "$SERVICE_USER" || $SUDO adduser -S -h "$APP_DIR" "$SERVICE_USER"
fi
$SUDO mkdir -p "$APP_DIR/downloads" "$APP_DIR/logs" "$APP_DIR/telegram-data"
# Nunca combine o estado de dois bots. Um pacote privado so inicializa uma pasta vazia.
if [ -d "$SRC_DIR/telegram-data" ] && [ -z "$($SUDO find "$APP_DIR/telegram-data" -mindepth 1 -print -quit)" ]; then
  $SUDO cp -a "$SRC_DIR/telegram-data/." "$APP_DIR/telegram-data/"
fi
$SUDO chown -R "$SERVICE_USER":"$SERVICE_USER" "$APP_DIR"
$SUDO chmod 700 "$APP_DIR/telegram-data" "$APP_DIR/downloads" "$APP_DIR/logs"

# 4) Token do bot (fica so no /etc/manga-dl.env com permissao 600)
if ! $SUDO test -f "$ENV_FILE"; then
  OWNER="${MANGA_DL_OWNER_ID:-}"
  if ! $SUDO test -s "$APP_DIR/telegram-data/state.json"; then
    if [ -z "$OWNER" ] && [ -t 0 ]; then
      read -r -p "Seu ID numerico de usuario do Telegram: " OWNER
    fi
    [[ "$OWNER" =~ ^[1-9][0-9]{0,17}$ ]] || die "Informe MANGA_DL_OWNER_ID para o primeiro acesso."
  fi
  TOKEN="${TELEGRAM_BOT_TOKEN:-}"
  if [ -z "$TOKEN" ] && [ -t 0 ]; then
    read -rs -p "Token do BotFather (oculto): " TOKEN
    printf '\n'
  fi
  [[ "$TOKEN" =~ ^[0-9]+:[A-Za-z0-9_-]+$ ]] || die "Token ausente ou invalido."
  $SUDO install -m 600 /dev/null "$ENV_FILE"
  {
    printf 'TELEGRAM_BOT_TOKEN=%s\n' "$TOKEN"
    if [[ "$OWNER" =~ ^[1-9][0-9]{0,17}$ ]]; then printf 'MANGA_DL_OWNER_ID=%s\n' "$OWNER"; fi
  } | $SUDO tee "$ENV_FILE" >/dev/null
  unset TOKEN
else
  log "Configuracao existente preservada."
fi
$SUDO chmod 600 "$ENV_FILE"
if ! $SUDO test -s "$APP_DIR/telegram-data/state.json" && ! $SUDO grep -Eq '^MANGA_DL_OWNER_ID=[1-9][0-9]{0,17}$' "$ENV_FILE"; then
  die "Restaure o estado ou defina MANGA_DL_OWNER_ID em $ENV_FILE."
fi

# 5) Servico systemd com reinicio automatico
cat <<UNIT | $SUDO tee /etc/systemd/system/manga-dl.service >/dev/null
[Unit]
Description=manga-dl catalogo + bot do Telegram
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=${SERVICE_USER}
WorkingDirectory=${APP_DIR}
EnvironmentFile=${ENV_FILE}
ExecStart=${APP_DIR}/bin/manga-dl --telegram
Restart=always
RestartSec=10
StandardOutput=append:${APP_DIR}/logs/vm.out.log
StandardError=append:${APP_DIR}/logs/vm.err.log

[Install]
WantedBy=multi-user.target
UNIT
$SUDO systemctl daemon-reload
if [ "$START" = 1 ]; then
  $SUDO systemctl enable --now manga-dl
  sleep 4
  $SUDO systemctl is-active --quiet manga-dl || die "Falha ao iniciar. Confira os logs."
else
  log "Instalado sem iniciar. Desligue a outra instancia antes de executar sudo systemctl enable --now manga-dl"
fi
log "Logs: $APP_DIR/logs/vm.out.log e $APP_DIR/logs/manga-dl.log"

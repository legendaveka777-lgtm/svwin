#!/usr/bin/env bash
# Автоматизированный тест SvWin на устройстве через adb.
#
# Ставит APK, запускает приложение, при --connect пытается поднять VPN,
# собирает факты (tun0, dumpsys connectivity, HTTP из shell, logcat) и пишет
# отчёт в dist/device-report-<timestamp>.md + сырые логи в dist/device-logs-<timestamp>/.
#
# Использование: scripts/device-test.sh [--apk PATH] [--no-install] [--connect]
# adb берётся из $ADB, из PATH или из ~/android-sdk/platform-tools/adb.
set -euo pipefail

PKG="su.svwin"
ACTIVITY="$PKG/.MainActivity"
VPN_TIMEOUT=45
NAME="${0##*/}"

info() { printf '%s: %s\n' "$NAME" "$*"; }
warn() { printf '%s: предупреждение: %s\n' "$NAME" "$*" >&2; }
die()  { printf '%s: ошибка: %s\n' "$NAME" "$*" >&2; exit 1; }

trap 'rc=$?; printf "%s: ошибка: команда «%s» завершилась с кодом %s\n" "$NAME" "$BASH_COMMAND" "$rc" >&2; exit 1' ERR

usage() {
  cat <<EOF
$NAME - автоматизированный тест SvWin на устройстве через adb.

Использование:
  $NAME [--apk PATH] [--no-install] [--connect]

Опции:
  --apk PATH    APK для установки (по умолчанию самый свежий dist/SvWin-*-arm64.apk)
  --no-install  не устанавливать APK, тестировать уже установленное приложение
  --connect     нажать «Подключить» и дождаться VPN (нужна настроенная подписка/сервер)
  -h, --help    эта справка

Переменные окружения:
  ADB           путь к adb (по умолчанию из PATH или ~/android-sdk/platform-tools/adb)
  ANDROID_SERIAL  серийный номер устройства, если подключено несколько

Результат: dist/device-report-<timestamp>.md, dist/device-logs-<timestamp>/
Код возврата: 0 - все запрошенные проверки прошли, 1 - любая проверка с ❌ или ошибка.
EOF
}

# --- маскировка секретов -------------------------------------------------------

# URL, UUID, JWT и длинные base64/hex-подобные токены не должны попадать ни в
# отчёт, ни в сохранённые логи.
mask() {
  sed -E \
    -e 's#[A-Za-z][A-Za-z0-9+.-]*://[^[:space:]]+#<URL>#g' \
    -e 's#[^[:space:]]*/sub/[^[:space:]]+#<SUB_URL>#g' \
    -e 's#eyJ[A-Za-z0-9_-]*\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+#<JWT>#g' \
    -e 's#[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}#<UUID>#g' \
    -e 's#[A-Za-z0-9_+=-]{32,}#<TOKEN>#g'
}

# Маскирует все файлы каталога на месте.
mask_logs() {
  local dir=$1 f
  for f in "$dir"/*; do
    [ -f "$f" ] || continue
    mask <"$f" >"$f.masked"
    mv "$f.masked" "$f"
  done
}

# --- аргументы ----------------------------------------------------------------

APK_ARG=""
DO_INSTALL=1
DO_CONNECT=0

while [ $# -gt 0 ]; do
  case "$1" in
    --apk)
      [ $# -ge 2 ] || die "--apk требует путь к файлу"
      APK_ARG=$2
      shift 2
      ;;
    --apk=*)
      APK_ARG=${1#--apk=}
      shift
      ;;
    --no-install)
      DO_INSTALL=0
      shift
      ;;
    --connect)
      DO_CONNECT=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    -*)
      die "неизвестный флаг: $1 (см. --help)"
      ;;
    *)
      [ -z "$APK_ARG" ] || die "лишний аргумент: $1"
      APK_ARG=$1
      shift
      ;;
  esac
done

# --- adb и устройство ---------------------------------------------------------

if [ "$DO_INSTALL" = 0 ] && [ -n "$APK_ARG" ]; then
  warn "--no-install: APK ($APK_ARG) не используется"
fi

resolve_adb() {
  if [ -n "${ADB:-}" ]; then
    [ -x "$ADB" ] || die "ADB=$ADB не найден или не исполняемый"
    printf '%s' "$ADB"
  elif command -v adb >/dev/null 2>&1; then
    command -v adb
  elif [ -x "$HOME/android-sdk/platform-tools/adb" ]; then
    printf '%s' "$HOME/android-sdk/platform-tools/adb"
  else
    die "adb не найден: установи Android platform-tools или задай ADB=/path/to/adb"
  fi
}

ADB_BIN=$(resolve_adb)
info "adb: $ADB_BIN"

DEVICE_LINES=$("$ADB_BIN" devices | sed -e '1d' -e '/^[[:space:]]*$/d')

if [ -n "${ANDROID_SERIAL:-}" ]; then
  # Точное сравнение серийника, без интерпретации его как regex.
  DEVICE_LINES=$(printf '%s\n' "$DEVICE_LINES" | awk -v s="$ANDROID_SERIAL" '$1 == s')
  [ -n "$DEVICE_LINES" ] || die "ANDROID_SERIAL=$ANDROID_SERIAL не найден в 'adb devices'"
fi

DEVICE_COUNT=$(printf '%s\n' "$DEVICE_LINES" | grep -c . || true)
if [ "$DEVICE_COUNT" -eq 0 ]; then
  die "нет подключённых устройств: подключи телефон по USB и разреши отладку (см. docs/device-testing.md)"
elif [ "$DEVICE_COUNT" -gt 1 ]; then
  printf '%s\n' "$DEVICE_LINES" >&2
  die "подключено несколько устройств: оставь одно или задай ANDROID_SERIAL=<serial>"
fi

SERIAL=$(printf '%s\n' "$DEVICE_LINES" | awk '{print $1}')
DEV_STATE=$(printf '%s\n' "$DEVICE_LINES" | awk '{print $2}')

case "$DEV_STATE" in
  device) ;;
  unauthorized)
    die "устройство $SERIAL не авторизовано: подтверди «Разрешить отладку по USB» на телефоне"
    ;;
  offline)
    die "устройство $SERIAL offline: переподключи кабель или выполни 'adb kill-server && adb start-server'"
    ;;
  *)
    die "устройство $SERIAL в состоянии '$DEV_STATE' (ожидалось 'device')"
    ;;
esac

adb_() { "$ADB_BIN" -s "$SERIAL" "$@"; }

if command -v timeout >/dev/null 2>&1; then
  timeout 30 "$ADB_BIN" -s "$SERIAL" wait-for-device || warn "adb wait-for-device не ответил за 30 с"
else
  adb_ wait-for-device
fi
BOOTED=$(adb_ shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)
[ "$BOOTED" = "1" ] || warn "sys.boot_completed=$BOOTED: устройство могло ещё не загрузиться"

MODEL=$(adb_ shell getprop ro.product.model | tr -d '\r')
ANDROID_VER=$(adb_ shell getprop ro.build.version.release | tr -d '\r')
SDK=$(adb_ shell getprop ro.build.version.sdk | tr -d '\r')
ABI=$(adb_ shell getprop ro.product.cpu.abi | tr -d '\r')
ABILIST=$(adb_ shell getprop ro.product.cpu.abilist | tr -d '\r')
CHARACTERISTICS=$(adb_ shell getprop ro.build.characteristics | tr -d '\r')
IS_EMU=0
if [ "$(adb_ shell getprop ro.kernel.qemu | tr -d '\r')" = "1" ] || printf '%s' "$CHARACTERISTICS" | grep -q emulator; then
  IS_EMU=1
fi

info "устройство: $MODEL · Android $ANDROID_VER (API $SDK) · ABI $ABI$([ "$IS_EMU" = 1 ] && printf ' · эмулятор')"
if [ "$IS_EMU" = 1 ]; then
  warn "это эмулятор: ABI, Keystore, VpnService и сеть ведут себя иначе, чем на телефоне"
fi

# --- APK ----------------------------------------------------------------------

APK=""
if [ "$DO_INSTALL" = 1 ]; then
  if [ -n "$APK_ARG" ]; then
    APK=$APK_ARG
  else
    # Самый свежий dist/SvWin-*-arm64.apk по mtime; find -printf переживает пробелы в пути.
    while IFS= read -r candidate; do
      APK=$candidate
    done < <(find dist -maxdepth 1 -name 'SvWin-*-arm64.apk' -printf '%T@ %p\n' 2>/dev/null | sort -nr | sed -n '1p' | cut -d' ' -f2-)
    [ -n "$APK" ] || die "APK не найден: передай --apk <path> или положи dist/SvWin-*-arm64.apk"
  fi
  [ -f "$APK" ] || die "APK не найден: $APK"
fi

# --- каталоги отчёта ----------------------------------------------------------

# PID в имени разводит параллельные запуски в одну секунду.
TS="$(date +%Y%m%d-%H%M%S)-$$"
LOG_DIR="dist/device-logs-$TS"
REPORT="dist/device-report-$TS.md"
mkdir -p "$LOG_DIR"

{
  printf 'serial=%s\n' "$SERIAL"
  printf 'model=%s\n' "$MODEL"
  printf 'android=%s\n' "$ANDROID_VER"
  printf 'sdk=%s\n' "$SDK"
  printf 'abi=%s\n' "$ABI"
  printf 'abilist=%s\n' "$ABILIST"
  printf 'emulator=%s\n' "$IS_EMU"
} >"$LOG_DIR/device.txt"

# --- установка ----------------------------------------------------------------

RES_INSTALL="⏭ пропущено (--no-install)"
INSTALL_OK=1

if [ "$DO_INSTALL" = 1 ]; then
  info "установка: $APK"
  set +e
  INSTALL_OUT=$(adb_ install -r "$APK" 2>&1)
  INSTALL_CODE=$?
  set -e
  printf '%s\n' "$INSTALL_OUT" | mask >"$LOG_DIR/install.txt"
  if [ "$INSTALL_CODE" -ne 0 ] || ! printf '%s' "$INSTALL_OUT" | grep -q 'Success'; then
    printf '%s\n' "$INSTALL_OUT" | mask >&2
    RES_INSTALL="❌ adb install -r завершился ошибкой"
    INSTALL_OK=0
  else
    RES_INSTALL="✅ adb install -r"
  fi
fi

PKG_VERSION=$(adb_ shell dumpsys package "$PKG" 2>/dev/null | grep -m2 -E 'versionCode|versionName' | tr -d '\r' | tr '\n' ' ' | sed -E 's/[[:space:]]+/ /g; s/ $//' || true)
APP_UID=$(adb_ shell dumpsys package "$PKG" 2>/dev/null | grep -oE 'userId=[0-9]+' | sed -n '1s/userId=//p' || true)

APK_DESC="не используется"
if [ -n "$APK" ]; then
  APK_DESC="$APK"
fi

# --- запуск -------------------------------------------------------------------

RES_LAUNCH="⏭ не запускалось"
LAUNCH_OK=1

if [ -z "$(adb_ shell pm path "$PKG" 2>/dev/null | tr -d '\r')" ]; then
  RES_LAUNCH="❌ пакет $PKG не установлен"
  INSTALL_OK=0
fi

if [ "$INSTALL_OK" = 1 ]; then
  adb_ logcat -c >/dev/null 2>&1 || warn "не удалось очистить logcat"
  adb_ shell am force-stop "$PKG" >/dev/null 2>&1 || true

  info "запуск: $ACTIVITY"
  LAUNCH_OUT=$(adb_ shell am start -W -n "$ACTIVITY" 2>&1 || true)
  printf '%s\n' "$LAUNCH_OUT" >"$LOG_DIR/launch.txt"
  if printf '%s' "$LAUNCH_OUT" | grep -q 'Status: ok'; then
    RES_LAUNCH="✅ am start"
  else
    RES_LAUNCH="❌ am start: $(printf '%s' "$LAUNCH_OUT" | sed -n '1p')"
    LAUNCH_OK=0
  fi
fi

# --- UI-помощники -------------------------------------------------------------

ui_dump() {
  adb_ shell uiautomator dump /sdcard/svwin-ui.xml >/dev/null 2>&1 || return 1
  adb_ exec-out cat /sdcard/svwin-ui.xml 2>/dev/null
}

# Печатает «x1 y1 x2 y2» bounds первого узла, у которого text или content-desc
# целиком совпадает с pattern (extended regex).
ui_find_bounds() {
  local pattern=$1 xml
  xml=$(ui_dump) || return 1
  printf '%s\n' "$xml" \
    | sed 's/<node/\n<node/g' \
    | grep -E "(text|content-desc)=\"(${pattern})\"" \
    | sed -n '1p' \
    | grep -o 'bounds="\[[0-9]*,[0-9]*\]\[[0-9]*,[0-9]*\]"' \
    | sed -n '1p' \
    | sed -E 's/bounds="\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]"/\1 \2 \3 \4/'
}

# Ищет узел до 10 секунд и тапает в его центр. Без запущенного приложения не тапает.
ui_tap() {
  local pattern=$1 what=$2 i coords x1 y1 x2 y2 cx cy
  [ "$LAUNCH_OK" = 1 ] || { warn "приложение не запущено: tap «$what» пропущен"; return 1; }
  for i in $(seq 1 10); do
    coords=$(ui_find_bounds "$pattern" || true)
    if [ -n "$coords" ]; then
      read -r x1 y1 x2 y2 <<<"$coords"
      cx=$(( (x1 + x2) / 2 ))
      cy=$(( (y1 + y2) / 2 ))
      adb_ shell input tap "$cx" "$cy"
      info "tap: $what ($cx,$cy)"
      return 0
    fi
    sleep 1
  done
  warn "не найдено на экране: $what"
  return 1
}

ui_has_text() {
  local pattern=$1
  [ -n "$(ui_find_bounds "$pattern" || true)" ]
}

handle_vpn_dialog() {
  local xml
  xml=$(ui_dump) || return 0
  if printf '%s' "$xml" | grep -q 'com.android.vpndialogs'; then
    info "системный диалог разрешения VPN"
    ui_tap 'OK|ОК|Allow|Разрешить' 'разрешение VPN' || true
    sleep 1
  fi
}

# --- VPN-факты, привязанные к su.svwin ----------------------------------------

# Активная VPN-сеть именно SvWin: NetworkAgentInfo с ni{VPN ...}, extra
# VPN:su.svwin и (если известен uid) OwnerUid приложения. Чужой VPN не считается.
svwin_vpn_agent() {
  local line
  line=$(adb_ shell dumpsys connectivity 2>/dev/null \
    | grep -E 'ni\{VPN ' \
    | grep -E 'VPN:su\.svwin($|[^A-Za-z0-9_.])' \
    | sed -n '1p' || true)
  [ -n "$line" ] || return 0
  if [ -n "$APP_UID" ] && ! printf '%s' "$line" | grep -q "OwnerUid: $APP_UID"; then
    return 0
  fi
  printf '%s\n' "$line"
}

# «tun0 10.0.0.2/24» из NetworkAgentInfo нашего VPN, пусто если VPN не наш.
svwin_tun_info() {
  local line iface addr
  line=$(svwin_vpn_agent)
  [ -n "$line" ] || return 0
  iface=$(printf '%s' "$line" | grep -oE 'InterfaceName: [^ ]+' | sed -n '1s/InterfaceName: //p' || true)
  addr=$(printf '%s' "$line" | grep -oE 'LinkAddresses: \[ [0-9.]+/[0-9]+' | grep -oE '[0-9.]+/[0-9]+' | sed -n '1p' || true)
  [ -n "$iface" ] && printf '%s %s\n' "$iface" "$addr"
}

RES_CONNECT="⏭ не запрошено (--connect не указан)"
CONNECT_OK=1

if [ "$DO_CONNECT" = 1 ] && [ "$LAUNCH_OK" != 1 ]; then
  RES_CONNECT="⏭ не выполнялось: приложение не запущено"
fi

if [ "$DO_CONNECT" = 1 ] && [ "$LAUNCH_OK" = 1 ]; then
  info "подключение VPN (--connect)"
  adb_ shell appops set "$PKG" ACTIVATE_VPN allow >/dev/null 2>&1 || true
  adb_ shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true

  ui_tap 'Подключение' 'вкладка «Подключение»' || true
  sleep 1
  if ! ui_tap 'Подключить VPN|Подключить' 'кнопка подключения'; then
    warn "кнопка подключения не найдена: нужна настроенная подписка/сервер?"
  fi
  handle_vpn_dialog

  CONNECTED=0
  VPN_ERROR=0
  for i in $(seq 1 $((VPN_TIMEOUT / 3))); do
    if ui_has_text 'Подключено' || [ -n "$(svwin_vpn_agent)" ]; then
      CONNECTED=1
      break
    fi
    if ui_has_text 'Ошибка'; then
      VPN_ERROR=1
      break
    fi
    handle_vpn_dialog
    sleep 3
  done

  if [ "$CONNECTED" = 1 ]; then
    RES_CONNECT="✅ VPN поднят"
  elif [ "$VPN_ERROR" = 1 ]; then
    RES_CONNECT="❌ приложение показало «Ошибка»"
    CONNECT_OK=0
  else
    RES_CONNECT="❌ VPN не поднялся за ${VPN_TIMEOUT}s (нет сервера/подписки или туннель не установлен)"
    CONNECT_OK=0
  fi
fi

# --- сбор фактов --------------------------------------------------------------

info "сбор фактов"
adb_ shell ip addr >"$LOG_DIR/ip-addr.txt" 2>&1 || true
adb_ shell ip addr show tun0 >"$LOG_DIR/ip-addr-tun0.txt" 2>&1 || true
adb_ shell dumpsys connectivity >"$LOG_DIR/dumpsys-connectivity.txt" 2>&1 || true
adb_ shell dumpsys activity services "$PKG" >"$LOG_DIR/dumpsys-activity-services.txt" 2>&1 || true
adb_ shell dumpsys package "$PKG" >"$LOG_DIR/dumpsys-package.txt" 2>&1 || true
adb_ shell rm -f /sdcard/svwin-ui.xml >/dev/null 2>&1 || true
adb_ logcat -d -v threadtime >"$LOG_DIR/logcat-full.txt" 2>&1 || true

# Теги приложения и падения: строки приложения любого уровня, AndroidRuntime,
# нативные краши (DEBUG/libc/crash_dump, Fatal signal), FATAL EXCEPTION, ANR.
APP_TAG_RE='(AndroidRuntime|CoreVersion|SettingsRepository|SubscriptionRepository|SvWin[A-Za-z]*|svwin[A-Za-z_]*|su\.svwin)'
grep -E "([VDIWEF] ${APP_TAG_RE}[[:space:]]*:)|F (DEBUG|libc|crash_dump)|Fatal signal|FATAL EXCEPTION|ANR in su\.svwin" \
  "$LOG_DIR/logcat-full.txt" >"$LOG_DIR/logcat-svwin.txt" || true

# Все сохранённые файлы проходят маскировку до попадания в отчёт.
mask_logs "$LOG_DIR"

TUN_INFO=$(svwin_tun_info)
TUN_IFACE=${TUN_INFO%% *}
TUN_ADDR=${TUN_INFO#* }
VPN_AGENT=$(svwin_vpn_agent)

TUN_OK=1
VPNNET_OK=1
if [ "$DO_CONNECT" = 1 ]; then
  if [ "$TUN_IFACE" = tun0 ] && [ -n "$TUN_ADDR" ]; then
    RES_TUN="✅ tun0: inet $TUN_ADDR (VPN:su.svwin)"
  else
    RES_TUN="❌ у VPN su.svwin нет адреса на tun0"
    TUN_OK=0
  fi
  if [ -n "$VPN_AGENT" ]; then
    RES_VPNNET="✅ VPN-сеть su.svwin активна"
  else
    RES_VPNNET="❌ VPN-сети su.svwin в dumpsys connectivity нет"
    VPNNET_OK=0
  fi
else
  RES_TUN="⏭ не запрошено (--connect не указан)"
  RES_VPNNET="⏭ не запрошено (--connect не указан)"
fi

# HTTP из shell: что есть на устройстве, тем и проверяем. Shell uid не входит в
# per-app bypass VPN, поэтому при активном full-tunnel VPN этот трафик идёт в
# туннель; при split-tunnel - не гарантирует.
HTTP_TOOL="none"
for tool in curl wget; do
  if [ -n "$(adb_ shell "command -v $tool" 2>/dev/null | tr -d '\r')" ]; then
    HTTP_TOOL=$tool
    break
  fi
done
if [ "$HTTP_TOOL" = none ] && adb_ shell 'toybox --long 2>/dev/null | tr " " "\n" | grep -qx wget' >/dev/null 2>&1; then
  HTTP_TOOL="toybox-wget"
fi
if [ "$HTTP_TOOL" = none ] && [ -n "$(adb_ shell 'command -v nc' 2>/dev/null | tr -d '\r')" ]; then
  HTTP_TOOL="nc"
fi

# Жёсткий таймаут на HTTP-команду, если на устройстве есть timeout.
HTTP_TIMEOUT=""
if [ -n "$(adb_ shell 'command -v timeout' 2>/dev/null | tr -d '\r')" ]; then
  HTTP_TIMEOUT="timeout 15"
fi

HTTP_OK=1
RES_HTTP="⚠️ нет curl/wget/nc"
HTTP_OUT=""
if [ "$HTTP_TOOL" != none ]; then
  case "$HTTP_TOOL" in
    curl)
      HTTP_OUT=$(adb_ shell "$HTTP_TIMEOUT curl -sS -o /dev/null -w '%{http_code} %{time_total}s' --max-time 10 http://connectivitycheck.gstatic.com/generate_204" 2>&1 || true)
      ;;
    wget)
      HTTP_OUT=$(adb_ shell "$HTTP_TIMEOUT wget -q -T 10 -t 1 -O /dev/null http://connectivitycheck.gstatic.com/generate_204 && echo OK" 2>&1 || true)
      ;;
    toybox-wget)
      HTTP_OUT=$(adb_ shell "$HTTP_TIMEOUT toybox wget -q -O /dev/null http://connectivitycheck.gstatic.com/generate_204 && echo OK" 2>&1 || true)
      ;;
    nc)
      HTTP_OUT=$(adb_ shell "printf 'GET /generate_204 HTTP/1.0\r\nHost: connectivitycheck.gstatic.com\r\n\r\n' | $HTTP_TIMEOUT nc -w 5 connectivitycheck.gstatic.com 80 | sed -n '1p'" 2>&1 || true)
      ;;
  esac
  HTTP_OUT=$(printf '%s' "$HTTP_OUT" | tr -d '\r')
  printf '%s\n' "$HTTP_OUT" >"$LOG_DIR/http-check.txt"
  mask <"$LOG_DIR/http-check.txt" >"$LOG_DIR/http-check.txt.masked"
  mv "$LOG_DIR/http-check.txt.masked" "$LOG_DIR/http-check.txt"
  if printf '%s' "$HTTP_OUT" | grep -qE '204|OK|HTTP/'; then
    RES_HTTP="✅ $HTTP_TOOL: $(printf '%s' "$HTTP_OUT" | sed -n '1p')"
  else
    RES_HTTP="❌ $HTTP_TOOL: $(printf '%s' "$HTTP_OUT" | sed -n '1p')"
    HTTP_OK=0
  fi
fi

LOG_OK=1
LOG_ERRORS=$(grep -E '[[:space:]][EF] |FATAL EXCEPTION|ANR in su\.svwin|Fatal signal' "$LOG_DIR/logcat-svwin.txt" 2>/dev/null | sed -n '1,20p' || true)
LOG_ERROR_COUNT=0
if [ -n "$LOG_ERRORS" ]; then
  LOG_ERROR_COUNT=$(printf '%s\n' "$LOG_ERRORS" | grep -c . || true)
  RES_LOGERR="❌ $LOG_ERROR_COUNT ошибок (см. отчёт)"
  LOG_OK=0
else
  RES_LOGERR="✅ нет E/F-строк и падений"
fi

# --- отчёт --------------------------------------------------------------------

# Источник отчёта держим вне LOG_DIR: в сырых логах не должно быть немаскированного файла.
REPORT_SRC=$(mktemp "${TMPDIR:-/tmp}/svwin-report.XXXXXX.md")
trap 'rm -f "${REPORT_SRC:-}"' EXIT

block() { # file [max_lines]
  local file=$1 max=${2:-120}
  printf '```text\n'
  sed -n "1,${max}p" "$file" 2>/dev/null || true
  printf '```\n\n'
}

{
  printf '# SvWin device test report\n\n'
  printf -- '- Дата: %s\n' "$(date -Is)"
  printf -- '- Устройство: %s · Android %s (API %s) · ABI %s\n' "$MODEL" "$ANDROID_VER" "$SDK" "$ABI"
  printf -- '- Тип: %s\n' "$([ "$IS_EMU" = 1 ] && printf 'эмулятор (не доказывает поведение на телефоне)' || printf 'телефон')"
  printf -- '- Serial: %s\n' "$SERIAL"
  printf -- '- APK: %s\n' "$APK_DESC"
  printf -- '- Пакет: %s %s\n' "$PKG" "$PKG_VERSION"
  printf '\n'

  printf '## Сводка\n\n'
  printf '| Проверка | Результат |\n|---|---|\n'
  printf '| adb device | ✅ %s |\n' "$SERIAL"
  printf '| install | %s |\n' "$RES_INSTALL"
  printf '| launch | %s |\n' "$RES_LAUNCH"
  printf '| connect | %s |\n' "$RES_CONNECT"
  printf '| tun0 | %s |\n' "$RES_TUN"
  printf '| VPN network | %s |\n' "$RES_VPNNET"
  printf '| HTTP из shell | %s |\n' "$RES_HTTP"
  printf '| logcat | %s |\n' "$RES_LOGERR"
  printf '\n'

  printf '## Сеть (ip addr tun0)\n\n'
  block "$LOG_DIR/ip-addr-tun0.txt" 20

  printf '## VPN (dumpsys connectivity)\n\n'
  printf 'Строки про VPN/tun0:\n\n'
  printf '```text\n'
  grep -E 'VPN|Vpn|tun0' "$LOG_DIR/dumpsys-connectivity.txt" 2>/dev/null | grep -v 'NOT_VPN' | cut -c1-400 | sed -n '1,30p' || true
  printf '```\n\n'
  printf 'Сервисы приложения:\n\n'
  printf '```text\n'
  grep -E 'ServiceRecord|SvWinVpnService|isForeground' "$LOG_DIR/dumpsys-activity-services.txt" 2>/dev/null | sed -n '1,20p' || true
  printf '```\n\n'

  printf '## HTTP из shell\n\n'
  printf 'Инструмент: `%s`. Shell uid не входит в per-app bypass VPN: при full-tunnel VPN этот трафик идёт в туннель, при split-tunnel - не гарантирует.\n\n' "$HTTP_TOOL"
  if [ -f "$LOG_DIR/http-check.txt" ]; then
    block "$LOG_DIR/http-check.txt" 10
  fi

  printf '## Ошибки в logcat (svwin / AndroidRuntime)\n\n'
  if [ "$LOG_ERROR_COUNT" -gt 0 ]; then
    printf '```text\n%s\n```\n\n' "$LOG_ERRORS"
  else
    printf 'E/F-строк приложения, FATAL EXCEPTION, ANR и нативных падений не найдено.\n\n'
  fi

  printf '## Logcat (svwin / AndroidRuntime), последние 80 строк\n\n'
  printf '```text\n'
  tail -n 80 "$LOG_DIR/logcat-svwin.txt" 2>/dev/null || true
  printf '```\n\n'

  printf '## Сырые логи\n\n'
  printf '```text\n'
  ls -1 "$LOG_DIR"
  printf '```\n'
} >"$REPORT_SRC"

# Финальный отчёт всегда проходит через маскировку URL/UUID/JWT/токенов.
mask <"$REPORT_SRC" >"$REPORT"

info "отчёт: $REPORT"
info "логи:  $LOG_DIR"

FAILED=0
[ "$INSTALL_OK" = 1 ] || FAILED=1
[ "$LAUNCH_OK" = 1 ] || FAILED=1
[ "$CONNECT_OK" = 1 ] || FAILED=1
[ "$TUN_OK" = 1 ] || FAILED=1
[ "$VPNNET_OK" = 1 ] || FAILED=1
[ "$HTTP_OK" = 1 ] || FAILED=1
[ "$LOG_OK" = 1 ] || FAILED=1
if [ "$FAILED" != 0 ]; then
  warn "есть проверки с ❌ - см. отчёт"
fi
exit "$FAILED"

#!/bin/bash
# Jarvis macOS daemon manager (jarvisd + Codex MCP registration + optional ADB USB port reverse)
set -euo pipefail

cd "$(dirname "$0")"
export PATH="/opt/homebrew/bin:/usr/local/bin:${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools:$PATH"

VENV_PY="$HOME/Library/Caches/jarvis-build/p1/venv/bin/python"
LOG_DIR="$HOME/Library/Caches/jarvis-build/p1"
LABEL="com.parallelarc.jarvisd"
PORT="${JARVIS_PORT:-18768}"
TOKEN_FILE="../../secrets/jarvis.token"

ensure_ready() {
  git -C ../.. config core.hooksPath .githooks >/dev/null 2>&1 || true
  test -x "$VENV_PY" || { echo "Missing Python venv at $VENV_PY" >&2; exit 1; }
  mkdir -p "$LOG_DIR" ../../secrets
  "$VENV_PY" -c "import jarvisd; jarvisd.load_or_create_token()" >/dev/null
}

setup_usb_reverse() {
  if command -v adb >/dev/null 2>&1 && adb -d get-state >/dev/null 2>&1; then
    adb -d reverse "tcp:${PORT}" "tcp:${PORT}" >/dev/null 2>&1 || true
  fi
}

print_endpoints() {
  local tok lan_ip ts_ip
  tok="$(tr -d '\r\n' < "$TOKEN_FILE" 2>/dev/null || true)"
  lan_ip="$(ipconfig getifaddr en0 2>/dev/null || ipconfig getifaddr en1 2>/dev/null || echo '127.0.0.1')"
  ts_ip=""
  if [[ -x /Applications/Tailscale.app/Contents/MacOS/Tailscale ]]; then
    ts_ip="$(/Applications/Tailscale.app/Contents/MacOS/Tailscale ip -4 2>/dev/null | head -n1 || true)"
  elif command -v tailscale >/dev/null 2>&1; then
    ts_ip="$(tailscale ip -4 2>/dev/null | head -n1 || true)"
  fi
  echo "------------------------------------------------------------"
  echo "Jarvis Hub (jarvisd) — Port ${PORT}"
  echo "  LAN URL (Wi-Fi)      : http://${lan_ip}:${PORT}"
  echo "  USB URL (ADB Reverse): http://127.0.0.1:${PORT}"
  if [[ -n "$ts_ip" ]]; then
    echo "  Tailscale URL (5G)   : http://${ts_ip}:${PORT}"
  fi
  echo "  Bearer Token         : ${tok}"
  echo "  Watch Toggle URL     : http://${lan_ip}:${PORT}/api/v1/talk/toggle?token=${tok}"
  echo "------------------------------------------------------------"
}

case "${1:-status}" in
  start)
    ensure_ready
    "$VENV_PY" register_mcp.py
    if ! launchctl list "$LABEL" >/dev/null 2>&1; then
      launchctl submit -l "$LABEL" -o "$LOG_DIR/jarvisd.log" -e "$LOG_DIR/jarvisd-error.log" -- \
        /usr/bin/env "PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin" \
        "JARVIS_PORT=$PORT" \
        "$VENV_PY" -u "$PWD/jarvisd.py"
      sleep 1
    fi
    setup_usb_reverse
    print_endpoints
    ;;
  stop)
    if command -v adb >/dev/null 2>&1 && adb -d get-state >/dev/null 2>&1; then
      adb -d reverse --remove "tcp:${PORT}" >/dev/null 2>&1 || true
    fi
    if launchctl list "$LABEL" >/dev/null 2>&1; then
      launchctl remove "$LABEL"
      for _ in {1..30}; do
        if ! launchctl list "$LABEL" >/dev/null 2>&1; then break; fi
        sleep 0.1
      done
    fi
    echo "Stopped $LABEL"
    ;;
  restart)
    "./$(basename "$0")" stop
    "./$(basename "$0")" start
    ;;
  status)
    ensure_ready
    setup_usb_reverse
    launchctl list "$LABEL" 2>/dev/null | grep -E 'PID|LastExitStatus' || echo "$LABEL is not running"
    print_endpoints
    tail -n 15 "$LOG_DIR/jarvisd.log" 2>/dev/null || true
    ;;
  logs)
    tail -n 50 -f "$LOG_DIR/jarvisd.log" "$LOG_DIR/jarvisd-error.log"
    ;;
  *)
    echo "Usage: $0 {start|stop|restart|status|logs}" >&2
    exit 2
    ;;
esac

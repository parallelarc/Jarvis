#!/bin/bash
# Jarvis macOS user service, with optional USB forwarding.
set -euo pipefail
cd "$(dirname "$0")"
export PATH="/opt/homebrew/bin:/usr/local/bin:${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools:$PATH"
base="$HOME/Library/Caches/visor-build/p1"
name=com.macedonga.visor.lab.p1
case "${1:-status}" in
  start|wifi)
    test -s ../../secrets/lab-p1.token
    test -x "$base/venv/bin/python"
    voice="${VISOR_LAB_VOICE:-Serena}"
    mesh="${VISOR_MESH_IP:-}"
    if [[ -n "$mesh" ]]; then
      "$base/venv/bin/python" -c 'import mesh, os; mesh.normalize(os.environ["VISOR_MESH_IP"])'
      test -s ../../secrets/voice-lan.crt && test -s ../../secrets/voice-lan.key || {
        echo "Mesh needs the local TLS certificate and key (lan.py)" >&2; exit 2;
      }
    fi
    case "$voice" in
      Serena|melo) ;;
      *) echo 'VISOR_LAB_VOICE must be Serena or melo' >&2; exit 2 ;;
    esac
    if ! launchctl list "$name" >/dev/null 2>&1; then
      launchctl submit -l "$name" -o "$base/server.log" -e "$base/server-errors.log" -- \
        /usr/bin/env "PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin" \
        "VISOR_LAB_VOICE=$voice" "VISOR_MESH_IP=$mesh" \
        "$base/venv/bin/python" -u "$PWD/server.py"
    fi
    if [[ "$1" == "start" ]] && adb -d get-state >/dev/null 2>&1 && ! adb -d reverse --list | grep -q ' tcp:18767 tcp:18767$'; then
      adb -d reverse --no-rebind tcp:18767 tcp:18767
    fi
    ;;
  stop)
    if adb -d get-state >/dev/null 2>&1 && adb -d reverse --list | grep -q ' tcp:18767 tcp:18767$'; then
      adb -d reverse --remove tcp:18767
    fi
    if launchctl list "$name" >/dev/null 2>&1; then
      launchctl remove "$name"
      for n in {1..30}; do
        if ! launchctl list "$name" >/dev/null 2>&1; then break; fi
        sleep 0.1
      done
    fi
    ;;
  status)
    launchctl list "$name" | grep -E 'PID|LastExitStatus' || true
    adb -d reverse --list 2>/dev/null | grep 'tcp:18767' || true
    tail -12 "$base/server.log"
    ;;
  *) echo 'Usage: lab.sh start | wifi | status | stop' >&2; exit 2 ;;
esac

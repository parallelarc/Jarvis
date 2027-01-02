#!/bin/bash
# Keep the bootstrap independent of Python packages and of the caller's working directory.
set -euo pipefail
umask 077
HERE="$(cd "$(dirname "$0")" && pwd -P)"
source "$HERE/cli_language.sh"
caller_path="$PATH"
export PATH="$HOME/.local/bin:/opt/homebrew/bin:/usr/local/bin:${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools:$PATH"
export PYTHONNOUSERSITE=1 PYTHONDONTWRITEBYTECODE=1
if [[ "${1:-}" == register && $# == 1 ]] && command -v python3 >/dev/null; then
  python=$(command -v python3)
  PATH="$caller_path" exec "$python" "$HERE/register_cli.py"
fi
runtime="$HOME/Library/Application Support/JarvisServer"
lock="$HERE/requirements.txt"
digest="$(shasum -a 256 "$lock" | cut -d' ' -f1)"
envdir="$runtime/venvs/$digest"
py="$envdir/bin/python"
legacy="$HOME/Library/Caches/jarvis-build/p1/venv/bin/python"

case "${1:-status}" in
  install|_prepare|start|restart|promote|update|_apply_update|register)
    mkdir -p "$runtime"
    if [[ ! -x "$py" ]] || ! "$py" -I -c 'import sys; assert sys.version_info[:2]==(3,12)' 2>/dev/null; then
      bootstrap="$(/bin/bash "$HERE/bootstrap.sh" "$runtime")"
    else
      bootstrap="$py"
    fi
    if [[ "$1" == register ]]; then
      [[ $# == 1 ]] || exit 2
      PATH="$caller_path" exec "$bootstrap" "$HERE/register_cli.py"
    fi
    if [[ "$1" == install || "$1" == _prepare ]]; then
      [[ $# == 1 || ( $# == 2 && "$2" == --prepare ) ]] || exit 2
    fi
    tools=$("$bootstrap" -IB "$HERE/runtime_setup.py" "$runtime")
    export JARVIS_CODEX_BIN="$tools/codex"
    export PATH="$tools:$PATH"
    "$py" -B "$HERE/mcp_check.py" "$JARVIS_CODEX_BIN"
    if [[ "$1" == install ]]; then
      PATH="$caller_path" "$py" "$HERE/register_cli.py"
      jarvis_message "Jarvis 运行环境已就绪。" "Jarvis is ready."
      exit 0
    fi
    if [[ "$1" == _prepare ]]; then exit 0; fi
    if [[ "$1" == start || "$1" == restart || "$1" == promote ]]; then
      if [[ -z "${JARVIS_CODEX_SOCK:-}" && ! -S "$HOME/.codex/app-server-control/app-server-control.sock" ]] &&
         ! "$JARVIS_CODEX_BIN" login status >/dev/null 2>&1; then
        "$JARVIS_CODEX_BIN" login
      fi
    fi
    ;;
esac

if [[ ! -x "$py" ]]; then
  # Existing development machines can keep using their previous environment.
  if [[ -x "$legacy" ]] && ! compgen -G "$runtime/venvs/*/.ready" >/dev/null; then
    py="$legacy"
  else
    case "${1:-status}" in
      status|doctor|stop|disable|logs|update|uninstall|--help|-h|help) py=python3 ;;
      *) jarvis_message "当前依赖尚未安装，请先执行 jarvis.sh install --prepare。" \
          "Dependencies missing. Run jarvis.sh install --prepare first." >&2; exit 1 ;;
    esac
  fi
fi

if [[ "${1:-}" == test ]]; then
  cd "$HERE"
  exec "$py" -m unittest discover -s . -p 'test_*.py'
fi
exec "$py" "$HERE/manage.py" "$@"

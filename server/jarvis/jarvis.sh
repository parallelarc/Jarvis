#!/bin/bash
# Keep the bootstrap independent of Python packages and of the caller's working directory.
set -euo pipefail
umask 077
HERE="$(cd "$(dirname "$0")" && pwd -P)"
caller_path="$PATH"
export PATH="$HOME/.local/bin:/opt/homebrew/bin:/usr/local/bin:${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools:$PATH"
export PYTHONNOUSERSITE=1 PYTHONDONTWRITEBYTECODE=1
if [[ "${1:-}" == register ]]; then
  if [[ $# -ne 1 ]]; then echo "用法：jarvis register" >&2; exit 2; fi
  python="$(command -v python3)"
  PATH="$caller_path" exec "$python" "$HERE/register_cli.py"
fi
runtime="$HOME/Library/Application Support/JarvisServer"
lock="$HERE/requirements.txt"
digest="$(shasum -a 256 "$lock" | cut -d' ' -f1)"
envdir="$runtime/venvs/$digest"
py="$envdir/bin/python"
legacy="$HOME/Library/Caches/jarvis-build/p1/venv/bin/python"

jarvis_ui() { python3 "$HERE/terminal.py" "$@"; }

if [[ "${1:-}" == install || "${1:-}" == _prepare ]]; then
  if [[ $# -gt 2 || ( $# -eq 2 && "$2" != --prepare ) ]]; then
    echo "用法：jarvis.sh install [--prepare]" >&2
    exit 2
  fi
  if [[ "$1" == install ]]; then
    jarvis_ui title "${JARVIS_SETUP_TITLE:-安装}"
    if [[ "${JARVIS_REUSE_SOURCE:-}" == 1 ]]; then
      jarvis_ui note "复用本机代码。更新请用 jarvis update。"
    fi
    jarvis_ui run "准备 Python 3.12 和运行依赖" "$HERE/jarvis.sh" _prepare --prepare
    jarvis_ui done "运行环境已就绪"
    PATH="$caller_path" "$py" "$HERE/register_cli.py"
    if [[ -z "${JARVIS_SETUP_TITLE:-}" ]]; then
      jarvis_ui done "安装完成 · 未启动"
      jarvis_ui note "手动上线请用 jarvis start"
    fi
    exit 0
  fi
  failure="依赖安装失败。请检查网络和磁盘空间，再重新运行安装。"
  trap 'jarvis_ui error "$failure"' ERR
  mkdir -p "$runtime/venvs"
  if [[ "${2:-}" == --prepare || ! -x "$py" || ! -f "$envdir/.ready" ]]; then
    if ! command -v uv >/dev/null && ! command -v python3.12 >/dev/null; then
      bootstrap="$runtime/bootstrap"
      if [[ ! -x "$bootstrap/bin/uv" ]]; then
        python3 -m venv "$bootstrap" >/dev/null 2>&1
        "$bootstrap/bin/python" -m pip install -q --only-binary :all: 'uv==0.11.28' >/dev/null 2>&1
      fi
      export PATH="$bootstrap/bin:$PATH"
    fi
    if command -v uv >/dev/null 2>&1; then
      if [[ ! -x "$py" ]]; then uv venv --no-project --python 3.12 "$envdir" >/dev/null 2>&1; fi
      uv pip install --python "$py" --only-binary :all: -r "$lock" >/dev/null 2>&1
      uv pip check --python "$py" >/dev/null 2>&1
    else
      if [[ ! -x "$py" ]]; then python3.12 -m venv "$envdir" >/dev/null 2>&1; fi
      "$py" -m pip install --only-binary :all: -r "$lock" >/dev/null 2>&1
      "$py" -m pip check >/dev/null 2>&1
    fi
  fi
  failure="运行环境检查失败。请确认 Python 3.12 和依赖清单兼容。"
  (cd "$HERE" && "$py" -c 'import jarvisd, register_mcp, mcp_glasses, manage') >/dev/null 2>&1
  trap - ERR
  touch "$envdir/.ready"
  exit 0
elif [[ ! -f "$envdir/.ready" || ! -x "$py" ]]; then
  # Existing development machines can keep using their previous environment.
  if [[ -x "$legacy" ]] && ! compgen -G "$runtime/venvs/*/.ready" >/dev/null; then
    py="$legacy"
  else
    case "${1:-status}" in
      status|doctor|stop|disable|logs|update|uninstall|--help|-h|help) py=python3 ;;
      *) echo "当前依赖尚未安装，请先执行 jarvis.sh install --prepare。" >&2; exit 1 ;;
    esac
  fi
fi

if [[ "${1:-}" == test ]]; then
  cd "$HERE"
  exec "$py" -m unittest discover -s . -p 'test_*.py'
fi
exec "$py" "$HERE/manage.py" "$@"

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

if [[ "${1:-}" == install ]]; then
  if [[ $# -gt 2 || ( $# -eq 2 && "$2" != --prepare ) ]]; then
    echo "用法：jarvis.sh install [--prepare]" >&2
    exit 2
  fi
  mkdir -p "$runtime/venvs"
  if ! command -v uv >/dev/null && ! command -v python3.12 >/dev/null; then
    # A clean Mac with the command line tools can bootstrap uv without a system-wide install.
    bootstrap="$runtime/bootstrap"
    if [[ ! -x "$bootstrap/bin/uv" ]]; then
      echo "正在为 Jarvis 准备独立的 uv…"
      python3 -m venv "$bootstrap"
      "$bootstrap/bin/python" -m pip install --only-binary :all: 'uv==0.11.28'
    fi
    export PATH="$bootstrap/bin:$PATH"
  fi
  if command -v uv >/dev/null 2>&1; then
    if [[ ! -x "$py" ]]; then uv venv --no-project --python 3.12 "$envdir"; fi
    uv pip install --python "$py" --only-binary :all: -r "$lock"
    uv pip check --python "$py"
  elif command -v python3.12 >/dev/null 2>&1; then
    if [[ ! -x "$py" ]]; then python3.12 -m venv "$envdir"; fi
    "$py" -m pip install --only-binary :all: -r "$lock"
    "$py" -m pip check
  else
    echo "需要 uv 或 Python 3.12。可用 Homebrew 安装 uv 后重试。" >&2
    exit 1
  fi
  (cd "$HERE" && "$py" -c 'import jarvisd, register_mcp, mcp_glasses')
  PATH="$caller_path" "$py" "$HERE/register_cli.py"
  touch "$envdir/.ready"
  echo "Jarvis 运行环境已就绪。"
  if [[ "${2:-}" == --prepare ]]; then
    echo "准备完成，尚未启动服务。迁移前请用 jarvis preflight 检查原主对话，全新使用可执行 jarvis install。"
    exit 0
  fi
elif [[ ! -f "$envdir/.ready" || ! -x "$py" ]]; then
  # Existing development machines can keep using their previous environment.
  if [[ -x "$legacy" ]] && ! compgen -G "$runtime/venvs/*/.ready" >/dev/null; then
    py="$legacy"
  else
    case "${1:-status}" in
      status|doctor|stop|disable|logs|--help|-h|help) py=python3 ;;
      *) echo "当前依赖尚未安装，请先执行 jarvis.sh install --prepare。" >&2; exit 1 ;;
    esac
  fi
fi

if [[ "${1:-}" == test ]]; then
  cd "$HERE"
  exec "$py" -m unittest discover -s . -p 'test_*.py'
fi
exec "$py" "$HERE/manage.py" "$@"

#!/bin/bash
# The same entry point works from a checkout and via an authenticated pipe.
set -euo pipefail
umask 077

install_jarvis() {
  local start_now=no
  case "${1:-}" in
    ""|--prepare) set -- install --prepare ;;
    --start) start_now=yes; set -- install --prepare ;;
    --cli-only) set -- register ;;
    -h|--help) echo "用法：./install.sh [--prepare | --start | --cli-only]"; return ;;
    *) echo "请使用 --prepare、--start 或 --cli-only。" >&2; return 2 ;;
  esac

  local root source branch repo
  source="${BASH_SOURCE[0]:-}"
  if [[ -n "$source" && -f "$source" ]]; then
    root="$(cd "$(dirname "$source")" && pwd -P)"
  else
    repo="https://github.com/parallelarc/Jarvis.git"
    branch="${JARVIS_INSTALL_BRANCH:-main}"
    git check-ref-format "refs/heads/$branch" >/dev/null || return 2
    root="$HOME/Library/Application Support/JarvisServer/source"
    if [[ "$(uname -s)" == Linux ]]; then root="$HOME/.local/share/jarvis/source"; fi
    if [[ -e "$root" || -L "$root" ]]; then
      if [[ -L "$root" || ! -d "$root/.git" ||
            "$(git -C "$root" config --get remote.origin.url)" != "$repo" ||
            "$(git -C "$root" branch --show-current)" != "$branch" ]]; then
        echo "安装目录已被占用，未修改。请检查 ~/Library/Application Support/JarvisServer/source。" >&2
        return 1
      fi
      if [[ -f "$root/server/jarvis/maintenance.py" ]]; then
        export JARVIS_REUSE_SOURCE=1
      else
        echo '  ·  检测到旧版。升级请先运行以下命令，再重新安装。'
        echo '     git -C "$HOME/Library/Application Support/JarvisServer/source" pull --ff-only --no-tags'
      fi
    else
      mkdir -p "$(dirname "$root")"
      local git_auth=(git)
      if command -v gh >/dev/null && gh auth status --hostname github.com >/dev/null 2>&1; then
        git_auth+=(-c credential.helper= -c 'credential.helper=!gh auth git-credential')
      fi
      local transient=no
      if [[ -t 1 && "${TERM:-dumb}" != dumb && -z "${NO_COLOR+x}" ]]; then
        transient=yes
        printf '  \033[1;36m›\033[0m  正在获取 Jarvis…'
      else
        echo "  ›  正在获取 Jarvis…"
      fi
      GIT_TERMINAL_PROMPT=0 "${git_auth[@]}" clone --quiet --no-tags --single-branch \
        --depth 1 --branch "$branch" "$repo" "$root" </dev/null >/dev/null 2>&1 || {
        if [[ "$transient" == yes ]]; then printf '\r\033[2K'; fi
        echo "下载失败，请用有仓库权限的账号执行 gh auth login 后重试。" >&2
        return 1
      }
      if [[ "$transient" == yes ]]; then printf '\r\033[2K'; fi
    fi
  fi
  if [[ ! -x "$root/server/jarvis/jarvis.sh" ]]; then
    echo "找不到 Jarvis 安装入口，请检查项目目录。" >&2
    return 1
  fi
  if [[ "$(uname -s)" == Linux && -d /run/systemd/system ]]; then
    if [[ "$start_now" == yes ]]; then exec /bin/bash "$root/server/jarvis/install_linux.sh" --start; fi
    if [[ "$1" == register ]]; then exec /bin/bash "$root/server/jarvis/install_linux.sh" --cli-only; fi
    exec /bin/bash "$root/server/jarvis/install_linux.sh"
  fi
  if [[ "$start_now" == yes ]]; then
    export JARVIS_SETUP_TITLE="安装与启动"
    "$root/server/jarvis/jarvis.sh" "$@" </dev/null
    exec "$root/server/jarvis/jarvis.sh" start </dev/null
  fi
  exec "$root/server/jarvis/jarvis.sh" "$@" </dev/null
}

if [[ $# -gt 1 ]]; then echo "请使用 ./install.sh --help 查看用法。" >&2; exit 2; fi
install_jarvis "$@"

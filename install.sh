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
    if [[ -e "$root" || -L "$root" ]]; then
      if [[ -L "$root" || ! -d "$root/.git" ||
            "$(git -C "$root" config --get remote.origin.url)" != "$repo" ||
            "$(git -C "$root" branch --show-current)" != "$branch" ]]; then
        echo "安装目录已被占用，未修改。请检查 ~/Library/Application Support/JarvisServer/source。" >&2
        return 1
      fi
      echo "继续使用已下载的 Jarvis 代码。"
    else
      mkdir -p "$(dirname "$root")"
      local git_auth=(git)
      if command -v gh >/dev/null && gh auth status --hostname github.com >/dev/null 2>&1; then
        git_auth+=(-c credential.helper= -c 'credential.helper=!gh auth git-credential')
      fi
      echo "正在下载私有仓库 Jarvis…"
      GIT_TERMINAL_PROMPT=0 "${git_auth[@]}" clone --quiet --no-tags --single-branch \
        --depth 1 --branch "$branch" "$repo" "$root" </dev/null || {
        echo "下载失败，请用有仓库权限的账号执行 gh auth login 后重试。" >&2
        return 1
      }
    fi
  fi
  if [[ ! -x "$root/server/jarvis/jarvis.sh" ]]; then
    echo "找不到 Jarvis 安装入口，请检查项目目录。" >&2
    return 1
  fi
  if [[ "$start_now" == yes ]]; then
    "$root/server/jarvis/jarvis.sh" "$@" </dev/null
    # In a piped install stdin carries the script. Read first-run choices only from a terminal.
    if [[ ! -t 0 && -t 1 && -r /dev/tty ]]; then
      exec "$root/server/jarvis/jarvis.sh" start </dev/tty
    fi
    exec "$root/server/jarvis/jarvis.sh" start
  fi
  exec "$root/server/jarvis/jarvis.sh" "$@" </dev/null
}

if [[ $# -gt 1 ]]; then echo "请使用 ./install.sh --help 查看用法。" >&2; exit 2; fi
install_jarvis "$@"

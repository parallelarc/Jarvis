#!/bin/bash
# No Python, pip, Homebrew or shell profile needed for the first install.
set -euo pipefail
source "$(dirname "$0")/cli_language.sh"
root=$1
case "$(uname -s)-$(uname -m)" in
  Darwin-arm64) platform=aarch64-apple-darwin; digest=33540eb7c883ab857eff79bd5ac2aa31fe27b595abecb4a9c003a2c998447232 ;;
  Darwin-x86_64) platform=x86_64-apple-darwin; digest=2ad79983127ffca7d77b77ce6a24278d7e4f7b817a1acf72fea5f8124b4aac5e ;;
  Linux-x86_64) platform=x86_64-unknown-linux-gnu; digest=e490a6464492183c5d4534a5527fb4440f7f2bb2f228162ad7e4afe076dc0224 ;;
  Linux-aarch64) platform=aarch64-unknown-linux-gnu; digest=03e9fe0a81b0718d0bc84625de3885df6cc3f89a8b6af6121d6b9f6113fb6533 ;;
  *) jarvis_message 'Jarvis 暂不支持此系统架构。' 'Jarvis does not support this platform yet.' >&2; exit 1 ;;
esac
dir="$root/bootstrap"
uv="$dir/uv"
if [[ ! -e "$dir" ]]; then mkdir -p "$dir"; touch "$dir/.jarvis-runtime"; fi
if [[ ! -x "$uv" || ! -O "$uv" || -L "$uv" ]] || [[ "$("$uv" --version 2>/dev/null || true)" != "uv 0.11.28 "* ]]; then
  jarvis_message '正在准备 uv…' 'Preparing uv…' >&2
  tmp="$(mktemp -d "$dir/uv.XXXXXXXX")"
  trap 'rm -rf -- "$tmp"' EXIT
  curl --proto '=https' --proto-redir '=https' -fsSL --retry 3 --max-time 180 \
    "https://github.com/astral-sh/uv/releases/download/0.11.28/uv-$platform.tar.gz" -o "$tmp/uv.tgz"
  if command -v sha256sum >/dev/null; then sum=$(sha256sum "$tmp/uv.tgz"); else sum=$(shasum -a 256 "$tmp/uv.tgz"); fi
  [[ "${sum%% *}" = "$digest" ]] || { jarvis_message 'uv 校验失败。' 'uv verification failed.' >&2; exit 1; }
  tar --no-same-owner -xzf "$tmp/uv.tgz" -C "$tmp" "uv-$platform/uv"
  chmod 755 "$tmp/uv-$platform/uv"
  mv -f "$tmp/uv-$platform/uv" "$uv"
fi
export UV_PYTHON_INSTALL_DIR="$dir/python"
if ! py=$("$uv" --no-config python find --system --no-project 3.12 2>/dev/null); then
  "$uv" --no-config python install --no-bin 3.12 >&2
  py=$("$uv" --no-config python find --system --no-project 3.12)
fi
"$py" -I -c 'import sys,ssl; assert sys.version_info[:2]==(3,12)'
printf '%s\n' "$py"

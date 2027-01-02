#!/bin/bash
# Installed as /usr/local/bin/jarvis. The manager is independent of the checked-out release.
set -euo pipefail
umask 022
export PATH=/usr/sbin:/usr/bin:/sbin:/bin
root=/opt/jarvis
source "$root/manager/cli_language.sh"
py=/usr/bin/python3.12
if [[ ! -x "$py" ]]; then
  py="$root/bootstrap/python/cpython-3.12-linux-$(uname -m)-gnu/bin/python3.12"
  if [[ ! -x "$py" ]]; then
    if [[ $EUID != 0 ]]; then exec sudo -- /usr/local/bin/jarvis "$@"; fi
    py=$(/bin/bash "$root/manager/bootstrap.sh" "$root")
  fi
fi
exec "$py" -IB "$root/manager/linux_cli.py" "$@"

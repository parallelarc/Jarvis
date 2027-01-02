#!/bin/bash
# Initial systemd appliance setup. Do not replace existing service or pairing policy.
set -euo pipefail
export PATH=/usr/sbin:/usr/bin:/sbin:/bin
cd "$(dirname "$0")"
source ./cli_language.sh
if [[ $EUID != 0 ]]; then exec sudo -- /bin/bash "$PWD/install_linux.sh" "$@"; fi
umask 022
[[ -d /run/systemd/system ]] || { jarvis_message "Linux 桥接要求 systemd。" "The Linux bridge requires systemd." >&2; exit 1; }
root=/opt/jarvis
config=/etc/jarvis
data=/var/lib/jarvis
units=/etc/systemd/system
command=/usr/local/bin/jarvis
if [[ -e "$command" ]] && ! grep -qE 'Operator command for an installed Linux bridge|^root=/opt/jarvis$' "$command"; then
  jarvis_message '已有其他同名命令，未覆盖。' 'Another jarvis command exists. Nothing was overwritten.' >&2; exit 1
fi
if [[ ! -e "$config/jarvis.env" ]]; then
  . /etc/os-release
  [[ "$ID" == ubuntu && "$VERSION_ID" == 24.04 ]] || {
    jarvis_message '首次自动安装支持 Ubuntu 24.04。' 'Automatic first installation requires Ubuntu 24.04.' >&2; exit 1
  }
  if [[ -e "$root/current" || -e "$units/jarvis-bridge.service" || -e "$units/jarvis-codex.service" ]]; then
    jarvis_message '原有服务配置不完整，请先恢复 jarvis.env。' 'Incomplete installation. Restore jarvis.env first.' >&2; exit 1
  fi
  export DEBIAN_FRONTEND=noninteractive
  apt-get update -qq
  apt-get install -y -qq git gh ca-certificates curl ffmpeg nftables bubblewrap iproute2 openssh-client
  if ! command -v tailscale >/dev/null; then
    key=$(mktemp)
    trap 'rm -f "$key"' EXIT
    curl -fsSL https://pkgs.tailscale.com/stable/ubuntu/noble.noarmor.gpg -o "$key"
    echo "3e03dacf222698c60b8e2f990b809ca1b3e104de127767864284e6c228f1fb39  $key" | sha256sum -c -
    install -m644 "$key" /usr/share/keyrings/jarvis-tailscale.gpg
    echo 'deb [signed-by=/usr/share/keyrings/jarvis-tailscale.gpg] https://pkgs.tailscale.com/stable/ubuntu noble main' > /etc/apt/sources.list.d/jarvis-tailscale.list
    apt-get update -qq
    apt-get install -y -qq tailscale
  fi
  if ! id jarvis >/dev/null 2>&1; then
    useradd --system --user-group --home-dir "$data" --shell /usr/sbin/nologin jarvis
  fi
  [[ "$(getent passwd jarvis | cut -d: -f6)" == "$data" ]] || {
    jarvis_message '已有其他 jarvis 账号。' 'A different jarvis account already exists.' >&2; exit 1
  }
  install -d -o jarvis -g jarvis -m700 "$data" "$data"/{tmp,Projects,secrets,data}
  install -d -m755 "$root"/{bin,releases}
  install -d -g jarvis -m750 "$config"
  install -d -m700 "$config/update"
  if [[ ! -e "$config/update/source.git" ]]; then
    git init -q --bare "$config/update/source.git"
    git --git-dir="$config/update/source.git" remote add origin https://github.com/parallelarc/Jarvis.git
  fi
  install -m755 /dev/stdin "$root/bin/jarvis-run" <<'RUN'
#!/bin/sh
set -eu
cd /var/lib/jarvis/Projects
set -a
. /etc/jarvis/jarvis.env
export PYTHONPATH=/opt/jarvis/current/server/jarvis
set +a
umask 077
exec "$@"
RUN
  for service in codex bridge; do
    {
      echo '[Unit]'
      echo 'After=network-online.target'
      if [[ "$service" == bridge ]]; then
        echo 'Requires=jarvis-filter.service'
        echo 'Wants=jarvis-codex.service tailscaled.service'
        echo 'After=jarvis-codex.service jarvis-filter.service tailscaled.service'
      fi
      cat <<'UNIT'
[Service]
User=jarvis
Group=jarvis
EnvironmentFile=/etc/jarvis/jarvis.env
WorkingDirectory=/var/lib/jarvis/Projects
UMask=0077
Restart=on-failure
RestartSec=10
BindPaths=/var/lib/jarvis/tmp:/tmp
PrivateDevices=yes
ProtectHome=yes
ProtectSystem=strict
ReadWritePaths=/var/lib/jarvis
NoNewPrivileges=yes
IPAddressDeny=169.254.169.254/32
IPAddressDeny=fd20:ce::254/128
UNIT
      if [[ "$service" == codex ]]; then
        echo 'RuntimeDirectory=jarvis-codex'
        echo 'RuntimeDirectoryMode=0700'
        echo 'ExecStart=/opt/jarvis/bin/codex app-server --listen unix:///run/jarvis-codex/control.sock'
      else
        echo "ExecStartPre=/usr/bin/timeout 25 /bin/sh -c 'until test -S /run/jarvis-codex/control.sock; do sleep 0.25; done'"
        echo 'ExecStart=/opt/jarvis/venv/bin/python /opt/jarvis/current/server/jarvis/linux_bridge.py'
        echo '[Install]'
        echo 'WantedBy=multi-user.target'
      fi
    } > "$units/jarvis-$service.service"
  done
  cat > "$units/jarvis-filter.service" <<'UNIT'
[Service]
Type=oneshot
RemainAfterExit=yes
ExecStart=/usr/sbin/nft -f /etc/jarvis/jarvis.nft
UNIT
  install -m640 -g jarvis /dev/stdin "$config/jarvis.env" <<'ENV'
HOME=/var/lib/jarvis
CODEX_HOME=/var/lib/jarvis/.codex
JARVIS_CODEX_SOCK=/run/jarvis-codex/control.sock
JARVIS_SECRETS_DIR=/var/lib/jarvis/secrets
JARVIS_APP_SUPPORT=/var/lib/jarvis/data
JARVIS_VERSION_NAME=initial
PYTHONDONTWRITEBYTECODE=1
PYTHONUNBUFFERED=1
PATH=/opt/jarvis/venv/bin:/opt/jarvis/bin:/usr/bin:/bin
ENV
  systemctl daemon-reload
fi
install -d -m755 "$root/manager"
for file in cli_language.sh cli_language.py bootstrap.sh linux_cli.py mcp_check.py runtime_setup.py; do
  install -m644 "$file" "$root/manager/.$file.new"
  mv -f "$root/manager/.$file.new" "$root/manager/$file"
done
install -m755 linux_entry.sh "$command.new"
mv -f "$command.new" "$command"
case "${1:-}" in
  --cli-only) exit 0 ;;
  --start) exec "$command" start ;;
  *) exec "$command" install ;;
esac

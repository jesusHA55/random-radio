#!/usr/bin/env bash
# One-time setup on the Raspberry Pi (Raspberry Pi OS 64-bit, Bookworm or later).
# Run from inside the cloned repo:  bash deploy/rpi/setup.sh
set -euo pipefail

REPO_DIR="$(cd "$(dirname "$0")/../.." && pwd)"
GEN="$REPO_DIR/generator"
UV="$HOME/.local/bin/uv"

if [ ! -x "$UV" ]; then
  echo "Installing uv (Python package manager)…"
  curl -LsSf https://astral.sh/uv/install.sh | sh
fi

echo "Installing generator dependencies…"
(cd "$GEN" && "$UV" sync --extra local-tts)

[ -f "$GEN/.env" ] || { cp "$GEN/.env.example" "$GEN/.env"; echo ">> Fill in $GEN/.env before the first run"; }
mkdir -p "$GEN/dist"

echo "Installing daily systemd timer…"
sudo tee /etc/systemd/system/radiogen.service >/dev/null <<UNIT
[Unit]
Description=GTA Radio daily content build
Wants=network-online.target
After=network-online.target

[Service]
Type=oneshot
User=$USER
WorkingDirectory=$GEN
ExecStart=$UV run --extra local-tts radiogen
Nice=10
UNIT

sudo tee /etc/systemd/system/radiogen.timer >/dev/null <<UNIT
[Unit]
Description=Run the GTA Radio build every morning

[Timer]
OnCalendar=*-*-* 05:40
Persistent=true

[Install]
WantedBy=timers.target
UNIT

sudo systemctl daemon-reload
sudo systemctl enable --now radiogen.timer

if command -v tailscale >/dev/null; then
  echo "Serving $GEN/dist on your tailnet over HTTPS…"
  sudo tailscale serve --bg --set-path /radio "$GEN/dist"
  tailscale serve status
else
  echo ">> Tailscale not installed: see README section 'Serving the content'."
fi

echo
echo "Done. Test a build now with:  sudo systemctl start radiogen && journalctl -u radiogen -f"

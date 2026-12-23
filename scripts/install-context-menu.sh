#!/usr/bin/env bash
# Installs "Send via SecureDrop LAN" right-click action for Linux (Nautilus / Dolphin)
set -e
REPO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SD_BIN="$REPO_DIR/sd"
chmod +x "$SD_BIN"

NAUT_DIR="$HOME/.local/share/nautilus/scripts"
mkdir -p "$NAUT_DIR"
cat <<EOF > "$NAUT_DIR/Send via SecureDrop"
#!/usr/bin/env bash
for f in "\$@"; do
  "$SD_BIN" send "\$f"
done
EOF
chmod +x "$NAUT_DIR/Send via SecureDrop"

echo "Installed Nautilus context menu action: Send via SecureDrop"
echo "CLI ready at: $SD_BIN"

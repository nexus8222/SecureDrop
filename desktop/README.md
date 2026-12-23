# SecureDrop LAN v3.0 — Native Desktop & Tray Wrapper (Tauri v2)

This folder ships a minimal Tauri v2 configuration so you can package SecureDrop LAN
into a **~5 MB native Windows / macOS / Linux desktop app** with system tray integration.

## Build (requires Tauri CLI + OS WebView libs)
```bash
# 1. Build the React PWA bundle
cd ../frontend && npm run build && cd ../desktop

# 2. Install Tauri CLI once
cargo install tauri-cli --version "^2"

# 3. Package native installer (.deb / .AppImage / .dmg / .msi)
cargo tauri build
```

## Linux Right-Click File Manager Integration
```bash
../scripts/install-context-menu.sh
```

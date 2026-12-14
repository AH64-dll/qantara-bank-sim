#!/usr/bin/env bash
set -euo pipefail

DESKTOP_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PKG_ROOT="$DESKTOP_DIR/build/bundle/qantara-desktop-linux-x86_64"

if [[ ! -f "$DESKTOP_DIR/dist/index.html" ]]; then
  (cd "$DESKTOP_DIR" && npm run build)
fi

cargo test --manifest-path "$DESKTOP_DIR/native-shell/Cargo.toml" --offline --target-dir "$DESKTOP_DIR/build/rust-target"
cargo build --manifest-path "$DESKTOP_DIR/native-shell/Cargo.toml" --release --offline --target-dir "$DESKTOP_DIR/build/rust-target"

rm -rf "$PKG_ROOT"
mkdir -p "$PKG_ROOT/bin" "$PKG_ROOT/share/www" "$PKG_ROOT/share/applications"

cp "$DESKTOP_DIR/build/rust-target/release/qantara-desktop" "$PKG_ROOT/bin/qantara-desktop"
chmod +x "$PKG_ROOT/bin/qantara-desktop"
cp -R "$DESKTOP_DIR/dist/." "$PKG_ROOT/share/www/"

cat > "$PKG_ROOT/share/applications/qantara-desktop.desktop" <<'DESKTOP'
[Desktop Entry]
Type=Application
Name=Qantara Ledger Lab Desktop (Simulation)
Name[ar]=مختبر قنطرة سطح المكتب (محاكاة)
Comment=Synthetic Banking Desktop Workstation (EG01 · SIM-CAIRO-01)
Exec=qantara-desktop --bundle-dir ../share/www --listen 127.0.0.1:4181 --api-upstream 127.0.0.1:4199
Terminal=false
Categories=Office;Finance;
DESKTOP

cat > "$PKG_ROOT/install.sh" <<'INSTALLER'
#!/usr/bin/env bash
set -euo pipefail
PREFIX="${1:-$HOME/.local}"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
install -d "$PREFIX/bin" "$PREFIX/share/qantara-desktop/www" "$PREFIX/share/applications"
install -m 0755 "$ROOT/bin/qantara-desktop" "$PREFIX/bin/qantara-desktop"
cp -R "$ROOT/share/www/." "$PREFIX/share/qantara-desktop/www/"
sed "s|../share/www|$PREFIX/share/qantara-desktop/www|g" "$ROOT/share/applications/qantara-desktop.desktop" > "$PREFIX/share/applications/qantara-desktop.desktop"
echo "Installed qantara-desktop to $PREFIX"
INSTALLER
chmod +x "$PKG_ROOT/install.sh"

(cd "$PKG_ROOT" && sha256sum bin/qantara-desktop share/www/index.html share/applications/qantara-desktop.desktop install.sh > SHA256SUMS)
"$PKG_ROOT/bin/qantara-desktop" --bundle-dir "$PKG_ROOT/share/www" --self-check

#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."

root_dir="$PWD"
bundle_dir="$root_dir/clients/controller/build/bundle/qantara-controller-desktop-linux-x86_64"
mkdir -p "$bundle_dir/bin" "$bundle_dir/web"

if [[ ! -d "$root_dir/clients/controller/dist" ]]; then
    echo "Expected built clients/controller/dist before packaging controller desktop shell" >&2
    exit 1
fi

cargo build --release --manifest-path "$root_dir/clients/desktop/native-shell/Cargo.toml" >/dev/null
cp -f "$root_dir/clients/desktop/native-shell/target/release/qantara-desktop" "$bundle_dir/bin/qantara-controller-desktop"
chmod +x "$bundle_dir/bin/qantara-controller-desktop"

rm -rf "$bundle_dir/web"
mkdir -p "$bundle_dir/web"
cp -R "$root_dir/clients/controller/dist/." "$bundle_dir/web/"

# Support direct controller base mount alongside root serving
mkdir -p "$bundle_dir/web/controller"
cp -R "$root_dir/clients/controller/dist/." "$bundle_dir/web/controller/"

cat >"$bundle_dir/manifest.json" <<'JSON'
{
  "application": "Simulation control center",
  "channel": "desktop",
  "target": "qantara-controller-desktop-linux-x86_64",
  "entrypoint": "bin/qantara-controller-desktop",
  "policy": "ORG-1"
}
JSON

"$bundle_dir/bin/qantara-controller-desktop" --bundle-dir "$bundle_dir/web" --self-check
echo "Packaged qantara-controller-desktop-linux-x86_64 -> $bundle_dir"

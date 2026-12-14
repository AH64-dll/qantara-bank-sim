# Desktop Packaging Status (P3)

| Target | Status | Details |
| --- | --- | --- |
| `desktop-web-bundle` (`@qantara-sim/desktop-client`) | `VERIFIED` | Vite production bundle + TypeScript strict typecheck + Chromium `1440×900` / `1280×800` verification of `T01`, `B01`–`B02`, `E01`–`E17`, and `EG07` controls. |
| `desktop-native-rust-shell-linux-x86_64` (`clients/desktop/native-shell/`) | `VERIFIED` | Compiled pure-`std` Rust 2021 binary (`qantara-desktop`) + unit tests (`cargo test`) + self-contained Linux bundle (`install.sh` + `.desktop` launcher + `SHA256SUMS`), serving desktop assets on loopback with security headers and proxying `/api/v1/*`. |
| `tauri-webkit2gtk-linux` (`clients/desktop/src-tauri/`) | `UNPROVISIONED_ON_HOST` | Complete Tauri v2 manifests (`tauri.conf.json`, `capabilities/default.json`, `Cargo.toml`, `src/main.rs`) included, but host lacks `webkit2gtk-4.1` and `gtk+-3.0` system development headers and cached Tauri crates required for `cargo tauri build`. |
| `tauri-windows` / `tauri-macos` | `UNPROVISIONED_ON_HOST` | Cross-OS toolchains and signing identities unavailable on Linux host. |

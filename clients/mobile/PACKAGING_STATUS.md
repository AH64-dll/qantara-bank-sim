# Mobile & Tablet Packaging Status (P3)

| Target | Status | Details |
| --- | --- | --- |
| `mobile-web-preview` (`clients/mobile/web-preview/`, `@qantara-sim/mobile-preview`) | `VERIFIED` | Vite production bundle + TypeScript strict typecheck + Playwright verification on Android narrow mobile (`390×844` & `320×568` WCAG reflow), iOS (`390×844`), and tablet (`820×1180` portrait & `1024×768` landscape), covering `R01`–`R07` and `C01`–`C04` / `S02` in EN & AR. |
| `flutter-android` (`clients/mobile/pubspec.yaml`, `lib/`, `test/`) | `UNPROVISIONED_ON_HOST` | Complete Flutter/Dart source, tokens (`tokens.dart`), BigInt parser (`money.dart`), bilingual strings (`i18n.dart`), and tests (`mobile_journeys_test.dart`) present and structurally audited; Android SDK & Flutter toolchain unavailable on host to compile APK/run `flutter test`. |
| `flutter-ios` (`clients/mobile/`) | `UNPROVISIONED_ON_HOST` | Xcode / macOS iOS runner unavailable on Linux host. |

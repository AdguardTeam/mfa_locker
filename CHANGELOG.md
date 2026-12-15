# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project
adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [2.2.2] - 2026-12-15

No API changes.

### Changed

- CI: pull requests run tests, lint and signed builds of the example app for Android, iOS, macOS and Windows.

## [2.2.1] - 2026-12-07

No API changes.

### Changed

- README: the native biometric prompt reference now lives in `biometric_cipher`, which owns the
  per-platform strings, what the system substitutes and the known limits; the library-side section
  keeps only which operations reach a dialog. Claims were corrected against the source — macOS
  setup shows no dialog, a one-shot call prompts again in its own transaction, and Android's prompt
  is the system one only from API 28.

## [2.2.0] - 2026-11-27

No API changes.

### Changed

- Requires Flutter 3.47.8 or newer (`environment.flutter` raised from `>=3.35.0`)
- `biometric_cipher` Android build tooling: Android Gradle Plugin 8.9.1 → 8.11.1, Kotlin 2.1.0 → 2.2.20, Gradle wrapper 8.12 → 8.14.3.

## [2.1.0] - 2026-11-24

### Changed

- Updated `biometric_cipher` to 0.2.0; see that package's changelog for the Android changes it
  brings.
- Android: because 0.2.0 reports the device's real hardware-backed keystore status,
  `determineBiometricState` answers `BiometricState.tpmUnsupported` and `setupBiometry` throws
  `BiometricException(notAvailable)` on a device or emulator whose keys are not protected by secure
  hardware; 2.0.0 proceeded there.

## [2.0.0] - 2026-11-05

This release contains three breaking changes relative to `1.x`.

### Breaking

- Removed `BiometricConfig.windowsAuthData`. Callers that passed it no longer compile.
- Windows is no longer a supported biometric platform: every call that needs the plugin
  (`configureBiometricCipher`, `setupBiometry`, `BioCipherFunc.encrypt`/`decrypt`) throws
  `BiometricException(notAvailable)`, and `determineBiometricState` reports
  `BiometricState.tpmUnsupported`. Guard with `isBiometricCipherSupported` or catch the exception.
- Requires iOS 15.0 / macOS 12.0 (raised in `biometric_cipher` 0.1.0); apps below them can no longer
  resolve the pod.

### Added

- `isBiometricCipherSupported` — the platform predicate the plugin owns, re-exported from
  `package:locker/locker.dart`, so callers can branch without depending on `biometric_cipher`
  directly.

### Changed

- `biometric_cipher` 0.0.1 → 0.1.0 (pre-1.0, where a minor bump carries the breaking signal).

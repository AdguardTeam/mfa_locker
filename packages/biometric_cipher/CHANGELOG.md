# Changelog

All notable changes to this plugin are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project
adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [0.2.1] - 2026-12-07

No code or API changes.

### Changed

- README: the package now documents itself — platform support, installation, the API, the
  `ConfigData` mapping per platform, which calls show a native dialog, what the system substitutes,
  the known limits with the code behind each, and how to word the prompt copy. The prompt reference
  previously lived in the `locker` README.

## [0.2.0] - 2026-11-24

Breaking while the package is pre-1.0, where a minor bump is the signal.

### Breaking

- `getTPMStatus()` reports the real hardware protection of the Android keystore instead of always
  answering `TPMStatus.supported`. On a device or emulator whose keys are not protected by secure
  hardware it now answers `TPMStatus.unsupported`, and the plugin's own entry points follow it:
  `generateKey`, `encrypt` and `decrypt` throw `BiometricCipherException` with
  `BiometricCipherExceptionCode.biometricNotSupported` there, where they previously ran because the
  status was hard-coded. The `TPMStatus` values and the method signatures are unchanged.

### Fixed

- Android: the wrapping key is generated at an explicit 256-bit AES size; AndroidKeyStore's
  128-bit default no longer applies. The key alias and the ciphertext format are unchanged, so
  keys and data created before this release keep working.
- Android: key generation no longer fails with `NoSuchMethodError` on API 23–27. StrongBox is
  requested only where the API supports it, and `minSdk` stays at 23.
- Android: the unreachable `AUTH_DEVICE_CREDENTIAL` key branch is removed, and keys created below
  API 30 use the documented `-1` — authenticate for every use — instead of a zero-length validity
  window.
- Android: a hardware check that fails for an operational reason is retried on the next call
  instead of being cached as "unsupported" for the life of the repository. A completed check is
  still performed once.
- Android: `deleteKey` is un-gated — it no longer checks the crypto or biometry status and removes
  the key whenever it exists, where 0.1.0 threw `biometricNotSupported` and left the key behind when
  biometrics themselves were unavailable. `isKeyValid` is unchanged.

## [0.1.0] - 2026-11-05

Breaking while the package is pre-1.0, where a minor bump is the signal.

### Breaking

- Removed the native Windows implementation and the `windows` platform declaration; the plugin
  ships for Android, iOS and macOS only.
- Removed `ConfigData.windowsDataToSign` — constructor parameter, `fromMap` entry and `toMap` entry.
- Raised the minimum deployment targets to iOS 15.0 and macOS 12.0 in the shared Darwin podspec
  that both Apple platforms build against.

### Added

- `isBiometricCipherSupported` — a predicate telling callers whether the plugin has a native
  implementation on the current platform.

### Changed

- Package `description` now names Secure Enclave and Android Keystore and no longer advertises
  Windows.

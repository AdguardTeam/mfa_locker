# biometric_cipher

Flutter plugin for hardware-backed key operations behind biometric authentication: keys live in the
iOS/macOS Secure Enclave or the Android Keystore, and using them asks the OS to authenticate the
user. No key material crosses into Dart — the plugin stores, wraps and unwraps with the platform
primitive and hands back Base64 strings.

It is the native layer of the `locker` library and works on its own.

## Platform support

| Platform | Key storage | Minimum |
| --- | --- | --- |
| Android | Android Keystore — AES-256-GCM, hardware-backed where the device provides it | `minSdk 23` |
| iOS | Secure Enclave — ECIES P-256 (`eciesEncryptionCofactorX963SHA256AESGCM`) | iOS 15.0 |
| macOS | Secure Enclave — the same shared Darwin implementation | macOS 12.0 |
| Windows, web and everything else | none | — |

Windows support was removed in 0.1.0. `isBiometricCipherSupported` is the runtime predicate for the
three supported platforms: on anything else the calls that need native code fail, so guard the
first one with it.

Ciphertexts are opaque to callers and platform-specific — a blob produced on Android cannot be
decrypted on iOS. The Darwin path encrypts with the key's public half, so `encrypt` there needs no
authentication and suits small payloads (wrapping a master key, not sealing a database).

## Installation

The package is not published to pub.dev; depend on it through the repository. Add
`biometric_cipher` to your `pubspec.yaml`:

```yaml
dependencies:
  biometric_cipher:
    git:
      url: https://github.com/AdguardTeam/mfa_locker.git
      path: packages/biometric_cipher
      ref: v2.2.0  # Latest tag of the locker repository
```

The `ref` is a tag of the `locker` repository, not the plugin's own version: the plugin is versioned
separately and is at 0.2.x. The `path:` is resolved inside the checked-out repository, not against
your project — the plugin lives in the `locker` repository. Inside that repository, depend on it
by path instead:

```yaml
dependencies:
  biometric_cipher:
    path: packages/biometric_cipher
```

The package is pre-1.0, where a minor bump is the breaking-change signal (see
[CHANGELOG.md](CHANGELOG.md)).

## Quick start

```dart
import 'package:biometric_cipher/biometric_cipher.dart';
import 'package:biometric_cipher/data/biometric_status.dart';
import 'package:biometric_cipher/data/model/android_config.dart';
import 'package:biometric_cipher/data/model/config_data.dart';

final cipher = BiometricCipher();

if (!isBiometricCipherSupported) {
  return; // Android, iOS and macOS only
}

// The strings the native prompts may show. See "Biometric prompt text" below for what each
// platform actually reads.
await cipher.configure(
  config: const ConfigData(
    biometricPromptTitle: 'Unlock your wallet with Face ID',
    biometricPromptSubtitle: 'Use biometrics to continue',
    androidConfig: AndroidConfig(
      negativeButtonText: 'Cancel',
      promptTitle: 'Confirm it’s you',
      promptSubtitle: 'Use biometrics to continue',
      promptDescription: 'Touch the fingerprint sensor',
    ),
  ),
);

final status = await cipher.getBiometryStatus();
if (status != BiometricStatus.supported) {
  return; // no usable biometry on this device
}

const payload = 'a secret the biometric key protects';
const tag = 'com.example.biometric_key';

await cipher.generateKey(tag: tag); // iOS asks the user to confirm the setup

final wrapped = await cipher.encrypt(tag: tag, data: payload);
if (wrapped == null) {
  return; // the platform reported no result
}

final plain = await cipher.decrypt(tag: tag, data: wrapped);
// plain == payload

if (!await cipher.isKeyValid(tag: tag)) {
  // The enrollment changed and the key is gone for good: the wrapped value can no longer be
  // opened. Ask the user to enable biometrics again.
}

await cipher.deleteKey(tag: tag);
```

`configure` must run before the first `decrypt`. `generateKey`, `encrypt`, `deleteKey`, `isKeyValid`
and the two status calls do not check it.

## API

| Call | Returns |
| --- | --- |
| `configure({config})` | `Future<void>` |
| `getTPMStatus()` | `Future<TPMStatus>` |
| `getBiometryStatus()` | `Future<BiometricStatus>` |
| `generateKey({tag})` | `Future<void>` |
| `encrypt({tag, data})` | `Future<String?>` |
| `decrypt({tag, data})` | `Future<String?>` |
| `isKeyValid({tag})` | `Future<bool>` — checks the key without authenticating |
| `deleteKey({tag})` | `Future<void>` |

Which of these show a prompt is in [Where a dialog appears](#where-a-dialog-appears).

`getTPMStatus` answers whether a key generated here would be protected by secure hardware: the
Secure Enclave on Apple, a hardware-backed keystore on Android. `TPMStatus.tpmVersionUnsupported`
is reachable from neither platform today.

`configured` tells whether the last `configure` call succeeded.

## Configuration

`ConfigData` carries the strings; the two platforms read different halves of it.

| Field | Android | Apple |
| --- | --- | --- |
| `biometricPromptTitle` | Not read | `LAContext.localizedReason` for the iOS setup prompt |
| `biometricPromptSubtitle` | Not read | Not read |
| `AndroidConfig.promptTitle` | Prompt title | Not read |
| `AndroidConfig.promptSubtitle` | Prompt subtitle | Not read |
| `AndroidConfig.promptDescription` | Description, omitted when empty | Not read |
| `AndroidConfig.negativeButtonText` | Negative button, required | Not read |

Both platforms reject a configuration they cannot use: Android throws `configureError` when
`negativeButtonText` is empty, and Darwin throws `invalidArgument` when the top-level
`biometricPromptTitle` is missing.

## Biometric prompt text

Every platform exposes a different subset of the four strings, and the Apple prompt is largely built
by the OS.

### Where a dialog appears

| Call | Android | iOS | macOS |
| --- | --- | --- | --- |
| `configure`, `getTPMStatus`, `getBiometryStatus`, `isKeyValid`, `deleteKey` | None | None | None |
| `generateKey` | Silent — the key is created without authentication | `evaluatePolicy` shows the configured title as its reason | No dialog — the explicit evaluation is compiled out (`#if !os(macOS)`) |
| `encrypt` | Prompt with all four Android strings | None — encryption uses the public key | None |
| `decrypt` | Prompt with all four Android strings | System prompt built by Security; the configured reason does not reach it | Same |

### What the system substitutes

- **Android** — normally nothing. Title and negative-button text are required by
  `BiometricPrompt.PromptInfo`, subtitle and description are optional, and the plugin skips
  `setDescription` when the description is empty, so an empty description means no description at
  all rather than a system default. With `minSdk 23` and AndroidX Biometric `1.2.0-alpha05` the
  dialog is the platform `BiometricPrompt` on API 28+; on older releases AndroidX shows its own
  fingerprint compatibility dialog instead.
- **iOS** — the system builds the prompt around the reason. In the builds observed while preparing
  this documentation the title read `Touch ID for “<App>”`, the instruction line
  `Touch ID to continue with <App>.`, and the button `Cancel`. That wording is not API: it changes
  with the OS version and with the evaluation policy. See Apple's [`localizedReason`][reason],
  [`localizedCancelTitle`][cancel] and [`localizedFallbackTitle`][fallback]; the plugin sets only the
  first. A nil fallback title gives Apple's own default (`Use Passcode` on older SDKs, `Enter
  Password` on newer ones) — and because setup evaluates
  [`deviceOwnerAuthenticationWithBiometrics`][policy]
  ([`AuthenticationManager.swift:79-80`](darwin/Classes/Managers/AuthenticationManager.swift#L79-L80)),
  pressing that button returns `userFallback` rather than authenticating with the device passcode.
  When no title is configured at all, `generateKeyPair` falls back to the plugin's own literal
  `Authenticate to enable biometric access` — that string is the plugin's, not Apple's.
- **Locales are independent** — app-owned strings follow the app locale; system titles, buttons and
  instructions follow the OS locale, so a Spanish app can show English dialogs.
- **Face ID permission** — the first Face ID use may also show a system permission alert whose text
  comes from the host app's `NSFaceIDUsageDescription`, not from `ConfigData`.

[reason]: https://developer.apple.com/documentation/localauthentication/lacontext/localizedreason
[cancel]: https://developer.apple.com/documentation/localauthentication/lacontext/localizedcancelTitle
[fallback]: https://developer.apple.com/documentation/localauthentication/lacontext/localizedfallbacktitle
[policy]: https://developer.apple.com/documentation/localauthentication/lapolicy/deviceownerauthenticationwithbiometrics

### Known limits

| Limit | Cause |
| --- | --- |
| On Apple the configured reason reaches only the iOS setup prompt | Plugin. [`LAContextProtocol.swift:28`](darwin/Classes/Protocols/LAContextProtocol.swift#L28) redeclares `localizedReason` as a computed property over `objc_setAssociatedObject`, so the `LAContext` handed to Security in [`SecureEnclaveManager.swift:242`](darwin/Classes/Managers/SecureEnclaveManager.swift#L242) still has Apple's real property `nil` |
| No separate subtitle and description on Apple | Platform. `LAContext` exposes a single `localizedReason` |
| Face ID does not show the configured reason in this configuration | Platform: Face ID mostly ignores the reason, and can show it only next to a custom `localizedFallbackTitle`, which the plugin never sets |
| No custom cancel or fallback text on Apple | Plugin. `localizedCancelTitle` and `localizedFallbackTitle` are never set; the system `Cancel` is used |
| macOS shows no prompt when `generateKey` runs | Plugin, deliberate. `#if !os(macOS)` in `generateKeyPair` ([`SecureEnclaveManager.swift:91`](darwin/Classes/Managers/SecureEnclaveManager.swift#L91)) skips `requestBiometricAuthentication`, with the comment that the enrollment confirmation is redundant. The key is still created and the key lookup that follows still goes through Security, but no dialog appears — verified on macOS |
| One set of strings for every Android modality | Mixed. `BIOMETRIC_STRONG` (Class 3 fingerprint, iris or face) is requested and the same four strings serve whichever modality appears. On API 28+ the platform dialog picks it; below 28 AndroidX Biometric falls back to its own fingerprint compatibility dialog |

### Writing the copy

- Prefer modality-neutral text. `Touch the fingerprint sensor` is wrong on a device with strong face
  unlock, and `Touch ID for …` is the system's own title on Apple, not app copy — on Android both
  strings belong to the app and are shown for whichever modality the platform picks.
- On Apple, a single sentence is all the platform accepts; do not try to model Android's four slots
  as four Apple strings.
- Until the limitation above is fixed, treat the Apple reason as covering the setup prompt only, and
  do not rely on it to brand the unlocking dialog.

## Errors

Native failures arrive as `BiometricCipherException` with a `code` and a `message`:

```dart
try {
  final plain = await cipher.decrypt(tag: tag, data: wrapped);
} on BiometricCipherException catch (e) {
  switch (e.code) {
    case BiometricCipherExceptionCode.authenticationUserCanceled:
      // The user dismissed the prompt — keep the previous state.
    case BiometricCipherExceptionCode.keyPermanentlyInvalidated:
      // Enrollment changed; the key must be regenerated.
    case BiometricCipherExceptionCode.biometricNotSupported:
      // No biometrics here, or the Android key would not be hardware-backed.
    case BiometricCipherExceptionCode.configureError:
      // configure() was not called or was rejected.
    default:
      rethrow;
  }
}
```

| Code | Raised when |
| --- | --- |
| `invalidArgument` | An empty `tag` or `data`, or a missing required configuration value |
| `configureError` | `configure` was rejected or has not run yet |
| `keyNotFound` | No key exists for `tag` on Android; on Apple, a key that exists but cannot be fetched |
| `keyAlreadyExists` | `generateKey` was called for a tag that already has a key |
| `biometricNotSupported` | No usable biometry, or the Android keystore is not hardware-backed |
| `authenticationUserCanceled` | The user dismissed the prompt |
| `authenticationError` | Authentication failed for another reason |
| `keyPermanentlyInvalidated` | The key was invalidated by a biometric enrollment change |
| `secureEnclaveUnavailable` | The Apple platform has no Secure Enclave |
| `tpmUnsupported` | The device TPM is unsupported or has an incompatible version; no native implementation raises it today |
| `encryptionError`, `decryptionError`, `keyGenerationError`, `keyDeletionError` | The named operation failed after authentication |
| `unknown` | A native error with no mapped code |

## Key lifecycle

- A key is created once per `tag` and lives in the platform's secure storage until `deleteKey`.
- Adding or removing a fingerprint or face invalidates it permanently. `isKeyValid` reports that
  without a prompt, and `decrypt` throws `keyPermanentlyInvalidated`.
- On Android, `deleteKey`, `isKeyValid` and the status calls are un-gated, so a device that lost
  biometrics or hardware backing can still shed a key it can no longer use.
- A missing key is reported differently per platform: Android answers `keyNotFound`, Apple answers
  `keyPermanentlyInvalidated`. Handle both when a key may have been removed outside the plugin.
- Wrapped data is only as durable as the key: once the key is invalidated or deleted, whatever it
  protected is unrecoverable.

## Development

```bash
fvm flutter pub get
fvm flutter test
fvm flutter analyze --fatal-warnings --fatal-infos --no-pub .
```

Native code sits outside the Dart tests: the Swift tests are in
[`example/shared_native_test`](example/shared_native_test) and run from the example app's Xcode
targets, and the Android instrumented tests are in
[`android/src/androidTest`](android/src/androidTest). The example app in
[`example`](example) exercises the whole surface on device.

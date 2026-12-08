# Locker

A secure storage library for Dart/Flutter applications that provides encrypted key-value storage with multi-factor authentication support (password + biometrics).

## Features

- **AES-GCM Encryption** — All data is encrypted using industry-standard AES-GCM algorithm
- **Password Protection** — Argon2id key derivation from user password
- **Biometric Authentication** — Optional biometric unlock via Secure Enclave (iOS, macOS) and Android Keystore (Android)
- **Biometric Key Invalidation Detection** — Proactive detection of hardware key invalidation after biometric enrollment changes, with silent key validity probes (no biometric prompt)
- **HMAC Integrity Verification** — Detects storage tampering using HMAC-SHA256
- **Auto-Lock** — Automatic locking after configurable inactivity timeout
- **Secure Memory Management** — Erasable byte arrays that securely wipe sensitive data from memory
- **Atomic Writes** — Safe file operations to prevent data corruption
- **Scoped Transactions** — Group multiple operations (read + write) under one authentication; the master key is unwrapped once (a single biometric prompt) and reused for the whole transaction
- **Reactive State** — RxDart streams for monitoring lock/unlock state
- **No Logging or Telemetry** — The library never logs, prints, or transmits secrets, keys, or errors; it carries no logging dependency and surfaces failures by throwing exceptions to the caller

## Installation

Add `locker` to your `pubspec.yaml`:

```yaml
dependencies:
  locker:
    git:
      url: https://github.com/AdguardTeam/mfa_locker.git
      ref: v2.0.0  # Use the latest tag
```

Or for local development:

```yaml
dependencies:
  locker:
    path: ../locker
```

## Usage

### 1. Initialize the Locker

```dart
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:locker/locker.dart';

// Create locker instance with storage file
final file = File('/path/to/secure_storage.json');
final locker = MFALocker(file: file);

// Check if storage is already initialized
final isInitialized = await locker.isStorageInitialized;
if (isInitialized) {
  // Storage exists — unlock instead of init
}

// Create password cipher function
final passwordCipherFunc = PasswordCipherFunc(
  password: 'user_password',  // Pass String directly
  salt: salt,  // Use locker.salt after first init, or generate new
);

// Create initial entry data
final initialEntryMeta = EntryMeta.fromErasable(
  erasable: ErasableByteArray(Uint8List.fromList(utf8.encode('My Secret'))),
);
final initialEntryValue = EntryValue.fromErasable(
  erasable: ErasableByteArray(Uint8List.fromList(utf8.encode('secret_data_here'))),
);

// Wrap initial entry data
final initialEntry = EntryAddInput(
  meta: initialEntryMeta,
  value: initialEntryValue,
);

// Initialize with password and first entry
await locker.init(
  passwordCipherFunc: passwordCipherFunc,
  initialEntries: [initialEntry],
  lockTimeout: Duration(minutes: 5),
);
```

### 2. Listen to Lock State

```dart
locker.stateStream.listen((state) {
  switch (state) {
    case LockerState.locked:
      print('Locker is locked - authentication required');
      break;
    case LockerState.unlocked:
      print('Locker is unlocked - ready for operations');
      break;
  }
});
```

### 3. Read and Write Entries

```dart
// Write a new entry
final entryMeta = EntryMeta.fromErasable(
  erasable: ErasableByteArray(Uint8List.fromList(utf8.encode('API Key'))),
);
final entryValue = EntryValue.fromErasable(
  erasable: ErasableByteArray(Uint8List.fromList(utf8.encode('sk-abc123...'))),
);

final entryId = await locker.write(
  input: EntryAddInput(meta: entryMeta, value: entryValue),
  cipherFunc: passwordCipherFunc,
);

// Read entry value
final value = await locker.readValue(
  id: entryId,
  cipherFunc: passwordCipherFunc,
);

// Load all metadata (unlocks the locker if locked)
await locker.loadAllMeta(passwordCipherFunc);
final allMeta = locker.allMeta;
for (final entry in allMeta.entries) {
  print('Entry ID: ${entry.key}');
}

// Update an entry (meta, value, or both)
final updatedMeta = EntryMeta.fromErasable(
  erasable: ErasableByteArray(Uint8List.fromList(utf8.encode('Updated API Key'))),
);
await locker.update(
  input: EntryUpdateInput(id: entryId, meta: updatedMeta),
  cipherFunc: passwordCipherFunc,
);

// Delete an entry
await locker.delete(id: entryId, cipherFunc: passwordCipherFunc);

// Erase all storage data (irreversible)
await locker.eraseStorage();
```

#### Scoped Transactions (single biometric prompt + atomicity)

Operations that together form one user-intent action (e.g. *read a seed phrase → derive an account → save the updated entry*) can be grouped in a **scoped transaction**: the master key is unwrapped exactly once (the single biometric prompt), all changes are buffered in memory, and the file is written **once, atomically** on commit — so the whole action is "all or nothing".

```dart
import 'package:locker/locker.dart';

// withTransaction commits on success and aborts on error
await locker.withTransaction(bioCipherFunc, (txn) async {
  final seed = await txn.readValue(seedEntryId); // no extra prompt
  // ... derive the new account ...
  await txn.update(
    EntryUpdateInput(id: walletEntryId, value: newWalletValue),
  ); // no extra prompt, buffered until commit
});
```

The transaction lives only inside the `withTransaction` body: it commits when the body returns and aborts when the body throws. There is no separate `beginTransaction`/`commit`/`abort` API, so a transaction can never be held open by the caller — a single safe entry point keeps the invariant in the type system instead of the docs.

Only one transaction runs at a time: operations are serialized by a FIFO queue, so a second `withTransaction` waits for the first one to finish instead of failing. `lock()`, auto-lock, and `dispose()` abort the active transaction (and fail the queued operations) and erase its key material. A commit that is already in flight cannot be cancelled: it finishes, but its result is discarded and the call reports `LockerException` (`LockerExceptionType.locked`).

Because auto-lock aborts the active transaction, apps that run background work inside a `withTransaction` body (e.g. a migration) should suppress the auto-lock timer for the whole duration of the call — the wait in the FIFO queue plus the body — not only for the body.

`locker.allMeta` always exposes only committed metadata: the changes of an open `withTransaction` body become visible after the body commits. Every single public operation is an implicit transaction: one master-key unwrap and one atomic write, unchanged from the outside. Within a `withTransaction` body use only the `LockerTransaction` methods — calling a locker method there throws a `LockerException` (`LockerExceptionType.insideTransaction`) instead of deadlocking.

Values returned by `txn.readValue` are owned by the caller: erase them with `value.erase()` as soon as they are no longer needed (e.g. in a migration loop that reads and transforms every entry). Metadata from `locker.allMeta` is shared with the locker cache — treat it as read-only and never erase or mutate it.

### 4. Configure Biometric Authentication

Biometric authentication is available on Android, iOS and macOS only. Elsewhere the calls that need the plugin throw `BiometricException` with `notAvailable` — `configureBiometricCipher`, `setupBiometry` and `BioCipherFunc.encrypt`/`decrypt`; guard the call with `isBiometricCipherSupported` or catch it. `determineBiometricState` does not throw: it returns `BiometricState.tpmUnsupported`, which is the cheapest way to decide whether to show biometric UI.

```dart
import 'package:locker/locker.dart';

// Configure biometrics (call once at app startup)
if (isBiometricCipherSupported) {
  await locker.configureBiometricCipher(
    BiometricConfig(
      promptTitle: 'Authenticate',
      promptSubtitle: 'Use biometrics to unlock your vault',
      androidCancelButtonText: 'Cancel',
      androidPromptDescription: 'Authenticate to access your secure storage',
    ),
  );
}

// Check biometric availability
final biometricState = await locker.determineBiometricState();
if (biometricState.isAvailable) {
  // Biometrics available (availableButDisabled or enabled)
}

// Check biometric availability with key validation (no biometric prompt)
final state = await locker.determineBiometricState(
  biometricKeyTag: 'com.myapp.biometric_key',
);
if (state.isKeyInvalidated) {
  // Key was invalidated by biometric enrollment change — disable and re-setup
  await locker.teardownBiometry(
    passwordCipherFunc: passwordCipherFunc,
    biometricKeyTag: 'com.myapp.biometric_key',
  );
}

// Check if biometric unlock is currently enabled
final isEnabled = await locker.isBiometricEnabled;

// Enable biometric unlock (requires password confirmation)
final bioCipherFunc = BioCipherFunc(keyTag: 'com.myapp.biometric_key');
await locker.setupBiometry(
  bioCipherFunc: bioCipherFunc,
  passwordCipherFunc: passwordCipherFunc,
);

// Disable biometric unlock (password-only, no biometric prompt)
await locker.teardownBiometry(
  passwordCipherFunc: passwordCipherFunc,
);

// Disable biometric unlock and delete the hardware key
await locker.teardownBiometry(
  passwordCipherFunc: passwordCipherFunc,
  biometricKeyTag: 'com.myapp.biometric_key',
);
```

Each platform shows a different subset of these strings, and only some of them reach the prompt at
all — see [Biometric prompt text](packages/biometric_cipher/README.md#biometric-prompt-text) for the
per-platform breakdown.

### 5. Lock Management

```dart
// Manual lock
locker.lock();

// Read current lock timeout
final timeout = await locker.lockTimeout;

// Update auto-lock timeout
await locker.updateLockTimeout(
  lockTimeout: Duration(minutes: 10),
  cipherFunc: passwordCipherFunc,
);
```

### 6. Change Password

Using old password:
```dart
await locker.changePassword(
  existingCipherFunc: PasswordCipherFunc(
    password: 'old_password',
    salt: await locker.salt,
  ),
  newCipherFunc: PasswordCipherFunc(
    password: 'new_password',
    salt: await locker.salt,
  ),
);
```

Using biometrics:
```dart
await locker.changePassword(
  existingCipherFunc: BioCipherFunc(keyTag: 'biometric'),
  newCipherFunc: PasswordCipherFunc(
    password: 'new_password',
    salt: await locker.salt,
  ),
);
```

### 7. Cleanup

```dart
// Dispose when done
locker.dispose();
```

### 8. Error Handling

The library throws four main exception types:

- **`DecryptFailedException`** — wrong password or corrupted data
- **`BiometricException`** — biometric auth failures; check `BiometricExceptionType` for specifics:
  - `cancel` — user dismissed the biometric prompt
  - `failure` — authentication failed (wrong fingerprint, lockout) or the native cipher returned no data
  - `keyInvalidated` — hardware key permanently invalidated after biometric enrollment change
  - `keyNotFound` — biometric key does not exist in secure hardware
  - `keyAlreadyExists` — a biometric key with the given tag already exists in secure hardware
  - `notAvailable` — biometrics not available on device
  - `notConfigured` — biometric cipher not configured
  - On platforms where the plugin has no implementation (e.g. Windows), enabling biometrics throws `notAvailable` and `determineBiometricState` reports `BiometricState.tpmUnsupported`
- **`StorageException`** — storage errors (`notInitialized`, `alreadyInitialized`, `invalidStorage`, `entryNotFound`, `duplicateEntry`, `conflict`, `other`); the locker reuses these for storage-state conditions (e.g. `init` on an initialized storage)
- **`LockerException`** — locker session and API errors; check `LockerExceptionType` for specifics:
  - `locked` — the locker was locked or disposed while the operation was pending
  - `notUnlocked` — the unlocked session has not started (e.g. `allMeta` while locked)
  - `insideTransaction` — an `MFALocker` method was called from a `withTransaction` body
  - `transactionClosed` — a transaction method was called after the body finished
  - `invalidArgument` — a locker method was called with an invalid argument value

```dart
import 'package:locker/locker.dart';

try {
  await locker.loadAllMeta(cipherFunc);
} on DecryptFailedException {
  // Wrong password or corrupted data
} on BiometricException catch (e) {
  switch (e.type) {
    case BiometricExceptionType.cancel:
      // User cancelled — no action needed
    case BiometricExceptionType.keyInvalidated:
      // Key invalidated — disable biometrics and prompt re-setup
    default:
      // Other biometric failure
  }
} on StorageException catch (e) {
  // Storage error — check e.type for specifics
} on LockerException catch (e) {
  // Locker session error — check e.type for specifics
}
```

## Native Biometric Prompts

`BiometricConfig` asks each platform to localize its biometric dialogs. The library forwards it to
[`biometric_cipher`](packages/biometric_cipher/README.md#biometric-prompt-text), and that package
owns the native prompts: which string reaches which dialog, what the OS substitutes, how to word the
copy and what the platforms refuse to show are documented there.

`BiometricConfig` reaches the plugin as `ConfigData` through
[`BiometricConfig.toConfigData`](lib/security/models/biometric_config.dart), and the mapping is not
one-to-one:

| `BiometricConfig` | Fills | Shows on |
| --- | --- | --- |
| `promptTitle` | `ConfigData.biometricPromptTitle` and `AndroidConfig.promptTitle` | Android: the prompt title. iOS: the reason of the setup prompt — the only dialog the configured string reaches; the `decrypt` prompt is built by the system and the configured reason does not reach it (a [plugin limit](packages/biometric_cipher/README.md#known-limits)). macOS: never — setup shows no dialog |
| `promptSubtitle` | `ConfigData.biometricPromptSubtitle` and `AndroidConfig.promptSubtitle` | Android: the subtitle. Apple: never — it has no subtitle, and the plugin reads the top-level `biometricPromptSubtitle` on neither platform |
| `androidCancelButtonText` | `AndroidConfig.negativeButtonText` | Android: the negative button. Required — an empty value throws `configureError` |
| `androidPromptDescription` | `AndroidConfig.promptDescription` | Android: the description; empty means none |

The plugin table's "Not read" against `biometricPromptSubtitle` therefore says nothing about a
locker subtitle on Android: `AndroidConfig.promptSubtitle` carries the same string.

What stays a library concern is which operations reach a dialog at all. Everything below is about
biometric credentials — a call that passes a
[`PasswordCipherFunc`](lib/security/models/password_cipher_func.dart) never reaches the plugin and
shows no biometric dialog.

| Action | Android | iOS / macOS |
| --- | --- | --- |
| Enabling biometrics (`setupBiometry`) | Prompt during the wrap (`encrypt`); key generation itself is silent | iOS: the plugin's setup prompt. macOS: no dialog |
| Unlocking, or opening a transaction (`decrypt`) | Prompt | Prompt |
| Reading, writing or updating an entry inside an open transaction | No second prompt | No second prompt |
| A one-shot `write`, `readValue`, `update` or `delete` | Opens its own transaction, so the prompt appears again | Same |
| Changing the password | Prompt for the `existingCipherFunc` it is given; none for the old password | Same |
| Disabling biometrics, state probes, key deletion | No prompt | No prompt |

Inside an open `withTransaction` body the master key is unwrapped once, at open, and every later
entry operation reuses that AES key, so no operation adds a dialog of its own. The one-shot methods
are transactions too — `write`, `readValue`, `update`, `delete`, `changePassword` and
`updateLockTimeout` each open their own and unwrap with the `CipherFunc` the caller passes
([`MFALocker`](lib/locker/mfa_locker.dart)) — so a one-shot call with a `BioCipherFunc` prompts
again even immediately after an unlock, while `changePassword` with the old password shows no
biometric dialog and the `newCipherFunc` wrap adds none either. `determineBiometricState` is
silent by design, and with a `biometricKeyTag` it uses the internal
[`BiometricCipherProvider.isKeyValid`](lib/security/biometric_cipher_provider.dart) probe, which
never prompts either.

## Project Structure

```
locker/
├── lib/
│   ├── locker/           # Locker interface, MFALocker, LockerTransaction (single-auth transactions)
│   ├── security/         # Cipher functions, biometric config, BiometricCipherProvider
│   ├── storage/          # Encrypted storage interface and JSON file-backed implementation
│   ├── erasable/         # Secure memory management (ErasableByteArray)
│   └── utils/            # Cryptography utilities, reentrant lock (Sync), extensions
├── packages/
│   └── biometric_cipher/  # Native Flutter plugin wrapping Secure Enclave / Android Keystore (iOS, macOS, Android)
├── example/              # Demo Flutter app (mfa_demo) — UI → BLoC → Repository → MFALocker
└── test/                 # Unit tests (mocktail)
```

## Example App

The `example/` directory contains a full Flutter demo app showcasing:
- Password-based storage initialization
- Biometric authentication setup and key invalidation recovery
- Entry CRUD operations
- Auto-lock behavior
- Settings management

To run the example:

```bash
cd example
fvm flutter pub get

# Generate freezed classes (required)
fvm dart run build_runner build --delete-conflicting-outputs

fvm flutter run
```

---

## Building for CI/CD

This project uses [fvm](https://fvm.app/) (Flutter Version Management) to ensure consistent Flutter/Dart versions across environments.

### Prerequisites

1. **Install fvm:**
   ```bash
   dart pub global activate fvm
   ```

2. **Configure fvm for the project:**
   ```bash
   fvm install
   fvm use
   ```

### CI/CD Build Commands

```bash
# Library — analyze, test, format
fvm flutter pub get
fvm dart analyze
fvm flutter test
fvm dart format . --line-length 120
fvm dart fix --apply

# Example app — common setup (required before any platform build)
cd example
fvm flutter pub get
fvm dart run build_runner build --delete-conflicting-outputs
```

Platform-specific build commands (run from `example/`):

| Platform | Command |
|----------|---------|
| Android  | `fvm flutter build apk --release` |
| iOS      | `fvm flutter build ios --release --no-codesign` |
| macOS    | `fvm flutter build macos --release` |
| Windows  | `fvm flutter build windows --release` |

Windows builds are password-only: biometric authentication is not available on that platform.

### GitHub Actions Example

```yaml
name: CI

on:
  push:
    branches: [master]
  pull_request:
    branches: [master]

jobs:
  build:
    runs-on: ubuntu-latest

    steps:
      - uses: actions/checkout@v4

      - name: Install fvm
        run: dart pub global activate fvm

      - name: Setup Flutter via fvm
        run: |
          fvm install
          fvm flutter --version

      - name: Get dependencies
        run: fvm flutter pub get

      - name: Analyze
        run: fvm dart analyze

      - name: Run tests
        run: fvm flutter test

      - name: Check formatting
        run: fvm dart format --set-exit-if-changed .

      - name: Get example dependencies
        run: |
          cd example
          fvm flutter pub get

      - name: Generate freezed classes
        run: |
          cd example
          fvm dart run build_runner build --delete-conflicting-outputs

      - name: Build example (Android)
        run: |
          cd example
          fvm flutter build apk --release
```

### Environment Requirements

| Requirement | Version |
|-------------|---------|
| Dart SDK | >=3.5.0 <4.0.0 |
| Flutter SDK | 3.47.8 (pinned; constraint >=3.47.8 <4.0.0) |
| fvm | Latest |

Flutter version is pinned via `.ci-flutter-version` (currently **3.47.8**). Use `fvm` to match.

---

## Contributing

This is a source-available project maintained by **AdGuard Software Limited**.

**We do not accept pull requests from external contributors.** Development is handled internally to ensure code quality, security standards, and alignment with our product roadmap.

However, we welcome:
- **Bug reports** - Help us identify and fix issues
- **Feature suggestions** - Share your ideas for improvements
- **Documentation improvements** - Point out errors or unclear sections

Please see [CONTRIBUTING.md](CONTRIBUTING.md) for details on how to report issues and suggest features.

## Security

The library implements the following security measures:
- **Encryption**: AES-GCM for all data at rest
- **Key derivation**: Argon2id password hashing with per-vault salt
- **Integrity verification**: HMAC-SHA256 detects storage tampering
- **Master key wrapping**: Random master key encrypted per auth method (password/biometric)
- **Biometric key management**: hardware-backed keys in Secure Enclave / Android Keystore via the `biometric_cipher` plugin
- **Biometric key invalidation**: Proactive detection via silent `isKeyValid` probe when biometric enrollment changes (no biometric prompt); `BioCipherFunc` also performs fallback key validity checks during decrypt failures
- **Memory safety**: `ErasableByteArray` zeroes sensitive data on `erase()`; all operations auto-erase arguments in `finally` blocks
- **No logging**: secrets, keys, and errors are never written to logs or stdout, and the library carries no external logging/telemetry dependency — failures are propagated to the caller as exceptions

## License

MIT License

Copyright (c) 2026 AdGuard Software Limited

See [LICENSE](LICENSE) for details.

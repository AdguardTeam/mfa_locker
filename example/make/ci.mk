# Make targets used exclusively by CI (GitHub Actions workflows).
#
# These targets are intentionally self-contained and never depend on the
# developer-facing targets in Makefile, so CI can evolve without changing local
# workflows (and vice versa). They call the Flutter SDK selected by the workflow
# directly, not through fvm.
#
# The flutter-actions workflows export BUILD_NAME, BUILD_NUMBER, SIGNING_TYPE and
# MACOS_SIGNING_TYPE; make picks them up from the environment.

.PHONY: gha-prepare \
	gha-precache-android gha-precache-ios gha-precache-windows \
	gha-prepare-android gha-prepare-ios gha-prepare-macos gha-prepare-windows \
	gha-build-android-apk gha-config-ios gha-config-macos \
	gha-build-ios gha-build-macos gha-build-windows \
	gha-deps gha-format-check gha-analyze \
	gha-test-prepare gha-test

GHA_BUILD_NAME_ARG := $(if $(BUILD_NAME),--build-name=$(BUILD_NAME),)
GHA_BUILD_NUMBER_ARG := $(if $(BUILD_NUMBER),--build-number=$(BUILD_NUMBER),)

### Environment preparation

# Dependencies and code generation.
gha-prepare:
	@echo "*  Resolving dependencies... *"
	flutter pub get
	@echo "*  Running code generation... *"
	dart run build_runner build --delete-conflicting-outputs
	@echo "*  Project prepared. *"

### Platform artifact precaching

gha-precache-android:
	flutter precache --android

gha-precache-ios:
	flutter precache --ios

gha-precache-windows:
	flutter precache --windows

### Platform preparation

gha-prepare-android: gha-prepare gha-precache-android

gha-prepare-ios: gha-prepare gha-precache-ios
	@echo "*  Installing iOS pods... *"
	cd ios && bundle exec pod install
	@echo "*  iOS pods installed. *"

gha-prepare-macos: gha-prepare
	@echo "*  Installing macOS pods... *"
	cd macos && bundle exec pod install
	@echo "*  macOS pods installed. *"

gha-prepare-windows: gha-prepare gha-precache-windows

### Android

gha-build-android-apk:
	@echo "*  Building Android APK... *"
	flutter build apk --release -t 'lib/main.dart' $(GHA_BUILD_NAME_ARG) $(GHA_BUILD_NUMBER_ARG) --no-pub
	@echo "*  Android APK build complete. *"

### Apple platforms
# Xcode project configuration is generated here; the build itself is done by Fastlane.

# Flutter runs CocoaPods itself during the config-only build, so point it at the
# bundle pinned by the platform Gemfile instead of the system CocoaPods.
gha_bundle = BUNDLE_GEMFILE=$(CURDIR)/$(1)/Gemfile bundle exec

gha-config-ios:
	@echo "*  Generating iOS build config... *"
	$(call gha_bundle,ios) pod --version
	$(call gha_bundle,ios) flutter build ios --release --config-only $(GHA_BUILD_NAME_ARG) $(GHA_BUILD_NUMBER_ARG) --no-pub
	@echo "*  iOS build config generated. *"

gha-config-macos:
	@echo "*  Generating macOS build config... *"
	$(call gha_bundle,macos) pod --version
	$(call gha_bundle,macos) flutter build macos --release --config-only $(GHA_BUILD_NAME_ARG) $(GHA_BUILD_NUMBER_ARG) --no-pub
	@echo "*  macOS build config generated. *"

gha-build-ios:
	@echo "*  Building iOS app ($(SIGNING_TYPE))... *"
	cd ios && bundle exec fastlane build_ipa type:"$(SIGNING_TYPE)"
	@echo "*  iOS build complete. *"

gha-build-macos:
	@echo "*  Building macOS app ($(MACOS_SIGNING_TYPE))... *"
	cd macos && bundle exec fastlane build_macos_app type:"$(MACOS_SIGNING_TYPE)"
	@echo "*  macOS build complete. *"

### Windows

gha-build-windows:
	@echo "*  Building Windows app... *"
	flutter build windows -t 'lib/main.dart' $(GHA_BUILD_NAME_ARG) $(GHA_BUILD_NUMBER_ARG) --no-pub
	@echo "*  Windows build complete. *"

### Lint
# Covers the library (repository root), the biometric_cipher plugin and the
# example app. gha-analyze needs gha-prepare first (example code generation).

gha-deps:
	@echo "*  Resolving dependencies... *"
	cd .. && flutter pub get
	cd ../packages/biometric_cipher && flutter pub get
	@echo "*  Dependencies resolved. *"

gha-format-check:
	@echo "*  Checking formatting... *"
	cd .. && dart format -o none --set-exit-if-changed --line-length 120 \
		lib test packages/biometric_cipher/lib packages/biometric_cipher/test example/lib
	@echo "*  Formatting check complete. *"

gha-analyze:
	@echo "*  Analyzing code... *"
	cd .. && flutter analyze --fatal-warnings --fatal-infos --no-pub .
	cd ../packages/biometric_cipher && flutter analyze --fatal-warnings --fatal-infos --no-pub .
	flutter analyze --fatal-warnings --fatal-infos --no-pub .
	@echo "*  Code analysis complete. *"

### Tests
# The tests belong to the library (repository root) and to the biometric_cipher
# plugin, not to the example app, so these targets step out of example/.

gha-test-prepare:
	@echo "*  Resolving test dependencies... *"
	cd .. && flutter pub get
	cd ../packages/biometric_cipher && flutter pub get
	@echo "*  Test dependencies resolved. *"

gha-test:
	@echo "*  Running library tests... *"
	cd .. && flutter test --no-pub --reporter github
	@echo "*  Running biometric_cipher tests... *"
	cd ../packages/biometric_cipher && flutter test --no-pub --reporter github
	@echo "*  Tests complete. *"

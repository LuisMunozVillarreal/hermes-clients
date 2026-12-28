.PHONY: help hermes-clients-test hermes-clients-build hermes-clients-lint hermes-clients-install hermes-clients-receiver-sync hermes-clients-receiver-test

help:
	@echo "  make hermes-clients-build            Build the Android debug APK"
	@echo "  make hermes-clients-test             Run Android JVM tests"
	@echo "  make hermes-clients-lint             Lint the Android app"
	@echo "  make hermes-clients-install          Build + adb install the Android app"
	@echo "  make hermes-clients-receiver-sync     Sync receiver dependencies"
	@echo "  make hermes-clients-receiver-test     Run receiver tests"

.PHONY: test build lint install receiver-sync receiver-test receiver-run

# Defaults for the development environment; override with `make JAVA_HOME=...`.
JAVA_HOME ?= $(HOME)/.local/jdks/jdk-17.0.20.1+1
ANDROID_HOME ?= $(HOME)/Android/Sdk
ANDROID_SDK_ROOT ?= $(HOME)/Android/Sdk

export JAVA_HOME ANDROID_HOME ANDROID_SDK_ROOT
export PATH := $(JAVA_HOME)/bin:$(PATH)

test:
	cd android && ./gradlew test

build:
	cd android && ./gradlew assembleDebug

lint:
	cd android && ./gradlew lintProductionDebug lintSandboxDebug

install: build
	adb install -r android/app/build/outputs/apk/production/debug/app-production-debug.apk

receiver-sync:
	cd receiver && uv sync --extra dev

receiver-test:
	cd receiver && uv run pytest -q

receiver-run:
	cd receiver && uv run call-log-receiver

hermes-clients-test: test
hermes-clients-build: build
hermes-clients-lint: lint
hermes-clients-install: install
hermes-clients-receiver-sync: receiver-sync
hermes-clients-receiver-test: receiver-test

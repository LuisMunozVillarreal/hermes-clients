.PHONY: help hermes-bridge-test hermes-bridge-build hermes-bridge-lint hermes-bridge-install hermes-bridge-receiver-sync hermes-bridge-receiver-test

help:
	@echo "  make hermes-bridge-build            Build the hermes-bridge Android debug APK"
	@echo "  make hermes-bridge-test             Run hermes-bridge JVM tests"
	@echo "  make hermes-bridge-lint             Lint hermes-bridge"
	@echo "  make hermes-bridge-install          Build + adb install hermes-bridge"
	@echo "  make hermes-bridge-receiver-sync     Sync hermes-bridge receiver dependencies"
	@echo "  make hermes-bridge-receiver-test     Run receiver tests"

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

hermes-bridge-test: test
hermes-bridge-build: build
hermes-bridge-lint: lint
hermes-bridge-install: install
hermes-bridge-receiver-sync: receiver-sync
hermes-bridge-receiver-test: receiver-test

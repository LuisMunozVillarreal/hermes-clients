.PHONY: test build lint install receiver-sync receiver-test receiver-run

# Defaults for the development environment; override with `make JAVA_HOME=...`.
JAVA_HOME ?= $(HOME)/.local/jdks/jdk-17.0.20.1+1
ANDROID_HOME ?= $(HOME)/Android/Sdk
ANDROID_SDK_ROOT ?= $(HOME)/Android/Sdk

export JAVA_HOME ANDROID_HOME ANDROID_SDK_ROOT
export PATH := $(JAVA_HOME)/bin:$(PATH)

test:
	./gradlew test

build:
	./gradlew assembleDebug

lint:
	./gradlew lintProductionDebug lintSandboxDebug

install: build
	adb install -r app/build/outputs/apk/debug/app-debug.apk

receiver-sync:
	cd receiver && uv sync --extra dev

receiver-test:
	cd receiver && uv run pytest -q

receiver-run:
	cd receiver && uv run call-log-receiver

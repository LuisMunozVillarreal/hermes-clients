.PHONY: help hermes-bridge-test hermes-bridge-build hermes-bridge-lint hermes-bridge-install hermes-bridge-receiver-sync hermes-bridge-receiver-test

help:
	@echo "  make hermes-bridge-build            Build the hermes-bridge Android debug APK"
	@echo "  make hermes-bridge-test             Run hermes-bridge JVM tests"
	@echo "  make hermes-bridge-lint             Lint hermes-bridge"
	@echo "  make hermes-bridge-install          Build + adb install hermes-bridge"
	@echo "  make hermes-bridge-receiver-sync     Sync hermes-bridge receiver dependencies"
	@echo "  make hermes-bridge-receiver-test     Run receiver tests"

hermes-bridge-test:
	$(MAKE) -C apps/hermes-bridge test

hermes-bridge-build:
	$(MAKE) -C apps/hermes-bridge build

hermes-bridge-lint:
	$(MAKE) -C apps/hermes-bridge lint

hermes-bridge-install:
	$(MAKE) -C apps/hermes-bridge install

hermes-bridge-receiver-sync:
	$(MAKE) -C apps/hermes-bridge receiver-sync

hermes-bridge-receiver-test:
	$(MAKE) -C apps/hermes-bridge receiver-test

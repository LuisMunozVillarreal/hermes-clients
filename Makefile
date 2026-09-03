.PHONY: help call-log-companion-test call-log-companion-build call-log-companion-lint call-log-companion-install call-log-companion-receiver-sync call-log-companion-receiver-test

help:
	@echo "  make call-log-companion-build            Build the call-log-companion Android debug APK"
	@echo "  make call-log-companion-test             Run call-log-companion JVM tests"
	@echo "  make call-log-companion-lint             Lint call-log-companion"
	@echo "  make call-log-companion-install          Build + adb install call-log-companion"
	@echo "  make call-log-companion-receiver-sync     Sync call-log-companion receiver dependencies"
	@echo "  make call-log-companion-receiver-test     Run receiver tests"

call-log-companion-test:
	$(MAKE) -C apps/call-log-companion test

call-log-companion-build:
	$(MAKE) -C apps/call-log-companion build

call-log-companion-lint:
	$(MAKE) -C apps/call-log-companion lint

call-log-companion-install:
	$(MAKE) -C apps/call-log-companion install

call-log-companion-receiver-sync:
	$(MAKE) -C apps/call-log-companion receiver-sync

call-log-companion-receiver-test:
	$(MAKE) -C apps/call-log-companion receiver-test

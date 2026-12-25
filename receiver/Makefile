.PHONY: sync test run

sync:
	uv sync --extra dev

test:
	uv run pytest -q

run:
	uv run call-log-receiver

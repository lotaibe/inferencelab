.PHONY: setup test test-py test-gw dashboards stack-mock stack-down rehearse smoke fetch

setup:
	uv sync
	cd gateway && ./gradlew installDist -q

test: test-py test-gw

test-py:
	uv run pytest -q --timeout=180

test-gw:
	cd gateway && ./gradlew test -q

dashboards:
	uv run python observability/build_dashboards.py

stack-mock:
	docker compose --profile mock up -d --build

stack-down:
	docker compose --profile mock --profile replay down

rehearse:
	cd gateway && ./gradlew installDist -q
	uv run python scripts/job_runner.py --spec experiments/000_smoke/job.yaml --engine mock --out runs/rehearsal

smoke:
	uv run python scripts/hfjobs.py submit experiments/000_smoke/job.yaml

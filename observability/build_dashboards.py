from __future__ import annotations

import json
from pathlib import Path

DS = {"type": "prometheus", "uid": "prometheus"}
OUT = Path(__file__).parent / "dashboards"

KV = "(vllm:kv_cache_usage_perc or vllm:gpu_cache_usage_perc)"
ITL_BUCKET = "(vllm:inter_token_latency_seconds_bucket or vllm:time_per_output_token_seconds_bucket)"


def q(expr: str, legend: str = "") -> dict:
    return {"datasource": DS, "expr": expr, "legendFormat": legend, "refId": legend or "A"}


def pct(metric_bucket: str, quantiles=(0.5, 0.95, 0.99), window="30s") -> list[dict]:
    return [
        q(f"histogram_quantile({x}, sum by (le) (rate({metric_bucket}[{window}])))", f"p{int(x * 100)}")
        for x in quantiles
    ]


def panel(
    title: str,
    targets: list[dict],
    unit: str = "short",
    w: int = 12,
    h: int = 8,
    desc: str = "",
    kind: str = "timeseries",
    stack: bool = False,
) -> dict:
    p = {
        "type": kind,
        "title": title,
        "description": desc,
        "datasource": DS,
        "targets": targets,
        "gridPos": {"w": w, "h": h},
        "fieldConfig": {
            "defaults": {
                "unit": unit,
                "custom": {
                    "lineWidth": 2,
                    "fillOpacity": 8,
                    "stacking": {"mode": "normal" if stack else "none"},
                },
            },
            "overrides": [],
        },
        "options": {"legend": {"displayMode": "list", "placement": "bottom"}, "tooltip": {"mode": "multi"}},
    }
    return p


def dashboard(uid: str, title: str, panels: list[dict], desc: str) -> dict:
    x = y = 0
    row_h = 0
    for i, p in enumerate(panels):
        p["id"] = i + 1
        w, h = p["gridPos"]["w"], p["gridPos"]["h"]
        if x + w > 24:
            x, y = 0, y + row_h
            row_h = 0
        p["gridPos"].update(x=x, y=y)
        x += w
        row_h = max(row_h, h)
    return {
        "uid": uid,
        "title": title,
        "description": desc,
        "tags": ["inferencelab"],
        "timezone": "utc",
        "schemaVersion": 39,
        "version": 1,
        "refresh": "5s",
        "time": {"from": "now-15m", "to": "now"},
        "panels": panels,
        "templating": {"list": []},
        "annotations": {"list": []},
    }


def serving() -> dict:
    return dashboard(
        "il-serving",
        "InferenceLab · Serving performance",
        [
            panel(
                "TTFT (engine)",
                pct("vllm:time_to_first_token_seconds_bucket"),
                "s",
                desc="vLLM-measured time to first token. Client-side TTFT additionally includes gateway queueing.",
            ),
            panel("Inter-token latency (engine)", pct(ITL_BUCKET), "s"),
            panel("End-to-end latency (engine)", pct("vllm:e2e_request_latency_seconds_bucket"), "s"),
            panel(
                "Time per output token",
                pct("vllm:request_time_per_output_token_seconds_bucket"),
                "s",
                desc="Per-request TPOT histogram (vLLM >= 0.8); empty on older versions.",
            ),
            panel(
                "Token throughput",
                [
                    q("rate(vllm:prompt_tokens_total[30s])", "input tok/s"),
                    q("rate(vllm:generation_tokens_total[30s])", "output tok/s"),
                ],
                "short",
            ),
            panel(
                "Completed requests/s",
                [
                    q(
                        "sum by (finished_reason) (rate(vllm:request_success_total[30s]))",
                        "{{finished_reason}}",
                    )
                ],
                "reqps",
                stack=True,
            ),
        ],
        "Engine-level latency and throughput as vLLM reports them.",
    )


def engine() -> dict:
    return dashboard(
        "il-engine",
        "InferenceLab · GPU / engine health",
        [
            panel(
                "KV cache utilisation",
                [q(KV, "kv used")],
                "percentunit",
                desc="Fraction of KV blocks allocated. Global gauge: it does not say which request holds what.",
            ),
            panel(
                "Running vs waiting requests",
                [q("vllm:num_requests_running", "running"), q("vllm:num_requests_waiting", "waiting")],
            ),
            panel(
                "Preemptions/s",
                [
                    q(
                        "rate(vllm:num_preemptions_total[1m]) or rate(vllm:num_preemptions[1m])",
                        "preemptions/s",
                    )
                ],
                "short",
            ),
            panel(
                "Engine queue time",
                pct("vllm:request_queue_time_seconds_bucket"),
                "s",
                desc="Time inside vLLM's waiting queue (distinct from gateway queue time).",
            ),
            panel(
                "GPU utilisation",
                [q("DCGM_FI_DEV_GPU_UTIL or il_gpu_utilization_percent", "gpu %")],
                "percent",
            ),
            panel(
                "GPU memory used",
                [q("DCGM_FI_DEV_FB_USED * 1024 * 1024 or il_gpu_memory_used_bytes", "fb used")],
                "bytes",
            ),
        ],
        "KV-cache pressure, scheduler queues and preemption, GPU telemetry.",
    )


def admission() -> dict:
    return dashboard(
        "il-admission",
        "InferenceLab · Admission controller",
        [
            panel(
                "Reserved vs budget (tokens)",
                [
                    q("gateway_admission_budget_tokens >= 0", "budget"),
                    q("gateway_estimated_active_tokens", "reserved (active)"),
                    q("gateway_estimated_queued_tokens", "queued demand"),
                ],
                "short",
                w=24,
                desc="Token reservations held by admitted requests against the policy budget.",
            ),
            panel(
                "Gateway queue depth & active",
                [q("gateway_queue_depth", "queued"), q("gateway_active_requests", "active")],
            ),
            panel(
                "Admission rate",
                [
                    q("rate(gateway_requests_admitted_total[30s])", "admitted"),
                    q("sum by (reason) (rate(gateway_requests_rejected_total[30s]))", "rejected: {{reason}}"),
                ],
                "reqps",
            ),
            panel("Gateway queue wait", pct("gateway_queue_wait_seconds_bucket"), "s"),
            panel(
                "Admission decision time", pct("gateway_admission_decision_seconds_bucket", (0.5, 0.99)), "s"
            ),
            panel(
                "Observed engine KV (as the controller sees it)",
                [
                    q("gateway_engine_kv_usage_observed >= 0", "kv observed"),
                    q("gateway_engine_metrics_stale", "metrics stale (1 = safe mode)"),
                ],
                "short",
            ),
            panel(
                "Input estimate / actual",
                pct("gateway_input_estimate_error_ratio_bucket", (0.1, 0.5, 0.9), "1m"),
                "short",
                desc="1.0 = perfect estimate; <1 under-reserves, >1 over-reserves.",
            ),
        ],
        "Budget, queue and admission decisions of the Kotlin gateway.",
    )


def experience() -> dict:
    return dashboard(
        "il-experience",
        "InferenceLab · Request experience",
        [
            panel(
                "Outcomes/s",
                [q("sum by (outcome) (rate(gateway_request_outcomes_total[30s]))", "{{outcome}}")],
                "reqps",
                stack=True,
            ),
            panel(
                "Success rate",
                [
                    q(
                        'sum(rate(gateway_request_outcomes_total{outcome="completed"}[1m])) / '
                        "sum(rate(gateway_request_outcomes_total[1m]))",
                        "completed / all",
                    )
                ],
                "percentunit",
            ),
            panel(
                "Cancellations/s",
                [q("sum by (stage) (rate(gateway_requests_cancelled_total[30s]))", "{{stage}}")],
                "reqps",
            ),
            panel("Gateway request duration", pct("gateway_request_duration_seconds_bucket"), "s"),
            panel("Upstream TTFT after admission", pct("gateway_upstream_ttft_seconds_bucket"), "s"),
            panel(
                "Open requests (leak check)",
                [
                    q("gateway_open_requests", "open"),
                    q("gateway_reservation_double_release_total", "double releases"),
                ],
            ),
        ],
        "What clients experience: success, cancellations, queueing and end-to-end time.",
    )


def main() -> None:
    OUT.mkdir(parents=True, exist_ok=True)
    for d in (serving(), engine(), admission(), experience()):
        (OUT / f"{d['uid']}.json").write_text(json.dumps(d, indent=2))
        print("wrote", OUT / f"{d['uid']}.json")


if __name__ == "__main__":
    main()

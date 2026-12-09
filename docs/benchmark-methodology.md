# Benchmark methodology

## Environment

| | |
|---|---|
| GPU | HF Jobs `l4x1`: one L4 24 GB, 8 vCPU, 30 GB RAM |
| Engine | `vllm/vllm-openai:v0.34.0`, `--max-model-len 16384 --no-enable-prefix-caching --gpu-memory-utilization 0.90` |
| Model | `mistralai/Mistral-7B-Instruct-v0.3` at `c170c708c41dac9275d15a8fff4eca08d52bab71`, bf16, mounted read-only |
| Gateway | JDK 21, Ktor 3.3.0 |
| Harness | Python 3.12, `uv sync --frozen` |

Harness, gateway and engine share one machine, so there is no network latency in the numbers.
They do share 8 vCPUs with vLLM's API server; the gateway overhead pair in 001 bounds that.

Every run writes `manifest.json` with the git SHA, `nvidia-smi` output, vLLM `/version` and
`/v1/models`, the `VLLM_*` and `GATEWAY_*` environment without secrets, and the full harness
config. The job runner also keeps `engine.log`, `gpu.csv`, the gateway's effective config and its
final queue state.

## Workloads

| Profile | Prompt | Output |
|---|---|---|
| short_chat | 128 | 128 |
| long_prompt | 4096 | 128 |
| long_generation | 128 | 1024 |
| balanced | 1024 | 512 |
| context_heavy | 8192 | 256 |

`heterogeneous` mixes four classes and tags each request with its class:

| Class | Share | Prompt median | Output median |
|---|---|---|---|
| chat | 60% | 200 | 150 |
| rag | 15% | 3000 | 200 |
| generation | 15% | 200 | 800 |
| context_heavy | 10% | 7000 | 256 |

Sizes are clipped log-normals.

Prompts are built with the model tokenizer to an exact token count, and a test checks it.
`ignore_eos` makes every output exactly `max_tokens` long, so decode load is controlled. Each
prompt starts with its own request number, so prompts share no prefix past the chat template, and
prefix caching is off. The seed fixes arrivals, shapes, users and text. Warm-up requests use a
different seed and are not recorded.

## Load

Open-loop patterns are Poisson, constant, burst and ramp. Time-varying rates use thinning. A
request is sent at its scheduled time no matter how many are outstanding. If the client cap of
4096 outstanding requests is hit, the run is flagged, because the load was no longer open.

Closed loop runs N workers. It is kept for comparison only, because it hides overload.

Rates are relative to capacity. A closed-loop probe at concurrency 64 for 60 s measures
saturation throughput, and open-loop rates are given as `rate_frac` of it. In a policy comparison
the `direct` run measures capacity once and every other run reuses it, so every policy sees the
same offered load.

Between points the runner waits until vLLM has nothing running or waiting and the gateway is
idle.

## Metrics

| Metric | Definition | Source |
|---|---|---|
| TTFT | send to first content chunk, including gateway queue, engine queue and prefill | client |
| ITL | gap between content chunks, pooled over successful requests | client |
| TPOT | (e2e - TTFT) / (completion tokens - 1), per request | client |
| e2e | send to end of stream | client |
| gateway queue | `X-Gateway-Queue-Ms` header, `gateway_queue_wait_seconds` | gateway |
| engine queue | change in `vllm:request_queue_time_seconds` over the point | vLLM |
| KV usage, running, waiting, preemptions | vLLM `/metrics` every second | vLLM |
| GPU utilisation and memory | `nvidia-smi` every second, `gpu.csv` | NVIDIA |
| outcome | ok, rejected (429 or 503), error, timeout, client_error | client |

Goodput is completed requests per second that meet both the TTFT and TPOT targets. SLO
attainment divides SLO-meeting requests by offered requests, so rejections count against a
policy. The targets are set from 001, written into findings.md, and not changed after that.

## Config files

A harness config is a list or a sweep of load points:

```yaml
name: 001_unrestricted_baseline
target: http://127.0.0.1:8000
engine: http://127.0.0.1:8000
model: mistralai/Mistral-7B-Instruct-v0.3
api: chat
stream: true
seed: 42
num_users: 8
timeout_s: 600
warmup_requests: 4
tokenizer: hf
scrape: {interval_s: 1.0, targets: {vllm: http://127.0.0.1:8000/metrics}}
base: {profile: short_chat, pattern: {kind: poisson, duration_s: 120}}
sweep: {profile: [short_chat, long_prompt], pattern.rate_frac: [0.5, 1.0]}
```

`points: [...]` can replace `base` and `sweep`.

A job spec lists runs on one engine:

```yaml
vllm_args: "--max-model-len 16384 --no-enable-prefix-caching"
mock_args: "--time-scale 0.2"
runs:
  - name: direct
    bench: experiments/002_policy_comparison/bench.yaml
  - name: gw-token
    gateway_env: {GATEWAY_POLICY: token_budget, GATEWAY_TOKEN_BUDGET: "kv*0.9"}
    bench: experiments/002_policy_comparison/bench.yaml
    bench_set: ["base.pattern.duration_s=60"]
```

`kv*0.9` means 90% of the engine's KV capacity in tokens.
A run can set `engine_args`; the runner restarts vLLM with them when they differ from the
previous run's.

## Threats to validity

- One model. Models with more KV per token, such as MHA models, may behave differently.
- `ignore_eos` makes output length known. Real `max_tokens` overstates output, so real peak
  reservations are more conservative than here.
- An L4 has far less memory bandwidth than an A100 or H100, which changes the prefill and decode
  balance.
- Harness, gateway and engine share CPUs.
- The capacity probe may under-estimate KV-heavy profiles because of preemption. It is only used
  to normalise load.

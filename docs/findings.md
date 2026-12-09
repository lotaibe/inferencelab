# Findings

Numbers from the mock engine are never reported here.

## 000 smoke, 2026-12-09

Run `000_smoke-20261209-140004-b0f71c4`, 457 s billed. vLLM 0.34.0 starts with the pinned flags,
all metric names the code reads exist, and the KV cache is 696 blocks of 64 tokens, 44,544
tokens. The block size was 16 in the code; `kv_budget` now reads it from the engine.

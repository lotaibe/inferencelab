from __future__ import annotations

import math
import random
from dataclasses import dataclass


@dataclass(frozen=True)
class Shape:
    klass: str
    input_tokens: int
    output_tokens: int


@dataclass(frozen=True)
class Profile:
    name: str
    description: str
    mixture: tuple[tuple[float, str, object, object], ...]

    def sample(self, rng: random.Random) -> Shape:
        r = rng.random() * sum(w for w, *_ in self.mixture)
        for w, klass, ins, outs in self.mixture:
            if r < w:
                return Shape(klass, _draw(ins, rng), _draw(outs, rng))
            r -= w
        w, klass, ins, outs = self.mixture[-1]
        return Shape(klass, _draw(ins, rng), _draw(outs, rng))


def _draw(spec, rng: random.Random) -> int:
    if isinstance(spec, int):
        return spec
    kind, median, sigma, lo, hi = spec
    assert kind == "lognormal"
    return int(min(hi, max(lo, round(math.exp(rng.gauss(math.log(median), sigma))))))


def _fixed(name: str, desc: str, i: int, o: int) -> Profile:
    return Profile(name, desc, ((1.0, name, i, o),))


PROFILES: dict[str, Profile] = {
    p.name: p
    for p in [
        _fixed("short_chat", "Interactive workload", 128, 128),
        _fixed("long_prompt", "Prefill pressure", 4096, 128),
        _fixed("long_generation", "Decode pressure", 128, 1024),
        _fixed("balanced", "Mixed prefill/decode", 1024, 512),
        _fixed("context_heavy", "KV-cache pressure", 8192, 256),
        Profile(
            "heterogeneous",
            "Realistic mixed demand: mostly chat with long-tail heavy requests",
            (
                (0.60, "chat", ("lognormal", 200, 0.6, 16, 1024), ("lognormal", 150, 0.5, 16, 512)),
                (0.15, "rag", ("lognormal", 3000, 0.4, 1024, 7000), ("lognormal", 200, 0.4, 32, 512)),
                (0.15, "generation", ("lognormal", 200, 0.5, 16, 1024), ("lognormal", 800, 0.3, 256, 1536)),
                (
                    0.10,
                    "context_heavy",
                    ("lognormal", 7000, 0.2, 4096, 10000),
                    ("lognormal", 256, 0.3, 64, 512),
                ),
            ),
        ),
    ]
}


def get_profile(name: str) -> Profile:
    try:
        return PROFILES[name]
    except KeyError:
        raise KeyError(f"unknown profile {name!r}; choose from {sorted(PROFILES)}") from None

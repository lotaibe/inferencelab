import re
from dataclasses import dataclass
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PAGE = ROOT / "docs/explainer/index.html"
IMG = ROOT / "docs/img"

STYLE = """
.frame { fill: none; stroke: #c2c2c2; stroke-dasharray: 4 4; }
.box { fill: none; stroke: #c2c2c2; stroke-width: 1.25; }
.main { fill: rgba(37, 125, 224, .12); stroke: #257de0; stroke-width: 2; }
.base { fill: #f0f0f0; stroke: #c2c2c2; stroke-width: 1.25; }
.edge { fill: none; stroke: #b0b0b0; stroke-width: 1.25; }
.arrowhead { fill: #b0b0b0; }
text { font-family: system-ui, -apple-system, "Segoe UI", sans-serif; }
.group { font-size: 13px; font-weight: 600; fill: #666666; }
.name { font-size: 13px; font-weight: 600; fill: #191919; }
.line { font-size: 11.5px; fill: #666666; }
.main-line { font-size: 11.5px; fill: #191919; }
@media (prefers-color-scheme: dark) {
  .frame, .box, .base { stroke: #474747; }
  .base { fill: #262626; }
  .main { fill: rgba(51, 140, 237, .16); stroke: #338ced; }
  .edge { stroke: #5a5a5a; }
  .arrowhead { fill: #5a5a5a; }
  .group, .line { fill: #9c9c9c; }
  .name, .main-line { fill: #efefef; }
}
"""


@dataclass
class Box:
    x: int
    y: int
    w: int
    h: int
    name: str
    lines: tuple[str, ...] = ()
    kind: str = "box"

    def svg(self) -> str:
        cx = self.x + self.w // 2
        line = "main-line" if self.kind == "main" else "line"
        out = [
            f'<rect class="{self.kind}" x="{self.x}" y="{self.y}" width="{self.w}" height="{self.h}" rx="8"/>',
            f'<text class="name" x="{cx}" y="{self.y + 24}" text-anchor="middle">{self.name}</text>',
        ]
        out += [
            f'<text class="{line}" x="{cx}" y="{self.y + 44 + 16 * i}" text-anchor="middle">{s}</text>'
            for i, s in enumerate(self.lines)
        ]
        return "".join(out)


@dataclass
class Group:
    x: int
    y: int
    w: int
    h: int
    name: str

    def svg(self) -> str:
        return (
            f'<rect class="frame" x="{self.x}" y="{self.y}" width="{self.w}" height="{self.h}" rx="8"/>'
            f'<text class="group" x="{self.x + 16}" y="{self.y + 24}">{self.name}</text>'
        )


@dataclass
class Label:
    x: int
    y: int
    text: str
    anchor: str = "start"

    def svg(self) -> str:
        return f'<text class="line" x="{self.x}" y="{self.y}" text-anchor="{self.anchor}">{self.text}</text>'


@dataclass
class Diagram:
    slug: str
    label: str
    view: tuple[int, int, int, int]
    groups: list[Group]
    boxes: list[Box]
    edges: list[str]
    labels: list[Label]

    def body(self) -> str:
        marker = (
            f'<defs><marker id="{self.slug}-arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="6" '
            f'markerHeight="6" orient="auto-start-reverse"><path class="arrowhead" d="M0 0L10 5L0 10z"/></marker></defs>'
        )
        edges = "".join(
            f'<path class="edge" d="{d}" marker-end="url(#{self.slug}-arrow)"/>' for d in self.edges
        )
        parts = [marker, *(g.svg() for g in self.groups), edges, *(b.svg() for b in self.boxes)]
        return "".join(parts + [label.svg() for label in self.labels])

    def open_tag(self, **attrs: str) -> str:
        extra = "".join(f' {k}="{v}"' for k, v in attrs.items())
        x, y, w, h = self.view
        return f'<svg{extra} viewBox="{x} {y} {w} {h}" role="img" aria-label="{self.label}">'

    def standalone(self) -> str:
        _, _, w, h = self.view
        tag = self.open_tag(xmlns="http://www.w3.org/2000/svg", width=str(w), height=str(h))
        return f"{tag}<style>{STYLE}</style>{self.body()}</svg>\n"

    def inline(self) -> str:
        return self.open_tag(id=self.slug, **{"class": "arch"}) + self.body() + "</svg>"


PIPELINE = Diagram(
    slug="arch-pipeline",
    label="One HF job runs the load generator, the gateway and vLLM on one L4",
    view=(0, 40, 760, 424),
    groups=[
        Group(24, 56, 176, 332, "Dev machine"),
        Group(216, 56, 328, 368, "HF Job · one NVIDIA L4"),
        Group(560, 56, 176, 128, "Hugging Face Hub"),
    ],
    boxes=[
        Box(40, 96, 144, 72, "Submit", ("hfjobs.py", "clean tree only")),
        Box(40, 300, 144, 72, "Analyse", ("il-analyze compare", "findings, explainer")),
        Box(232, 96, 240, 72, "job_runner.py", ("starts vLLM, gateway and bench", "uploads after every run")),
        Box(232, 192, 240, 56, "il-bench", ("open-loop load, scrapes /metrics",)),
        Box(232, 272, 240, 56, "Kotlin gateway", ("admission, queue, quotas",), "main"),
        Box(232, 352, 240, 56, "vLLM 0.34 · Mistral-7B", ("KV cache: 44,544 tokens",)),
        Box(576, 96, 144, 72, "Private dataset", ("code at each commit", "one folder per run")),
    ],
    edges=[
        "M184 132H232",
        "M472 132H576",
        "M352 168V192",
        "M352 248V272",
        "M352 328V352",
        "M472 220H488V380H472",
        "M648 168V448H112V372",
    ],
    labels=[Label(496, 292, "direct"), Label(496, 306, "runs"), Label(380, 442, "fetch", "middle")],
)

GATEWAY = Diagram(
    slug="arch-gateway",
    label="Every request runs as a saga, and the rules reach vLLM only through ports",
    view=(0, 40, 760, 472),
    groups=[
        Group(24, 56, 184, 440, "Inbound adapters"),
        Group(224, 56, 304, 440, "Application · talks only to ports"),
        Group(560, 56, 176, 440, "Outbound adapters"),
    ],
    boxes=[
        Box(40, 104, 152, 72, "HttpApi", ("OpenAI-compatible", "/v1/chat/completions")),
        Box(40, 200, 152, 72, "KtorResponseSink", ("streams tokens back", "cancel on disconnect")),
        Box(
            240,
            104,
            272,
            72,
            "CompletionService",
            ("saga: charge quota, lease, generate,", "settle; undo in reverse on failure"),
            "main",
        ),
        Box(240, 200, 272, 72, "AdmissionController", ("lease if it fits, else queue", "refuse after 20 s")),
        Box(
            240,
            312,
            272,
            72,
            "PressureMonitor, CapacityTuner",
            ("polls vLLM metrics and", "adjusts the KV budget"),
        ),
        Box(
            240,
            408,
            272,
            72,
            "Domain: pure rules, no I/O",
            ("CapacityPolicy, AdmissionQueue,", "TokenQuota, AdaptiveBudget"),
            "base",
        ),
        Box(576, 104, 144, 56, "VllmEngine", ("HTTP + SSE to vLLM",)),
        Box(576, 176, 144, 56, "TokenCounter", ("HF tokenizer, CPU",)),
        Box(576, 248, 144, 56, "Micrometer", ("Prometheus /metrics",)),
        Box(576, 320, 144, 56, "VllmTelemetry", ("reads vLLM /metrics",)),
    ],
    edges=[
        "M192 140H240",
        "M240 164H216V236H192",
        "M376 176V200",
        "M376 312V272",
        "M512 132H576",
        "M512 152H548V204H576",
        "M512 168H536V276H576",
        "M512 348H576",
    ],
    labels=[Label(384, 192, "lease"), Label(384, 296, "budget")],
)


def embed(page: str, d: Diagram) -> str:
    svg = d.inline()
    page, n = re.subn(rf'<svg id="{d.slug}".*?</svg>', lambda _: svg, page, flags=re.DOTALL)
    if n != 1:
        raise SystemExit(f"{d.slug} not found in the page")
    return page


def main() -> None:
    IMG.mkdir(exist_ok=True)
    page = PAGE.read_text()
    for d in (PIPELINE, GATEWAY):
        (IMG / f"{d.slug.removeprefix('arch-')}.svg").write_text(d.standalone())
        page = embed(page, d)
    PAGE.write_text(page)
    print(f"wrote {IMG.relative_to(ROOT)}/pipeline.svg, gateway.svg and updated {PAGE.relative_to(ROOT)}")


if __name__ == "__main__":
    main()

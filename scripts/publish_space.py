import argparse
import tempfile
from pathlib import Path

from huggingface_hub import HfApi

ROOT = Path(__file__).resolve().parents[1]
PAGE = ROOT / "docs/explainer/index.html"
README = """---
title: LLM overload
emoji: 📉
colorFrom: blue
colorTo: gray
sdk: static
pinned: false
---

What happens when you push an LLM server past its limit: overload, queueing and admission control
on vLLM, measured on one L4.
"""


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--space", default="llm-overload")
    a = ap.parse_args()
    api = HfApi()
    repo = f"{api.whoami()['name']}/{a.space}"
    api.create_repo(repo, repo_type="space", space_sdk="static", private=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as d:
        (Path(d) / "README.md").write_text(README)
        (Path(d) / "index.html").write_text(PAGE.read_text())
        api.upload_folder(folder_path=d, repo_id=repo, repo_type="space", commit_message="Update page")
    print(f"https://huggingface.co/spaces/{repo}")


if __name__ == "__main__":
    main()

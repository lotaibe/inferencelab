from __future__ import annotations

import functools
import os
import re
from typing import Protocol

MODEL_ID = "mistralai/Mistral-7B-Instruct-v0.3"
MODEL_REVISION = "c170c708c41dac9275d15a8fff4eca08d52bab71"

_WORD_RE = re.compile(r"\w+|[^\w\s]")


class Tokenizer(Protocol):
    name: str

    def encode(self, text: str) -> list[int]: ...

    def decode(self, ids: list[int]) -> str: ...

    def count(self, text: str) -> int: ...


class WordTokenizer:
    name = "word-heuristic"

    def __init__(self) -> None:
        self._vocab: dict[str, int] = {}
        self._inv: list[str] = []

    def encode(self, text: str) -> list[int]:
        ids = []
        for w in _WORD_RE.findall(text):
            if w not in self._vocab:
                self._vocab[w] = len(self._inv)
                self._inv.append(w)
            ids.append(self._vocab[w])
        return ids

    def decode(self, ids: list[int]) -> str:
        return " ".join(self._inv[i] for i in ids)

    def count(self, text: str) -> int:
        return len(_WORD_RE.findall(text))


class HFTokenizer:
    def __init__(self, model_id: str = MODEL_ID, revision: str = MODEL_REVISION) -> None:
        from huggingface_hub import hf_hub_download
        from tokenizers import Tokenizer as _Tok

        path = os.environ.get("IL_TOKENIZER_PATH") or hf_hub_download(
            model_id, "tokenizer.json", revision=revision
        )
        self._tok = _Tok.from_file(path)
        self.name = f"{model_id}@{revision[:8]}"

    def encode(self, text: str) -> list[int]:
        return self._tok.encode(text, add_special_tokens=False).ids

    def decode(self, ids: list[int]) -> str:
        return self._tok.decode(ids)

    def count(self, text: str) -> int:
        return len(self.encode(text))


@functools.lru_cache(maxsize=4)
def get_tokenizer(kind: str | None = None) -> Tokenizer:
    kind = kind or os.environ.get("IL_TOKENIZER", "hf")
    if kind == "word":
        return WordTokenizer()
    if kind == "hf":
        return HFTokenizer()
    raise ValueError(f"unknown tokenizer kind {kind!r}")

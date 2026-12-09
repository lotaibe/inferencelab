from __future__ import annotations

import asyncio
import gzip
import json
import time

import httpx


class Scraper:
    def __init__(self, targets: dict[str, str], path: str, interval_s: float = 1.0) -> None:
        self.targets = targets
        self.path = path
        self.interval_s = interval_s
        self._task: asyncio.Task | None = None
        self.failures: dict[str, int] = {k: 0 for k in targets}
        self.samples = 0

    async def _run(self) -> None:
        async with httpx.AsyncClient(timeout=self.interval_s * 2) as client:
            with gzip.open(self.path, "at") as f:
                while True:
                    t = time.time()
                    results = await asyncio.gather(
                        *(self._one(client, n, u) for n, u in self.targets.items())
                    )
                    for name, text in results:
                        if text is not None:
                            f.write(json.dumps({"t": t, "target": name, "text": text}) + "\n")
                            self.samples += 1
                    await asyncio.sleep(max(0.0, self.interval_s - (time.time() - t)))

    async def _one(self, client: httpx.AsyncClient, name: str, url: str):
        try:
            r = await client.get(url)
            if r.status_code == 200:
                return name, r.text
        except httpx.HTTPError:
            pass
        self.failures[name] += 1
        return name, None

    def start(self) -> None:
        if self.targets:
            self._task = asyncio.create_task(self._run(), name="scraper")

    async def stop(self) -> None:
        if self._task:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass


def read_scrapes(path: str):
    with gzip.open(path, "rt") as f:
        for line in f:
            yield json.loads(line)

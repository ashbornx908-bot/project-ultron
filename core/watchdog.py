"""Watchdog recovery loop (1s -> 2s -> 4s ... cap 60s) & lightweight scheduler."""

from __future__ import annotations

import asyncio
import time
from dataclasses import dataclass, field
from typing import Any, Awaitable, Callable

from core.safety import KillSwitch


class SupervisedDaemon:
    """Wraps an async daemon coroutine in an exponential-backoff restart loop."""

    def __init__(
        self,
        name: str,
        coro_factory: Callable[[], Awaitable[None]],
        kill_switch: KillSwitch | None = None,
        initial_backoff: float = 1.0,
        max_backoff: float = 60.0,
        max_restarts: int | None = None,
    ) -> None:
        self.name = name
        self.coro_factory = coro_factory
        self.kill_switch = kill_switch
        self.initial_backoff = initial_backoff
        self.max_backoff = max_backoff
        self.max_restarts = max_restarts
        self.restarts = 0
        self.last_error: str = ""
        self._stop = asyncio.Event()

    def stop(self) -> None:
        self._stop.set()

    async def run(self) -> None:
        backoff = self.initial_backoff
        while not self._stop.is_set():
            if self.kill_switch and self.kill_switch.is_engaged:
                break
            try:
                await self.coro_factory()
                return
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                self.restarts += 1
                self.last_error = str(exc)
                if self.max_restarts is not None and self.restarts > self.max_restarts:
                    break
                try:
                    await asyncio.wait_for(self._stop.wait(), timeout=backoff)
                except asyncio.TimeoutError:
                    pass
                backoff = min(backoff * 2.0, self.max_backoff)


@dataclass
class ScheduledJob:
    name: str
    interval_seconds: float
    fn: Callable[[], Awaitable[Any]]
    next_run: float = field(default_factory=time.time)
    runs: int = 0
    last_error: str = ""


class LightweightScheduler:
    """Minimal asyncio cron/interval scheduler for briefings, checks, and nightly vacuum."""

    def __init__(self, kill_switch: KillSwitch | None = None) -> None:
        self.kill_switch = kill_switch
        self.jobs: dict[str, ScheduledJob] = {}
        self._running = False

    def add_interval_job(
        self,
        name: str,
        interval_seconds: float,
        fn: Callable[[], Awaitable[Any]],
        run_immediately: bool = False,
    ) -> None:
        next_run = time.time() if run_immediately else time.time() + interval_seconds
        self.jobs[name] = ScheduledJob(name=name, interval_seconds=interval_seconds, fn=fn, next_run=next_run)

    def remove_job(self, name: str) -> None:
        self.jobs.pop(name, None)

    async def tick(self) -> int:
        if self.kill_switch and self.kill_switch.is_engaged:
            return 0
        now = time.time()
        executed = 0
        for job in list(self.jobs.values()):
            if now >= job.next_run:
                job.next_run = now + job.interval_seconds
                try:
                    await job.fn()
                    job.runs += 1
                except Exception as exc:
                    job.last_error = str(exc)
                executed += 1
        return executed

    async def run_forever(self, poll_seconds: float = 1.0) -> None:
        self._running = True
        while self._running:
            if self.kill_switch and self.kill_switch.is_engaged:
                break
            await self.tick()
            await asyncio.sleep(poll_seconds)

    def stop(self) -> None:
        self._running = False

    def list_jobs(self) -> list[dict[str, Any]]:
        return [
            {
                "name": j.name,
                "interval_seconds": j.interval_seconds,
                "runs": j.runs,
                "next_run": j.next_run,
                "last_error": j.last_error,
            }
            for j in self.jobs.values()
        ]

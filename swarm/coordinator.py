"""PRIME Swarm Coordinator with parallel dispatch, per-worker timeouts, and Semaphore cap (Phase 6)."""

from __future__ import annotations

import asyncio
import time
from typing import Any

from swarm.workers import WorkerFn


async def dispatch_swarm(
    workers: dict[str, WorkerFn],
    tasks: list[dict[str, Any]],
    timeout: float = 30.0,
    max_concurrency: int = 4,
) -> dict[str, dict[str, Any]]:
    """Run specialist workers concurrently with fault isolation and bounded concurrency."""
    sem = asyncio.Semaphore(max(1, max_concurrency))

    async def run_one(t: dict[str, Any]) -> tuple[str, dict[str, Any]]:
        tid = str(t["id"])
        worker_name = str(t["worker"])
        t0 = time.perf_counter()
        if worker_name not in workers:
            return tid, {"ok": False, "worker": worker_name, "error": f"Unknown worker: {worker_name}"}
        async with sem:
            try:
                res = await asyncio.wait_for(workers[worker_name](t.get("payload", {})), timeout=timeout)
                ms = round((time.perf_counter() - t0) * 1000.0, 2)
                return tid, {"ok": True, "worker": worker_name, "latency_ms": ms, "data": res}
            except asyncio.TimeoutError:
                return tid, {"ok": False, "worker": worker_name, "error": f"Timed out after {timeout}s"}
            except Exception as exc:
                return tid, {"ok": False, "worker": worker_name, "error": str(exc)}

    results = await asyncio.gather(*(run_one(t) for t in tasks))
    return dict(results)


class SwarmCoordinator:
    """PRIME coordinator delegating user goals across parallel SENTRY workers."""

    def __init__(
        self,
        workers: dict[str, WorkerFn],
        timeout_seconds: float = 30.0,
        max_concurrency: int = 4,
    ) -> None:
        self.workers = workers
        self.timeout_seconds = timeout_seconds
        self.max_concurrency = max_concurrency

    async def run_goal(self, goal: str, command_to_check: str = "") -> dict[str, Any]:
        tasks = [
            {"id": "research", "worker": "SENTRY-RESEARCH", "payload": {"query": goal}},
            {"id": "code", "worker": "SENTRY-CODE", "payload": {"task": goal}},
            {"id": "sec", "worker": "SENTRY-SEC", "payload": {"text": goal, "command": command_to_check}},
            {"id": "watch", "worker": "SENTRY-WATCH", "payload": {}},
        ]
        t0 = time.perf_counter()
        results = await dispatch_swarm(
            self.workers,
            tasks,
            timeout=self.timeout_seconds,
            max_concurrency=self.max_concurrency,
        )
        return {
            "coordinator": "PRIME",
            "goal": goal,
            "total_latency_ms": round((time.perf_counter() - t0) * 1000.0, 2),
            "workers_succeeded": sum(1 for v in results.values() if v.get("ok")),
            "workers_total": len(results),
            "results": results,
        }

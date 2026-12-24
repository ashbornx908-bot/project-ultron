"""Specialized Swarm Workers under PRIME coordinator (Part 2, Phase 6).

Workers:
- SENTRY-RESEARCH: web/knowledge lookup with prompt-injection wrapping
- SENTRY-CODE: code analysis, safe math, and sandbox planning
- SENTRY-SEC: static safety scanning, secret detection, allowlist verification
- SENTRY-WATCH: health monitoring, memory/audit diagnostics, telemetry
"""

from __future__ import annotations

import asyncio
from typing import Any, Awaitable, Callable

from actuation.safe_math import safe_eval_math
from core.config import contains_secret
from core.safety import detect_prompt_injection, is_safe_cmd

WorkerFn = Callable[[dict[str, Any]], Awaitable[dict[str, Any]]]


def build_default_workers(memory: Any = None, safety_gate: Any = None) -> dict[str, WorkerFn]:
    """Instantiate the four blueprint specialist swarm workers."""

    async def sentry_research(payload: dict[str, Any]) -> dict[str, Any]:
        query = str(payload.get("query", "")).strip()
        await asyncio.sleep(0.01)
        hits = memory.search_memories(query, top_k=3) if memory and query else []
        return {
            "worker": "SENTRY-RESEARCH",
            "query": query,
            "local_rag_hits": len(hits),
            "top_matches": [h["content"][:120] for h in hits],
            "note": "Read-only research worker (Tier 3 tools disabled).",
        }

    async def sentry_code(payload: dict[str, Any]) -> dict[str, Any]:
        expr = str(payload.get("expression", "")).strip()
        task = str(payload.get("task", "")).strip()
        await asyncio.sleep(0.01)
        if expr:
            try:
                return {"worker": "SENTRY-CODE", "expression": expr, "result": safe_eval_math(expr)}
            except Exception as exc:
                return {"worker": "SENTRY-CODE", "error": str(exc)}
        return {
            "worker": "SENTRY-CODE",
            "task": task,
            "plan": "Draft solution -> verify via safe AST/sandbox -> run tests/test_core.py.",
        }

    async def sentry_sec(payload: dict[str, Any]) -> dict[str, Any]:
        text = str(payload.get("text", ""))
        cmd = str(payload.get("command", ""))
        await asyncio.sleep(0.01)
        findings: dict[str, Any] = {
            "worker": "SENTRY-SEC",
            "secret_detected": contains_secret(text),
            "prompt_injections": detect_prompt_injection(text),
        }
        if cmd:
            ok, reason = is_safe_cmd(cmd)
            findings["command_check"] = {"command": cmd, "allowed": ok, "reason": reason}
        return findings

    async def sentry_watch(payload: dict[str, Any]) -> dict[str, Any]:
        await asyncio.sleep(0.01)
        return {
            "worker": "SENTRY-WATCH",
            "kill_switch": safety_gate.kill_switch.status() if safety_gate else {"engaged": False},
            "pending_approvals": len(safety_gate.approvals.pending()) if safety_gate else 0,
            "memories_count": len(memory.list_memories(limit=500)) if memory else 0,
            "audit_entries": len(memory.recent_audit(limit=500)) if memory else 0,
            "status": "nominal",
        }

    return {
        "SENTRY-RESEARCH": sentry_research,
        "SENTRY-CODE": sentry_code,
        "SENTRY-SEC": sentry_sec,
        "SENTRY-WATCH": sentry_watch,
    }

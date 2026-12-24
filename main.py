"""Project Ultron — Unified Orchestrator & CLI Entry Point (Phases 0-10).

Commands:
  python main.py --healthcheck         Verify config, EventBus, SafetyGate, Memory, Tools
  python main.py --chat                Interactive terminal REPL with Ultron
  python main.py --serve               Launch Red Reactor Orb HUD & API server
  python main.py --swarm "goal"        Run parallel PRIME + SENTRY swarm check
  python main.py --decompose "goal"    Decompose goal into Task DAG JSON
  python main.py --backup              Create AES-256-GCM encrypted backup of DB & config/
  python main.py --restore <file.ubk>  Restore encrypted backup into memory/restored/
  python main.py --export-memory       Dump facts & memories as JSON
"""

from __future__ import annotations

import argparse
import asyncio
import json
import sys
import time
from pathlib import Path
from typing import Any

from actuation.android_bridge import RoboticsBridge
from actuation.tools import ToolRegistry
from actuation.voice_out import VoiceOutput
from core.config import (
    BASE_DIR,
    is_serverless,
    load_persona,
    load_settings,
    redact_secrets,
    resolve_path,
    resolve_runtime_path,
)
from core.event_bus import EventBus
from core.planner import ReActPlanner, decompose_goal
from core.router import QueryRouter
from core.safety import SafetyGate, is_safe_cmd
from core.watchdog import LightweightScheduler
from memory.backup import create_encrypted_backup, restore_encrypted_backup
from memory.long_term import MemoryStore
from memory.short_term import ShortTermMemory
from perception.audio_in import AudioInputPipeline
from swarm.coordinator import SwarmCoordinator
from swarm.workers import build_default_workers


class UltronSystem:
    """Wires together all 15 Blueprint subsystems behind one deterministic controller."""

    def __init__(self, db_path: str | Path | None = None, config_path: Path | None = None) -> None:
        self.settings = load_settings(config_path)
        self.persona = load_persona()
        self.bus = EventBus()
        self.safety_gate = SafetyGate(self.settings)

        mem_cfg = self.settings.get("memory", {})
        resolved_db = Path(db_path) if db_path else resolve_runtime_path(mem_cfg.get("db_path", "memory/ultron.db"))
        self.memory = MemoryStore(resolved_db)
        self.short_term = ShortTermMemory(max_turns=int(mem_cfg.get("short_term_max_turns", 18)))

        self.router = QueryRouter(self.settings)
        plan_cfg = self.settings.get("planner", {})
        self.planner = ReActPlanner(
            safety_gate=self.safety_gate,
            max_steps=int(plan_cfg.get("max_steps", 6)),
            enable_critic=bool(plan_cfg.get("enable_critic_pass", True)),
            json_retry=bool(plan_cfg.get("json_retry_on_error", True)),
        )

        self.tools = ToolRegistry(self.safety_gate, self.memory, self.settings)
        self.audio_in = AudioInputPipeline(self.settings)
        self.voice_out = VoiceOutput(self.settings)
        self.robotics = RoboticsBridge(self.settings)

        # Register safe E-stop hooks (interrupt voice + neutral servo position)
        self.safety_gate.kill_switch.register_reset_hook(self.voice_out.interrupt)
        self.safety_gate.kill_switch.register_reset_hook(self.robotics.reset_safe_neutral)

        swarm_cfg = self.settings.get("swarm", {})
        self.workers = build_default_workers(memory=self.memory, safety_gate=self.safety_gate)
        self.swarm = SwarmCoordinator(
            self.workers,
            timeout_seconds=float(swarm_cfg.get("worker_timeout_seconds", 30.0)),
            max_concurrency=int(self.settings.get("app", {}).get("max_concurrency", 4)),
        )
        self.scheduler = LightweightScheduler(self.safety_gate.kill_switch)
        self.state: str = "idle"

    async def set_state(self, state: str, detail: str = "") -> None:
        self.state = state
        await self.bus.emit("state.change", {"state": state, "detail": detail}, source="core")

    async def stop_all(self, reason: str = "Operator STOP_ALL") -> dict[str, Any]:
        result = self.safety_gate.kill_switch.trigger(reason)
        self.memory.log_audit("operator", "STOP_ALL", reason, "operator", "engaged")
        await self.set_state("alert", reason)
        return result

    async def reset_kill_switch(self) -> dict[str, Any]:
        self.safety_gate.kill_switch.reset()
        await self.set_state("idle", "Kill-switch cleared")
        return {"status": "ok", "kill_switch": self.safety_gate.kill_switch.status()}

    async def handle_message(self, text: str) -> dict[str, Any]:
        """Process operator input: slash commands, STOP_ALL, local rules, or ReAct loop."""
        raw = (text or "").strip()
        if not raw:
            return {"reply": "Standing by, Boss.", "mode": "idle", "state": self.state}

        if raw.upper() == "STOP_ALL":
            res = await self.stop_all("Chat command STOP_ALL")
            return {"reply": f"STOP_ALL engaged. Cancelled tasks: {res['cancelled_tasks']}, hooks: {res['reset_hooks_run']}.", "mode": "kill_switch", "details": res, "state": self.state}

        if raw == "/reset":
            await self.reset_kill_switch()
            return {"reply": "Kill-switch cleared. All systems nominal, Boss.", "mode": "command", "state": self.state}

        if raw == "/health":
            hc = await self.healthcheck()
            return {"reply": json.dumps(hc, indent=2), "mode": "command", "details": hc, "state": self.state}

        if raw.startswith("/remember "):
            body = raw[len("/remember ") :].strip()
            try:
                if "=" in body:
                    k, v = body.split("=", 1)
                    self.memory.remember_fact(k.strip(), "is", v.strip())
                    mid = self.memory.add_memory(f"{k.strip()} is {v.strip()}", category="fact", importance=0.8)
                    return {"reply": f"Remembered fact '{k.strip()}' (memory #{mid}).", "mode": "memory", "state": self.state}
                mid = self.memory.add_memory(body, category="note", importance=0.6)
                return {"reply": f"Stored memory #{mid}.", "mode": "memory", "state": self.state}
            except ValueError as exc:
                return {"reply": f"Blocked: {exc}", "mode": "safety", "state": self.state}

        if raw.startswith("/recall "):
            query = raw[len("/recall ") :].strip()
            fact = self.memory.recall_fact(query, "is")
            hits = self.memory.search_memories(query, top_k=5)
            return {
                "reply": f"Fact: {fact or 'none'}\nMatches: " + json.dumps([{"id": h["id"], "content": h["content"], "score": h["score"]} for h in hits], indent=2),
                "mode": "memory",
                "details": {"fact": fact, "memories": hits},
                "state": self.state,
            }

        if raw.startswith("/forget "):
            target = raw[len("/forget ") :].strip()
            if target.isdigit():
                ok = self.memory.forget_memory(int(target))
                return {"reply": f"Memory #{target} {'deleted' if ok else 'not found'}.", "mode": "memory", "state": self.state}
            count = self.memory.forget_fact(target)
            return {"reply": f"Removed {count} fact(s) for '{target}'.", "mode": "memory", "state": self.state}

        if raw.startswith("/correct "):
            body = raw[len("/correct ") :].strip()
            if "=" not in body:
                return {"reply": "Usage: /correct <id_or_subject> = <new value>", "mode": "command", "state": self.state}
            key, val = body.split("=", 1)
            key, val = key.strip(), val.strip()
            try:
                if key.isdigit():
                    ok = self.memory.correct_memory(int(key), val)
                    return {"reply": f"Memory #{key} {'updated' if ok else 'not found'}.", "mode": "memory", "state": self.state}
                self.memory.remember_fact(key, "is", val)
                return {"reply": f"Fact '{key}' updated.", "mode": "memory", "state": self.state}
            except ValueError as exc:
                return {"reply": f"Blocked: {exc}", "mode": "safety", "state": self.state}

        if raw == "/export_memory":
            data = self.memory.export_memory()
            return {"reply": json.dumps(data, indent=2), "mode": "memory", "details": data, "state": self.state}

        if raw.startswith("/swarm "):
            goal = raw[len("/swarm ") :].strip()
            await self.set_state("thinking", f"Swarm: {goal[:40]}")
            res = await self.swarm.run_goal(goal)
            await self.set_state("idle")
            return {"reply": json.dumps(res, indent=2), "mode": "swarm", "details": res, "state": self.state}

        if raw == "/approvals":
            pending = self.safety_gate.approvals.pending()
            return {"reply": json.dumps(pending, indent=2) if pending else "No pending approvals.", "mode": "safety", "details": pending, "state": self.state}

        if raw.startswith("/approve ") or raw.startswith("/deny "):
            approved = raw.startswith("/approve ")
            req_id = raw.split(" ", 1)[1].strip()
            req = self.safety_gate.approvals.resolve(req_id, approved=approved, actor="operator")
            if not req:
                return {"reply": f"Approval request '{req_id}' not found or already resolved.", "mode": "safety", "state": self.state}
            self.memory.log_audit("operator", req.tool_name, req.args_summary, "operator", req.status)
            return {"reply": f"Request {req_id} marked '{req.status}'.", "mode": "safety", "details": req.to_dict(), "state": self.state}

        if self.safety_gate.kill_switch.is_engaged:
            return {"reply": "STOP_ALL is active. Type /reset to clear before running new queries.", "mode": "kill_switch", "state": "alert"}

        # Regular message: Route -> Retrieve RAG context -> ReAct loop
        await self.set_state("thinking", raw[:60])
        self.short_term.add("user", raw)

        route = self.router.route(raw)
        if route.local_reply is not None:
            self.short_term.add("assistant", route.local_reply)
            await self.set_state("idle")
            return {
                "reply": route.local_reply,
                "mode": "local",
                "route": {"tier": route.tier, "model": route.model, "cached": route.cached},
                "state": self.state,
            }

        rag_hits = self.memory.search_memories(raw, top_k=int(self.settings.get("memory", {}).get("rag_top_k", 5)))
        rag_block = "\n".join(f"- [{h['category']}] {h['content']}" for h in rag_hits if h["score"] > 0.1)
        context = self.short_term.format_context(limit=10)
        if rag_block:
            context = f"[Long-Term RAG]\n{rag_block}\n\n{context}"

        llm = self.router.get_adapter(route.model)
        plan = await self.planner.run(
            user_goal=raw,
            llm=llm,
            system_prompt=self.persona,
            tool_executor=self.tools.execute,
            tool_manifests=self.tools.manifests(),
            context=context,
            agent_id="PRIME",
        )

        # Estimate tokens into daily budget tracker (SEC-04)
        self.router.record_tokens(max(1, (len(raw) + len(plan.answer)) // 4))

        reply_clean = redact_secrets(plan.answer)
        self.short_term.add("assistant", reply_clean)
        await self.set_state("speaking", reply_clean[:60])
        await self.set_state("idle")

        return {
            "reply": reply_clean,
            "mode": "react",
            "route": {"tier": route.tier, "model": route.model, "reason": route.reason, "cached": route.cached},
            "plan": plan.to_dict(),
            "budget": self.router.budget_status(),
            "state": self.state,
        }

    async def healthcheck(self) -> dict[str, Any]:
        received: list[str] = []

        async def _probe(ev):
            received.append(ev.payload.get("msg", ""))

        self.bus.subscribe("_health", _probe)
        latency_ms = await self.bus.emit("_health", {"msg": "ping"}, source="healthcheck")
        self.bus.unsubscribe("_health", _probe)

        safe_ok, _ = is_safe_cmd("termux-battery-status")
        blocked_ok, _ = is_safe_cmd("rm -rf /")
        checks = {
            "event_bus_roundtrip": received == ["ping"],
            "event_bus_under_5ms": latency_ms < 5.0,
            "safety_allows_battery": safe_ok is True,
            "safety_blocks_rm_rf": blocked_ok is False,
            "sqlite_memory_ready": self.memory.path.exists(),
            "plugins_registered": len(self.tools.manifests()) >= 5,
            "swarm_workers_ready": len(self.workers) >= 4,
            "kill_switch_clear": not self.safety_gate.kill_switch.is_engaged,
        }
        return {
            "ok": all(checks.values()),
            "timestamp": time.time(),
            "event_bus_latency_ms": round(latency_ms, 3),
            "checks": checks,
            "plugin_count": len(self.tools.manifests()),
            "audio_backend": self.audio_in.available_backend(),
            "serverless": is_serverless(),
            "llm_budget": self.router.budget_status(),
            "kill_switch": self.safety_gate.kill_switch.status(),
        }

    def close(self) -> None:
        self.memory.close()


async def _run_chat(sys_obj: UltronSystem) -> None:
    print("=========================================")
    print("  PROJECT ULTRON // INTERACTIVE CONSOLE  ")
    print("  Type 'help' for commands, 'STOP_ALL'   ")
    print("  for kill-switch, '/exit' to quit.      ")
    print("=========================================")
    while True:
        try:
            user = await asyncio.to_thread(input, "\nYou > ")
        except (EOFError, KeyboardInterrupt):
            print("\nExiting Ultron.")
            break
        if user.strip().lower() in ("/exit", "/quit", "exit", "quit"):
            print("Ultron > Standing down, Boss.")
            break
        res = await sys_obj.handle_message(user)
        print(f"Ultron > {res['reply']}")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Project Ultron AI System (2026 Blueprint 0-100%)")
    parser.add_argument("--healthcheck", action="store_true", help="Run subsystem health checks")
    parser.add_argument("--chat", action="store_true", help="Launch interactive terminal REPL")
    parser.add_argument("--serve", action="store_true", help="Start Red Reactor Orb HUD + API server")
    parser.add_argument("--host", default=None, help="Bind host for --serve (default 127.0.0.1)")
    parser.add_argument("--port", type=int, default=None, help="Bind port for --serve (default 8765)")
    parser.add_argument("--swarm", type=str, default=None, help="Run parallel PRIME swarm on goal")
    parser.add_argument("--decompose", type=str, default=None, help="Decompose goal into JSON Task DAG")
    parser.add_argument("--backup", action="store_true", help="Create encrypted AES-256-GCM backup")
    parser.add_argument("--restore", type=str, default=None, help="Restore encrypted .ubk backup file")
    parser.add_argument("--export-memory", action="store_true", help="Export facts & memories JSON")
    args = parser.parse_args(argv)

    ultron = UltronSystem()
    try:
        if args.healthcheck:
            res = asyncio.run(ultron.healthcheck())
            print(json.dumps(res, indent=2))
            return 0 if res["ok"] else 1

        if args.decompose:
            dag = decompose_goal(args.decompose)
            print(json.dumps(dag, indent=2))
            return 0

        if args.swarm:
            res = asyncio.run(ultron.swarm.run_goal(args.swarm))
            print(json.dumps(res, indent=2))
            return 0

        if args.export_memory:
            print(json.dumps(ultron.memory.export_memory(), indent=2))
            return 0

        if args.backup:
            bdir = resolve_path(ultron.settings.get("memory", {}).get("backup_dir", "memory/backups"))
            manifest = create_encrypted_backup(ultron.memory.path, BASE_DIR / "config", bdir)
            print(json.dumps(manifest, indent=2))
            return 0

        if args.restore:
            out_dir = resolve_path("memory/restored")
            res = restore_encrypted_backup(Path(args.restore), out_dir)
            print(json.dumps(res, indent=2))
            return 0

        if args.serve:
            import uvicorn  # type: ignore

            from server import create_app

            scfg = ultron.settings.get("server", {})
            host = args.host or scfg.get("host", "127.0.0.1")
            port = args.port or int(scfg.get("port", 8765))
            app = create_app(ultron)
            uvicorn.run(app, host=host, port=port)
            return 0

        # Default or --chat
        asyncio.run(_run_chat(ultron))
        return 0
    finally:
        ultron.close()


if __name__ == "__main__":
    raise SystemExit(main())

"""Standardized JSON Plugin Manifest Registry & Built-in Tools (Appendix F, Part 1 & 4).

Every tool registers a JSON manifest with:
  name, version, description, risk_tier, requires_approval, timeout_seconds, parameters
All invocations pass through SafetyGate and write append-only records to audit_log.
"""

from __future__ import annotations

import asyncio
import html
import os
import platform
import re
import subprocess
import sys
import urllib.parse
import urllib.request
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Awaitable, Callable

from actuation.android_bridge import AndroidBridge, SmartHomeBridge
from actuation.safe_math import safe_eval_math
from core.config import redact_secrets, resolve_runtime_path
from core.safety import SafetyGate, hash_args, sanitize_workspace_path, wrap_untrusted_data
from memory.long_term import MemoryStore
from perception.vision_in import extract_ocr_text, resize_image_max_width

ToolFn = Callable[[dict[str, Any]], Awaitable[dict[str, Any]]]


@dataclass
class PluginTool:
    manifest: dict[str, Any]
    fn: ToolFn


def strip_html(raw_html: str) -> str:
    text = re.sub(r"<(script|style)[^>]*>.*?</\1>", " ", raw_html, flags=re.S | re.I)
    text = re.sub(r"<[^>]+>", " ", text)
    text = html.unescape(text)
    return re.sub(r"\s+", " ", text).strip()


class ToolRegistry:
    """Plugin manager enforcing manifests, risk tiers, timeouts, and immutable audit logs."""

    def __init__(
        self,
        safety_gate: SafetyGate,
        memory: MemoryStore,
        settings: dict[str, Any] | None = None,
    ) -> None:
        self.safety_gate = safety_gate
        self.memory = memory
        self.settings = settings or {}
        self.workspace_dir = resolve_runtime_path(
            self.settings.get("safety", {}).get("workspace_dir", "workspace")
        )
        self.workspace_dir.mkdir(parents=True, exist_ok=True)
        self.sandbox_timeout = float(self.settings.get("safety", {}).get("sandbox_timeout_seconds", 10))
        self.android = AndroidBridge(safety_gate)
        self.smart_home = SmartHomeBridge()
        self._plugins: dict[str, PluginTool] = {}
        self._register_builtins()

    def register(self, manifest: dict[str, Any], fn: ToolFn) -> None:
        required = ("name", "version", "description", "risk_tier", "requires_approval", "timeout_seconds", "parameters")
        for key in required:
            if key not in manifest:
                raise ValueError(f"Plugin manifest missing required field '{key}'.")
        plugin_cfg = self.settings.get("plugins", {}).get(manifest["name"], {})
        if isinstance(plugin_cfg, dict) and plugin_cfg.get("enabled") is False:
            return
        self._plugins[manifest["name"]] = PluginTool(manifest=manifest, fn=fn)

    def manifests(self) -> list[dict[str, Any]]:
        return [p.manifest for p in self._plugins.values()]

    async def execute(
        self,
        name: str,
        args: dict[str, Any],
        agent_id: str = "PRIME",
        approval_id: str | None = None,
    ) -> dict[str, Any]:
        plugin = self._plugins.get(name)
        if not plugin:
            self.memory.log_audit(agent_id, name, hash_args(args), "policy", "unknown_tool")
            return {"ok": False, "error": f"Unknown or disabled tool: {name}"}

        tier = plugin.manifest["risk_tier"]
        decision, reason, approval_req = self.safety_gate.check_tool(
            tool_name=name,
            risk_tier=tier,
            args=args,
            agent_id=agent_id,
            approval_id=approval_id,
        )

        if decision == "deny":
            self.memory.log_audit(agent_id, name, hash_args(args), "SafetyGate", "denied")
            return {"ok": False, "denied": True, "error": reason}

        if decision == "require_approval":
            self.memory.log_audit(agent_id, name, hash_args(args), "awaiting_human", "pending_approval")
            return {
                "ok": False,
                "requires_approval": True,
                "message": reason,
                "approval_request": approval_req.to_dict() if approval_req else None,
            }

        timeout = float(plugin.manifest.get("timeout_seconds", 15))
        approved_by = (
            approval_req.resolved_by
            if approval_req and approval_req.resolved_by
            else ("auto-tier1" if tier == "low" else "scoped-tier2")
        )
        try:
            res = await asyncio.wait_for(plugin.fn(args), timeout=timeout)
            self.memory.log_audit(agent_id, name, hash_args(args), approved_by, "ok")
            return res
        except asyncio.TimeoutError:
            self.memory.log_audit(agent_id, name, hash_args(args), approved_by, "timeout")
            return {"ok": False, "error": f"Tool '{name}' timed out after {timeout}s."}
        except Exception as exc:
            self.memory.log_audit(agent_id, name, hash_args(args), approved_by, "error")
            return {"ok": False, "error": redact_secrets(str(exc))}

    def _register_builtins(self) -> None:
        # 1. Safe AST Math (Tier 1)
        async def _safe_math(args: dict[str, Any]) -> dict[str, Any]:
            expr = str(args.get("expression") or args.get("input") or "")
            return {"ok": True, "expression": expr, "result": safe_eval_math(expr)}

        self.register(
            {
                "name": "safe_math",
                "version": "1.0.0",
                "description": "Safely evaluate arithmetic expressions using AST (no eval()).",
                "risk_tier": "low",
                "requires_approval": False,
                "timeout_seconds": 5,
                "parameters": {"expression": {"type": "string", "required": True}},
            },
            _safe_math,
        )

        # 2. Web Search with 2-source cross-check & <external_data> wrapping (Tier 1, Appendix F)
        async def _web_search(args: dict[str, Any]) -> dict[str, Any]:
            query = str(args.get("query") or args.get("input") or "").strip()
            max_results = int(args.get("max_results", 5))
            if not query:
                return {"ok": False, "error": "Query cannot be empty."}

            def _fetch_ddg() -> list[dict[str, str]]:
                encoded = urllib.parse.quote_plus(query)
                url = f"https://api.duckduckgo.com/?q={encoded}&format=json&no_html=1&skip_disambig=1"
                req = urllib.request.Request(url, headers={"User-Agent": "ProjectUltron/1.0"})
                with urllib.request.urlopen(req, timeout=8.0) as r:
                    import json

                    data = json.loads(r.read().decode("utf-8"))
                items: list[dict[str, str]] = []
                if data.get("AbstractText"):
                    items.append(
                        {
                            "source": data.get("AbstractSource", "DuckDuckGo"),
                            "url": data.get("AbstractURL", ""),
                            "snippet": strip_html(data["AbstractText"]),
                        }
                    )
                for topic in data.get("RelatedTopics", [])[:max_results]:
                    if isinstance(topic, dict) and topic.get("Text"):
                        items.append(
                            {
                                "source": "DuckDuckGo-Related",
                                "url": topic.get("FirstURL", ""),
                                "snippet": strip_html(topic["Text"]),
                            }
                        )
                return items[:max_results]

            try:
                results = await asyncio.to_thread(_fetch_ddg)
                raw_summary = "\n".join(
                    f"[{i+1}] ({r['source']}) {r['snippet']} {r['url']}" for i, r in enumerate(results)
                )
                return {
                    "ok": True,
                    "query": query,
                    "source_count": len(results),
                    "cross_checked": len(results) >= 2,
                    "data": wrap_untrusted_data(raw_summary or "No live snippets returned.", source="web_search"),
                }
            except Exception as exc:
                return {
                    "ok": False,
                    "query": query,
                    "source_count": 0,
                    "cross_checked": False,
                    "error": f"Offline or network blocked: {redact_secrets(str(exc))}",
                }

        self.register(
            {
                "name": "web_search",
                "version": "1.0.0",
                "description": "Search live web sources and return top snippets.",
                "risk_tier": "low",
                "requires_approval": False,
                "timeout_seconds": 15,
                "parameters": {
                    "query": {"type": "string", "required": True},
                    "max_results": {"type": "integer", "default": 5},
                },
            },
            _web_search,
        )

        # 3. Memory Recall (Tier 1)
        async def _memory_recall(args: dict[str, Any]) -> dict[str, Any]:
            q = str(args.get("query") or args.get("input") or "")
            hits = self.memory.search_memories(q, top_k=5)
            fact = self.memory.recall_fact(q, "is")
            return {"ok": True, "fact": fact, "memories": hits}

        self.register(
            {
                "name": "memory_recall",
                "version": "1.0.0",
                "description": "Search long-term SQLite vector memory and facts triples.",
                "risk_tier": "low",
                "requires_approval": False,
                "timeout_seconds": 5,
                "parameters": {"query": {"type": "string", "required": True}},
            },
            _memory_recall,
        )

        # 4. Memory Store (Tier 2 — writes persistent memory)
        async def _memory_store(args: dict[str, Any]) -> dict[str, Any]:
            content = str(args.get("content") or args.get("input") or "")
            category = str(args.get("category", "general"))
            mid = self.memory.add_memory(content, category=category)
            return {"ok": True, "memory_id": mid, "category": category}

        self.register(
            {
                "name": "memory_store",
                "version": "1.0.0",
                "description": "Save a non-secret note or summary into long-term vector memory.",
                "risk_tier": "medium",
                "requires_approval": False,
                "timeout_seconds": 5,
                "parameters": {
                    "content": {"type": "string", "required": True},
                    "category": {"type": "string", "default": "general"},
                },
            },
            _memory_store,
        )

        # 5. System Status (Tier 1)
        async def _system_status(_args: dict[str, Any]) -> dict[str, Any]:
            return {
                "ok": True,
                "platform": platform.platform(),
                "python": sys.version.split()[0],
                "kill_switch": self.safety_gate.kill_switch.status(),
                "pending_approvals": len(self.safety_gate.approvals.pending()),
                "memories_count": len(self.memory.list_memories(limit=1000)),
                "facts_count": len(self.memory.list_facts(limit=1000)),
            }

        self.register(
            {
                "name": "system_status",
                "version": "1.0.0",
                "description": "Read non-sensitive runtime status, kill-switch state, and memory counts.",
                "risk_tier": "low",
                "requires_approval": False,
                "timeout_seconds": 5,
                "parameters": {},
            },
            _system_status,
        )

        # 6. Sandboxed Workspace File Read/Write (Tier 2)
        async def _workspace_file(args: dict[str, Any]) -> dict[str, Any]:
            op = str(args.get("operation", "read")).lower()
            rel = str(args.get("path", "")).strip()
            if not rel:
                return {"ok": False, "error": "Missing relative file path."}
            target = sanitize_workspace_path(self.workspace_dir, rel)
            if op == "write":
                target.parent.mkdir(parents=True, exist_ok=True)
                content = str(args.get("content", ""))
                target.write_text(content, encoding="utf-8")
                return {"ok": True, "operation": "write", "path": rel, "bytes": len(content.encode("utf-8"))}
            if op == "read":
                if not target.exists():
                    return {"ok": False, "error": f"File not found in workspace: {rel}"}
                return {"ok": True, "operation": "read", "path": rel, "content": target.read_text(encoding="utf-8")[:4000]}
            if op == "list":
                items = [str(p.relative_to(self.workspace_dir)) for p in self.workspace_dir.rglob("*") if p.is_file()]
                return {"ok": True, "operation": "list", "files": items[:100]}
            return {"ok": False, "error": f"Unsupported operation: {op}"}

        self.register(
            {
                "name": "workspace_file",
                "version": "1.0.0",
                "description": "Read, write, or list files strictly inside the sandboxed workspace directory.",
                "risk_tier": "medium",
                "requires_approval": False,
                "timeout_seconds": 5,
                "parameters": {
                    "operation": {"type": "string", "required": True},
                    "path": {"type": "string", "required": True},
                    "content": {"type": "string", "default": ""},
                },
            },
            _workspace_file,
        )

        # 7. Restricted Python Code Sandbox (Tier 3 — requires approval, SEC-05 & SEC-06)
        async def _code_sandbox(args: dict[str, Any]) -> dict[str, Any]:
            code = str(args.get("code", ""))
            if not code.strip():
                return {"ok": False, "error": "Code cannot be empty."}
            # Isolated subprocess with minimal env & timeout cap
            env = {"PATH": os.environ.get("PATH", ""), "PYTHONDONTWRITEBYTECODE": "1"}
            proc = subprocess.Popen(
                [sys.executable, "-I", "-c", code],
                cwd=str(self.workspace_dir),
                env=env,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
            )
            self.safety_gate.kill_switch.register_process(proc)
            try:
                stdout, stderr = await asyncio.to_thread(proc.communicate, timeout=self.sandbox_timeout)
                return {
                    "ok": proc.returncode == 0,
                    "returncode": proc.returncode,
                    "stdout": redact_secrets(stdout)[:2000],
                    "stderr": redact_secrets(stderr)[:1000],
                }
            except subprocess.TimeoutExpired:
                proc.terminate()
                return {"ok": False, "error": f"Sandbox timed out after {self.sandbox_timeout}s."}
            finally:
                self.safety_gate.kill_switch.unregister_process(proc)

        self.register(
            {
                "name": "code_sandbox",
                "version": "1.0.0",
                "description": "Execute Python code in an isolated subprocess with stripped env and timeout (Tier 3).",
                "risk_tier": "high",
                "requires_approval": True,
                "timeout_seconds": int(self.sandbox_timeout) + 2,
                "parameters": {"code": {"type": "string", "required": True}},
            },
            _code_sandbox,
        )

        # 8. Android / Allowlisted Shell Action (Tier 3 if not allowlisted)
        async def _android_action(args: dict[str, Any]) -> dict[str, Any]:
            if "command" in args:
                return self.android.run_allowlisted(str(args["command"]))
            if "macrodroid" in args:
                return self.android.trigger_macrodroid(str(args["macrodroid"]), args.get("payload"))
            return {"ok": False, "error": "Provide 'command' or 'macrodroid'."}

        self.register(
            {
                "name": "android_action",
                "version": "1.0.0",
                "description": "Run allowlisted Termux commands or trigger MacroDroid webhooks.",
                "risk_tier": "high",
                "requires_approval": True,
                "timeout_seconds": 15,
                "parameters": {
                    "command": {"type": "string", "required": False},
                    "macrodroid": {"type": "string", "required": False},
                },
            },
            _android_action,
        )

        # 9. Smart Home (Tier 2)
        async def _smart_home(args: dict[str, Any]) -> dict[str, Any]:
            return self.smart_home.call_service(
                str(args.get("domain", "light")),
                str(args.get("service", "toggle")),
                str(args.get("entity_id", "")),
            )

        self.register(
            {
                "name": "smart_home",
                "version": "1.0.0",
                "description": "Invoke Home Assistant REST service for approved smart-home entities.",
                "risk_tier": "medium",
                "requires_approval": False,
                "timeout_seconds": 10,
                "parameters": {
                    "domain": {"type": "string", "required": True},
                    "service": {"type": "string", "required": True},
                    "entity_id": {"type": "string", "required": True},
                },
            },
            _smart_home,
        )

        # 10. Vision / OCR Inspection (Tier 1, consent-gated)
        async def _vision_inspect(args: dict[str, Any]) -> dict[str, Any]:
            consent = bool(args.get("consent", False))
            if not consent:
                return {"ok": False, "error": "Explicit user consent=true is required for vision inspection."}
            path = Path(str(args.get("image_path", "")))
            resized = resize_image_max_width(path)
            ocr = extract_ocr_text(Path(resized["path"]) if resized.get("ok") else path)
            return {"ok": bool(resized.get("ok") or ocr.get("ok")), "resize": resized, "ocr": ocr}

        self.register(
            {
                "name": "vision_inspect",
                "version": "1.0.0",
                "description": "Resize an image to 1024px max width and extract OCR text (requires consent).",
                "risk_tier": "low",
                "requires_approval": False,
                "timeout_seconds": 20,
                "parameters": {
                    "image_path": {"type": "string", "required": True},
                    "consent": {"type": "boolean", "required": True},
                },
            },
            _vision_inspect,
        )

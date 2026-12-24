"""Lightweight Model Context Protocol (MCP) Client Adapter (Appendix K / Glossary).

Supports stdio JSON-RPC 2.0 MCP servers with explicit per-server permission scopes,
SafetyGate approval checks, timeout caps, and <external_data> prompt-injection wrapping.
Zero external dependencies required.
"""

from __future__ import annotations

import asyncio
import json
import os
import subprocess
from dataclasses import dataclass, field
from typing import Any

from core.config import redact_secrets
from core.safety import SafetyGate, wrap_untrusted_data


@dataclass
class MCPServerConfig:
    name: str
    command: list[str]
    risk_tier: str = "medium"
    allowed_tools: list[str] = field(default_factory=list)
    timeout_seconds: float = 15.0
    env_allowlist: list[str] = field(default_factory=list)


class MCPClientAdapter:
    """Permission-scoped MCP stdio JSON-RPC 2.0 client."""

    def __init__(self, config: MCPServerConfig, safety_gate: SafetyGate) -> None:
        self.config = config
        self.safety_gate = safety_gate
        self._next_id = 1

    def _filtered_env(self) -> dict[str, str]:
        env = {"PATH": os.environ.get("PATH", "")}
        for key in self.config.env_allowlist:
            if key in os.environ:
                env[key] = os.environ[key]
        return env

    def _check_scope(self, tool_name: str) -> tuple[bool, str]:
        if self.config.allowed_tools and tool_name not in self.config.allowed_tools:
            return False, f"MCP tool '{tool_name}' is outside allowlist for server '{self.config.name}'."
        return True, "in_scope"

    async def call_rpc(self, method: str, params: dict[str, Any] | None = None) -> dict[str, Any]:
        """Send a single JSON-RPC 2.0 request to the configured stdio MCP server."""
        if self.safety_gate.kill_switch.is_engaged:
            return {"ok": False, "denied": True, "error": "STOP_ALL engaged."}

        req_id = self._next_id
        self._next_id += 1
        request_obj = {
            "jsonrpc": "2.0",
            "id": req_id,
            "method": method,
            "params": params or {},
        }
        payload = (json.dumps(request_obj) + "\n").encode("utf-8")

        def _exec() -> dict[str, Any]:
            proc = subprocess.Popen(
                self.config.command,
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                env=self._filtered_env(),
            )
            self.safety_gate.kill_switch.register_process(proc)
            try:
                stdout, stderr = proc.communicate(input=payload, timeout=self.config.timeout_seconds)
                if proc.returncode != 0:
                    return {
                        "ok": False,
                        "error": redact_secrets(stderr.decode("utf-8", errors="replace").strip()[:500])
                        or f"MCP server exited with code {proc.returncode}",
                    }
                for line in stdout.decode("utf-8", errors="replace").splitlines():
                    line = line.strip()
                    if not line:
                        continue
                    try:
                        parsed = json.loads(line)
                    except json.JSONDecodeError:
                        continue
                    if isinstance(parsed, dict) and parsed.get("id") == req_id:
                        if "error" in parsed:
                            return {"ok": False, "error": redact_secrets(json.dumps(parsed["error"]))}
                        return {"ok": True, "result": parsed.get("result")}
                return {"ok": False, "error": "No matching JSON-RPC response received from MCP server."}
            except subprocess.TimeoutExpired:
                proc.terminate()
                return {"ok": False, "error": f"MCP server timed out after {self.config.timeout_seconds}s."}
            finally:
                self.safety_gate.kill_switch.unregister_process(proc)

        return await asyncio.to_thread(_exec)

    async def list_tools(self) -> dict[str, Any]:
        return await self.call_rpc("tools/list", {})

    async def call_tool(
        self,
        tool_name: str,
        arguments: dict[str, Any] | None = None,
        agent_id: str = "PRIME",
        approval_id: str | None = None,
    ) -> dict[str, Any]:
        in_scope, scope_msg = self._check_scope(tool_name)
        if not in_scope:
            return {"ok": False, "denied": True, "error": scope_msg}

        decision, reason, req = self.safety_gate.check_tool(
            tool_name=f"mcp:{self.config.name}:{tool_name}",
            risk_tier=self.config.risk_tier,
            args=arguments or {},
            agent_id=agent_id,
            approval_id=approval_id,
        )
        if decision == "deny":
            return {"ok": False, "denied": True, "error": reason}
        if decision == "require_approval":
            return {
                "ok": False,
                "requires_approval": True,
                "message": reason,
                "approval_request": req.to_dict() if req else None,
            }

        res = await self.call_rpc("tools/call", {"name": tool_name, "arguments": arguments or {}})
        if res.get("ok"):
            # Treat all external MCP tool payloads as untrusted data (SEC-01)
            res["wrapped_result"] = wrap_untrusted_data(
                json.dumps(res.get("result"), default=str),
                source=f"mcp_{self.config.name}",
            )
        return res

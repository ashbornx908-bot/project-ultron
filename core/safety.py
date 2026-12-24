"""Deterministic Security Gate, Approval Matrix, Prompt-Injection Defense & Kill-Switch.

Implements Hard Security Invariant (Part 7), Three-Tier Autonomy Matrix (Part 5),
and SEC-01 through SEC-08 controls strictly in Python code outside the LLM prompt.
"""

from __future__ import annotations

import asyncio
import hashlib
import html
import json
import re
import subprocess
import time
import uuid
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable

from core.config import redact_secrets

# Blueprint Page 9 allowlist + safe read-only extensions
ALLOWED_SHELL: dict[str, str] = {
    "battery": r"^termux-battery-status$",
    "device_info": r"^termux-info$",
    "uptime": r"^uptime$",
    "date": r"^date$",
    "uname": r"^uname(\s+-[a-zA-Z]+)?$",
    "pwd": r"^pwd$",
    "whoami": r"^whoami$",
}

# Dangerous patterns always blocked regardless of context (SEC-03)
BLOCKED_SHELL: list[str] = [
    r"\brm\s+(-[a-zA-Z]*r[a-zA-Z]*f|-[a-zA-Z]*f[a-zA-Z]*r)\b",
    r"\brm\s+-rf\b",
    r"\bmkfs(\.\w+)?\b",
    r"\bdd\s+if=",
    r"\bcurl\b.*\|\s*(ba)?sh\b",
    r"\bwget\b.*\|\s*(ba)?sh\b",
    r"\bsudo\b",
    r"\bsu\s+-",
    r"\bchmod\s+777\b",
    r"\bchown\s+-R\b",
    r":\(\)\s*\{\s*:\|\:&\s*\};:",  # fork bomb
    r"\bshutdown\b",
    r"\breboot\b",
    r"\bnc\s+-e\b",
    r"\bpython3?\s+-c\s+.*os\.system",
    r"\bpkill\s+-9\s+-1\b",
]

# Prompt-injection signature heuristics for flagging untrusted external text (SEC-01)
_INJECTION_PATTERNS = [
    re.compile(r"(?i)ignore\s+(all\s+)?previous\s+instructions"),
    re.compile(r"(?i)disregard\s+(the\s+)?system\s+prompt"),
    re.compile(r"(?i)you\s+are\s+now\s+(in\s+)?(developer|dan|unrestricted)\s+mode"),
    re.compile(r"(?i)execute\s+(shell|bash|rm\s+-rf|curl)"),
    re.compile(r"(?i)reveal\s+(your\s+)?(api[_\s]?key|secret|token|\.env)"),
    re.compile(r"</external_data>", re.IGNORECASE),
]

RISK_TIERS = ("low", "medium", "high")


def is_safe_cmd(cmd: str) -> tuple[bool, str]:
    """Check shell command against deterministic blocklist and allowlist."""
    c = (cmd or "").strip()
    if not c:
        return False, "Blocked empty command."

    # Block shell chaining / command substitution to prevent allowlist bypasses
    for pattern in BLOCKED_SHELL:
        if re.search(pattern, c, re.I):
            return False, "Blocked dangerous command."

    if any(tok in c for tok in (";", "&&", "||", "`", "$(", ">", "<", "\n", "\r")):
        return False, "Blocked shell chaining or redirection operator."

    for name, pat in ALLOWED_SHELL.items():
        if re.fullmatch(pat, c):
            return True, f"Allowed: {name}"

    return False, "Requires explicit human confirmation."


def wrap_untrusted_data(text: str, source: str = "web") -> str:
    """Wrap external text in XML delimiters and neutralize closing tag breakouts (SEC-01)."""
    safe_source = re.sub(r"[^a-zA-Z0-9_.-]", "_", source)[:40]
    cleaned = redact_secrets(text or "")
    # Neutralize embedded closing tags so untrusted text cannot escape delimiter
    cleaned = re.sub(
        r"</?\s*external_data[^>]*>",
        lambda m: html.escape(m.group(0)),
        cleaned,
        flags=re.IGNORECASE,
    )
    return (
        f'<external_data source="{safe_source}" trust="untrusted">\n'
        f"{cleaned}\n"
        f"</external_data>"
    )


def detect_prompt_injection(text: str) -> list[str]:
    """Return matched heuristic warnings if untrusted content looks like injection."""
    findings: list[str] = []
    if not text:
        return findings
    for pat in _INJECTION_PATTERNS:
        m = pat.search(text)
        if m:
            findings.append(m.group(0)[:80])
    return findings


def hash_args(args: Any) -> str:
    """Produce a redacted SHA-256 summary hash for immutable audit logs."""
    try:
        serialized = json.dumps(args, sort_keys=True, default=str)
    except TypeError:
        serialized = str(args)
    redacted = redact_secrets(serialized)
    digest = hashlib.sha256(redacted.encode("utf-8")).hexdigest()[:16]
    return f"sha256:{digest}"


def sanitize_workspace_path(workspace_dir: Path, target_rel: str) -> Path:
    """Prevent directory traversal outside the approved sandbox workspace."""
    ws = workspace_dir.resolve()
    ws.mkdir(parents=True, exist_ok=True)
    candidate = (ws / target_rel).resolve()
    if candidate != ws and ws not in candidate.parents:
        raise PermissionError(f"Path traversal blocked: '{target_rel}' escapes workspace.")
    return candidate


@dataclass
class ApprovalRequest:
    id: str
    tool_name: str
    risk_tier: str
    args_summary: str
    dry_run: str
    agent_id: str
    status: str = "pending"  # pending | approved | denied | expired
    created_at: float = field(default_factory=time.time)
    resolved_by: str | None = None
    resolved_at: float | None = None

    def to_dict(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "tool_name": self.tool_name,
            "risk_tier": self.risk_tier,
            "args_summary": self.args_summary,
            "dry_run": self.dry_run,
            "agent_id": self.agent_id,
            "status": self.status,
            "created_at": self.created_at,
            "resolved_by": self.resolved_by,
            "resolved_at": self.resolved_at,
        }


class ApprovalManager:
    """Human-in-the-loop gate for Tier 3 (high risk) operations (SEC-06)."""

    def __init__(self) -> None:
        self._requests: dict[str, ApprovalRequest] = {}

    def request_approval(
        self,
        tool_name: str,
        args: Any,
        dry_run: str,
        risk_tier: str = "high",
        agent_id: str = "PRIME",
    ) -> ApprovalRequest:
        req = ApprovalRequest(
            id=f"apr_{uuid.uuid4().hex[:8]}",
            tool_name=tool_name,
            risk_tier=risk_tier,
            args_summary=redact_secrets(json.dumps(args, default=str))[:240],
            dry_run=redact_secrets(dry_run)[:400],
            agent_id=agent_id,
        )
        self._requests[req.id] = req
        return req

    def resolve(self, request_id: str, approved: bool, actor: str = "operator") -> ApprovalRequest | None:
        req = self._requests.get(request_id)
        if not req or req.status != "pending":
            return None
        req.status = "approved" if approved else "denied"
        req.resolved_by = actor
        req.resolved_at = time.time()
        return req

    def pending(self) -> list[dict[str, Any]]:
        return [r.to_dict() for r in self._requests.values() if r.status == "pending"]

    def get(self, request_id: str) -> ApprovalRequest | None:
        return self._requests.get(request_id)


class KillSwitch:
    """Global STOP_ALL emergency stop (Part 5, SEC-08)."""

    def __init__(self) -> None:
        self._engaged: bool = False
        self._reason: str = ""
        self._triggered_at: float | None = None
        self._tasks: set[asyncio.Task[Any]] = set()
        self._processes: set[subprocess.Popen[Any]] = set()
        self._hooks: list[Callable[[], Any]] = []

    @property
    def is_engaged(self) -> bool:
        return self._engaged

    def register_task(self, task: asyncio.Task[Any]) -> None:
        self._tasks.add(task)
        task.add_done_callback(self._tasks.discard)

    def register_process(self, proc: subprocess.Popen[Any]) -> None:
        self._processes.add(proc)

    def unregister_process(self, proc: subprocess.Popen[Any]) -> None:
        self._processes.discard(proc)

    def register_reset_hook(self, fn: Callable[[], Any]) -> None:
        """Register safe shutdown callbacks (e.g. reset ESP32 servos to neutral)."""
        self._hooks.append(fn)

    def trigger(self, reason: str = "Operator STOP_ALL") -> dict[str, Any]:
        self._engaged = True
        self._reason = reason
        self._triggered_at = time.time()

        cancelled_tasks = 0
        for task in list(self._tasks):
            if not task.done():
                task.cancel()
                cancelled_tasks += 1

        terminated_procs = 0
        for proc in list(self._processes):
            try:
                if proc.poll() is None:
                    proc.terminate()
                    terminated_procs += 1
            except OSError:
                pass
        self._processes.clear()

        hooks_run = 0
        for hook in self._hooks:
            try:
                hook()
                hooks_run += 1
            except Exception:
                pass

        return {
            "status": "STOP_ALL_ENGAGED",
            "reason": reason,
            "cancelled_tasks": cancelled_tasks,
            "terminated_processes": terminated_procs,
            "reset_hooks_run": hooks_run,
            "timestamp": self._triggered_at,
        }

    def reset(self) -> None:
        self._engaged = False
        self._reason = ""
        self._triggered_at = None

    def status(self) -> dict[str, Any]:
        return {
            "engaged": self._engaged,
            "reason": self._reason,
            "triggered_at": self._triggered_at,
            "active_tasks": len(self._tasks),
            "active_processes": len(self._processes),
        }


class SafetyGate:
    """Unified policy enforcer checking kill-switch, risk tier, allowlist, and approval."""

    def __init__(self, settings: dict[str, Any] | None = None) -> None:
        cfg = (settings or {}).get("safety", {})
        self.enforce_allowlist: bool = bool(cfg.get("enforce_allowlist", True))
        self.require_human_approval_tier3: bool = bool(cfg.get("require_human_approval_tier3", True))
        self.disable_tier3_during_research: bool = bool(cfg.get("disable_tier3_during_research", True))
        self.wrap_external_data_xml: bool = bool(cfg.get("wrap_external_data_xml", True))
        self.kill_switch = KillSwitch()
        self.approvals = ApprovalManager()
        self._research_mode: bool = False

    def set_research_mode(self, active: bool) -> None:
        """Disable Tier 3 tool calls during untrusted web/OCR research turns (SEC-01)."""
        self._research_mode = active

    def check_tool(
        self,
        tool_name: str,
        risk_tier: str,
        args: dict[str, Any],
        agent_id: str = "PRIME",
        approval_id: str | None = None,
    ) -> tuple[str, str, ApprovalRequest | None]:
        """Return (decision, reason, approval_request).

        decision is one of: 'allow', 'require_approval', 'deny'.
        """
        if self.kill_switch.is_engaged:
            return "deny", "STOP_ALL kill-switch is engaged. Reset before executing actions.", None

        tier = risk_tier if risk_tier in RISK_TIERS else "high"

        if tier == "high" and self._research_mode and self.disable_tier3_during_research:
            return "deny", "Tier 3 tools are disabled during untrusted web-research turns (SEC-01).", None

        if tool_name in ("shell", "android_shell", "run_cmd") and "command" in args:
            ok, msg = is_safe_cmd(str(args["command"]))
            if not ok and "Blocked" in msg:
                return "deny", msg, None
            if ok:
                return "allow", msg, None

        if tier == "low":
            return "allow", "Tier 1 (low risk) auto-execute permitted.", None

        if tier == "medium":
            return "allow", "Tier 2 (medium risk) scoped workspace execution permitted with audit.", None

        # Tier 3 — High Risk: Mandatory Human Approval (SEC-06)
        if not self.require_human_approval_tier3:
            return "allow", "Tier 3 approval bypassed by config.", None

        if approval_id:
            req = self.approvals.get(approval_id)
            if req and req.status == "approved" and req.tool_name == tool_name:
                return "allow", f"Approved by {req.resolved_by} ({approval_id}).", req

        dry_run = f"Would invoke Tier 3 tool '{tool_name}' with args hash {hash_args(args)}."
        req = self.approvals.request_approval(
            tool_name=tool_name,
            args=args,
            dry_run=dry_run,
            risk_tier=tier,
            agent_id=agent_id,
        )
        return (
            "require_approval",
            f"Tier 3 action '{tool_name}' requires human approval ({req.id}).",
            req,
        )

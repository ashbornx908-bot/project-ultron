"""ReAct Planner (max_steps=6), JSON fence stripper, Task DAG decomposition & critic pass.

Implements Part 2, Part 5, Phase 8, Appendix B (JSONDecodeError fix), and SEC-04.
"""

from __future__ import annotations

import json
import re
import time
from dataclasses import dataclass, field
from typing import Any, Awaitable, Callable

from core.llm import LLMAdapter
from core.safety import SafetyGate, detect_prompt_injection, wrap_untrusted_data

ToolExecutor = Callable[[str, dict[str, Any], str], Awaitable[dict[str, Any]]]


def strip_json_fences(raw: str) -> str:
    """Strip leading/trailing markdown code fences before json.loads() (Phase 1 / Appendix B)."""
    text = (raw or "").strip()
    # Handle ```json ... ``` or ``` ... ``` anywhere cleanly
    match = re.search(r"```(?:json)?\s*([\s\S]*?)```", text, re.IGNORECASE)
    if match:
        return match.group(1).strip()
    cleaned = text
    for prefix in ("```json", "```JSON", "```"):
        if cleaned.startswith(prefix):
            cleaned = cleaned[len(prefix):]
    if cleaned.endswith("```"):
        cleaned = cleaned[:-3]
    return cleaned.strip()


def parse_react_json(raw: str) -> dict[str, Any]:
    cleaned = strip_json_fences(raw)
    data = json.loads(cleaned)
    if not isinstance(data, dict):
        raise ValueError("ReAct output must be a JSON object.")
    if "action" not in data:
        raise ValueError("ReAct JSON missing required 'action' field.")
    data.setdefault("thought", "")
    data.setdefault("input", "")
    return data


def decompose_goal(goal: str) -> list[dict[str, Any]]:
    """Decompose a high-level goal into atomic JSON subtasks with dependencies (Part 5)."""
    clauses = [
        c.strip()
        for c in re.split(r"\b(?:and then|then|after that|also|;)\b", goal or "", flags=re.I)
        if c.strip()
    ]
    if not clauses:
        return []
    subtasks: list[dict[str, Any]] = []
    for idx, clause in enumerate(clauses, start=1):
        subtasks.append(
            {
                "id": f"task_{idx}",
                "title": clause[:120],
                "depends_on": [f"task_{idx - 1}"] if idx > 1 else [],
                "priority": "high" if idx == 1 else "normal",
                "completion_check": f"Verify output for '{clause[:40]}'",
                "status": "pending",
            }
        )
    return subtasks


@dataclass
class ReActStep:
    step: int
    thought: str
    action: str
    tool_input: Any
    observation: str = ""
    latency_ms: float = 0.0


@dataclass
class PlanResult:
    answer: str
    steps: list[ReActStep] = field(default_factory=list)
    critic_notes: str = ""
    requires_approval: dict[str, Any] | None = None
    stopped: bool = False
    injection_warnings: list[str] = field(default_factory=list)

    def to_dict(self) -> dict[str, Any]:
        return {
            "answer": self.answer,
            "steps": [
                {
                    "step": s.step,
                    "thought": s.thought,
                    "action": s.action,
                    "tool_input": s.tool_input,
                    "observation": s.observation,
                    "latency_ms": round(s.latency_ms, 2),
                }
                for s in self.steps
            ],
            "critic_notes": self.critic_notes,
            "requires_approval": self.requires_approval,
            "stopped": self.stopped,
            "injection_warnings": self.injection_warnings,
        }


class ReActPlanner:
    """Bounded ReAct reasoning loop with hard max_steps cap and self-evaluation critic."""

    def __init__(
        self,
        safety_gate: SafetyGate,
        max_steps: int = 6,
        enable_critic: bool = True,
        json_retry: bool = True,
    ) -> None:
        self.safety_gate = safety_gate
        self.max_steps = max(1, min(max_steps, 12))  # hard ceiling
        self.enable_critic = enable_critic
        self.json_retry = json_retry

    def _critic_check(self, answer: str, steps: list[ReActStep]) -> str:
        issues: list[str] = []
        if not answer or not answer.strip():
            issues.append("Empty answer produced.")
        if any("error" in s.observation.lower() for s in steps):
            issues.append("One or more tool observations reported an error.")
        return "Critic OK" if not issues else "Critic note: " + " ".join(issues)

    async def run(
        self,
        user_goal: str,
        llm: LLMAdapter,
        system_prompt: str,
        tool_executor: ToolExecutor,
        tool_manifests: list[dict[str, Any]],
        context: str = "",
        agent_id: str = "PRIME",
    ) -> PlanResult:
        steps: list[ReActStep] = []
        injection_warnings: list[str] = []

        tool_catalog = json.dumps(
            [
                {
                    "name": m["name"],
                    "description": m["description"],
                    "risk_tier": m.get("risk_tier", "low"),
                    "parameters": m.get("parameters", {}),
                }
                for m in tool_manifests
            ],
            indent=2,
        )

        scratchpad = ""
        try:
            for step_num in range(1, self.max_steps + 1):
                if self.safety_gate.kill_switch.is_engaged:
                    return PlanResult(
                        answer="STOP_ALL engaged — planning loop halted immediately.",
                        steps=steps,
                        stopped=True,
                    )

                prompt = (
                    f"Goal: {user_goal}\n"
                    f"Context:\n{context}\n\n"
                    f"Available Tools:\n{tool_catalog}\n\n"
                    f"History:\n{scratchpad}\n\n"
                    "Return ONLY valid JSON: "
                    '{"thought": "...", "action": "<tool_name or FINAL>", "input": <dict or string>}'
                )

                t0 = time.perf_counter()
                raw = await llm.generate(prompt, system=system_prompt, json_mode=True)
                try:
                    parsed = parse_react_json(raw)
                except (json.JSONDecodeError, ValueError) as exc:
                    if not self.json_retry:
                        return PlanResult(answer=raw.strip(), steps=steps, critic_notes=f"Raw non-JSON: {exc}")
                    retry_prompt = (
                        f"{prompt}\n\nPrevious output caused JSON error: {exc}. "
                        "Reply ONLY with raw valid JSON (no markdown fences)."
                    )
                    raw = await llm.generate(retry_prompt, system=system_prompt, json_mode=True)
                    try:
                        parsed = parse_react_json(raw)
                    except (json.JSONDecodeError, ValueError):
                        return PlanResult(
                            answer=strip_json_fences(raw),
                            steps=steps,
                            critic_notes="Critic note: fell back after JSON parse retry.",
                        )

                latency_ms = (time.perf_counter() - t0) * 1000.0
                action = str(parsed["action"]).strip()
                thought = str(parsed.get("thought", "")).strip()
                tool_input = parsed.get("input", {})

                if action.upper() == "FINAL":
                    answer = tool_input if isinstance(tool_input, str) else json.dumps(tool_input)
                    steps.append(ReActStep(step=step_num, thought=thought, action="FINAL", tool_input=tool_input, latency_ms=latency_ms))
                    notes = self._critic_check(answer, steps) if self.enable_critic else ""
                    return PlanResult(
                        answer=answer,
                        steps=steps,
                        critic_notes=notes,
                        injection_warnings=injection_warnings,
                    )

                # Normalize tool input into dict
                if isinstance(tool_input, str):
                    try:
                        loaded = json.loads(strip_json_fences(tool_input))
                        args = loaded if isinstance(loaded, dict) else {"input": tool_input}
                    except json.JSONDecodeError:
                        args = {"input": tool_input}
                elif isinstance(tool_input, dict):
                    args = tool_input
                else:
                    args = {"input": tool_input}

                # During untrusted web/OCR research turns, disable Tier 3 tools (SEC-01)
                if action in ("web_search", "vision_inspect"):
                    self.safety_gate.set_research_mode(True)

                result = await tool_executor(action, args, agent_id)
                obs_text = json.dumps(result, default=str)

                if result.get("requires_approval"):
                    steps.append(
                        ReActStep(
                            step=step_num,
                            thought=thought,
                            action=action,
                            tool_input=args,
                            observation=obs_text,
                            latency_ms=latency_ms,
                        )
                    )
                    return PlanResult(
                        answer=result.get("message", "Approval required for Tier 3 action."),
                        steps=steps,
                        requires_approval=result.get("approval_request"),
                        injection_warnings=injection_warnings,
                    )

                # Check external data for prompt injection signatures
                warnings = detect_prompt_injection(obs_text)
                if warnings:
                    injection_warnings.extend(warnings)
                    obs_text = wrap_untrusted_data(obs_text, source=action)

                steps.append(
                    ReActStep(
                        step=step_num,
                        thought=thought,
                        action=action,
                        tool_input=args,
                        observation=obs_text[:600],
                        latency_ms=latency_ms,
                    )
                )
                scratchpad += f"\nStep {step_num}: Action={action} Input={json.dumps(args)}\nObservation: {obs_text[:800]}\n"

            return PlanResult(
                answer=f"Reached max_steps={self.max_steps} limit (SEC-04). Latest observation: {steps[-1].observation if steps else 'none'}",
                steps=steps,
                critic_notes="Critic note: bounded step limit hit.",
                injection_warnings=injection_warnings,
            )
        finally:
            self.safety_gate.set_research_mode(False)

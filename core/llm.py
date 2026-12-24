"""Provider-agnostic LLM adapters with failover, concurrency semaphore, and backoff.

Matches Appendix A.1 (GeminiAdapter + MockAdapter) and Part 13 reliability:
Cloud API -> Secondary provider (OpenRouter) -> Local Ollama -> Offline MockAdapter.
Uses httpx when installed and falls back cleanly to urllib in thread executor.
"""

from __future__ import annotations

import asyncio
import json
import os
import re
import time
import urllib.error
import urllib.request
from abc import ABC, abstractmethod
from typing import Any

from core.config import redact_secrets

try:
    import httpx  # type: ignore
except ImportError:
    httpx = None


async def _post_json(
    url: str,
    payload: dict[str, Any],
    headers: dict[str, str] | None = None,
    params: dict[str, str] | None = None,
    timeout: float = 45.0,
) -> dict[str, Any]:
    if httpx is not None:
        async with httpx.AsyncClient(timeout=timeout) as client:
            resp = await client.post(url, params=params, headers=headers, json=payload)
            resp.raise_for_status()
            return resp.json()

    if params:
        from urllib.parse import urlencode

        url = f"{url}?{urlencode(params)}"

    req_headers = {"Content-Type": "application/json", **(headers or {})}
    body = json.dumps(payload).encode("utf-8")

    def _do_request() -> dict[str, Any]:
        req = urllib.request.Request(url, data=body, headers=req_headers, method="POST")
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return json.loads(r.read().decode("utf-8"))

    return await asyncio.to_thread(_do_request)


class LLMAdapter(ABC):
    provider_name: str = "base"
    model: str = "base"

    @abstractmethod
    async def generate(self, prompt: str, system: str = "", json_mode: bool = False) -> str:
        raise NotImplementedError


class MockAdapter(LLMAdapter):
    """Graceful offline fallback adapter enabling immediate --chat and test runs."""

    provider_name = "mock"

    def __init__(self, model: str = "ultron-mock-local") -> None:
        self.model = model

    async def generate(self, prompt: str, system: str = "", json_mode: bool = False) -> str:
        p = (prompt or "").strip()
        low = p.lower()

        # Simple math auto-route demonstration in offline mode
        goal_line = p
        for line in p.splitlines():
            if line.startswith("Goal:"):
                goal_line = line[len("Goal:") :].strip()
                break
        math_match = re.search(
            r"([\(\d][\(\)\d\s\.\+\-\*\/\^]*[\)\d])",
            goal_line,
        )
        candidate_expr = math_match.group(1).strip() if math_match else ""
        has_math_op = bool(re.search(r"[\+\-\*\/\^]", candidate_expr))
        balanced_parens = candidate_expr.count("(") == candidate_expr.count(")")
        if json_mode:
            if has_math_op and balanced_parens and "observation:" not in low:
                expr = candidate_expr.replace("^", "**")
                return json.dumps(
                    {
                        "thought": "Detected arithmetic expression; delegating to safe_math tool.",
                        "action": "safe_math",
                        "input": {"expression": expr},
                    }
                )
            if "observation:" in low:
                obs_line = p.split("Observation:")[-1].strip().splitlines()[0]
                return json.dumps(
                    {
                        "thought": "Verified tool observation.",
                        "action": "FINAL",
                        "input": f"Done, Boss. Result: {obs_line} (offline mock mode).",
                    }
                )
            if any(k in low for k in ("remember ", "save fact", "note that")):
                return json.dumps(
                    {
                        "thought": "Acknowledging memory request in offline mock mode.",
                        "action": "FINAL",
                        "input": "Use /remember <key> = <value> to persist facts to SQLite memory, Boss.",
                    }
                )
            if any(k in low for k in ("status", "health", "battery", "diagnostics")):
                return json.dumps(
                    {
                        "thought": "Running system_status diagnostics.",
                        "action": "system_status",
                        "input": {},
                    }
                )
            return json.dumps(
                {
                    "thought": "Running offline mock response.",
                    "action": "FINAL",
                    "input": (
                        "Mock mode active. Add GEMINI_API_KEY to .env for live reasoning, Boss."
                    ),
                }
            )

        if any(g in low for g in ("hello", "hi", "hey", "wake")):
            return "Systems online, Boss. Standing by in local mock mode — add GEMINI_API_KEY to .env for full cloud reasoning."
        if "status" in low:
            return "All core subsystems nominal: EventBus, SafetyGate, SQLite Memory, and Swarm coordinator standing by."
        return "Mock mode active. Add GEMINI_API_KEY to .env for live reasoning, Boss."


class GeminiAdapter(LLMAdapter):
    """Google Gemini REST API adapter (Appendix A.1)."""

    provider_name = "gemini"

    def __init__(self, api_key: str, model: str = "gemini-2.5-flash", timeout: float = 45.0) -> None:
        self.api_key = api_key
        self.model = model
        self.timeout = timeout
        self.url = f"https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent"

    async def generate(self, prompt: str, system: str = "", json_mode: bool = False) -> str:
        payload: dict[str, Any] = {"contents": [{"parts": [{"text": prompt}]}]}
        if system:
            payload["systemInstruction"] = {"parts": [{"text": system}]}
        if json_mode:
            payload["generationConfig"] = {"responseMimeType": "application/json"}
        data = await _post_json(
            self.url,
            payload=payload,
            params={"key": self.api_key},
            timeout=self.timeout,
        )
        return data["candidates"][0]["content"]["parts"][0]["text"]


class OpenRouterAdapter(LLMAdapter):
    """Secondary cloud failover adapter via OpenRouter OpenAI-compatible endpoint."""

    provider_name = "openrouter"

    def __init__(
        self,
        api_key: str,
        model: str = "google/gemini-2.5-flash",
        timeout: float = 45.0,
    ) -> None:
        self.api_key = api_key
        self.model = model
        self.timeout = timeout
        self.url = "https://openrouter.ai/api/v1/chat/completions"

    async def generate(self, prompt: str, system: str = "", json_mode: bool = False) -> str:
        messages: list[dict[str, str]] = []
        if system:
            messages.append({"role": "system", "content": system})
        messages.append({"role": "user", "content": prompt})
        payload: dict[str, Any] = {"model": self.model, "messages": messages}
        if json_mode:
            payload["response_format"] = {"type": "json_object"}
        data = await _post_json(
            self.url,
            payload=payload,
            headers={"Authorization": f"Bearer {self.api_key}"},
            timeout=self.timeout,
        )
        return data["choices"][0]["message"]["content"]


class OllamaAdapter(LLMAdapter):
    """Offline local LLM adapter via Ollama HTTP API."""

    provider_name = "ollama"

    def __init__(
        self,
        base_url: str = "http://127.0.0.1:11434",
        model: str = "qwen2.5:3b",
        timeout: float = 60.0,
    ) -> None:
        self.base_url = base_url.rstrip("/")
        self.model = model
        self.timeout = timeout
        self.url = f"{self.base_url}/api/generate"

    async def generate(self, prompt: str, system: str = "", json_mode: bool = False) -> str:
        payload: dict[str, Any] = {
            "model": self.model,
            "prompt": prompt,
            "stream": False,
        }
        if system:
            payload["system"] = system
        if json_mode:
            payload["format"] = "json"
        data = await _post_json(self.url, payload=payload, timeout=self.timeout)
        return data.get("response", "")


class ResilientLLMAdapter(LLMAdapter):
    """Wraps primary + failover adapters with Semaphore(2), backoff (2s/4s/8s), and metrics."""

    provider_name = "resilient"

    def __init__(
        self,
        chain: list[LLMAdapter],
        max_concurrency: int = 2,
        max_retries: int = 2,
        base_backoff: float = 2.0,
    ) -> None:
        self.chain = chain if chain else [MockAdapter()]
        self.model = self.chain[0].model
        self._sem = asyncio.Semaphore(max(1, max_concurrency))
        self.max_retries = max_retries
        self.base_backoff = base_backoff
        self.last_provider: str = self.chain[0].provider_name
        self.last_latency_ms: float = 0.0
        self.error_count: int = 0
        self.estimated_tokens_used: int = 0
        self.latency_samples_ms: list[float] = []

    def _estimate_tokens(self, text: str) -> int:
        return max(1, len(text or "") // 4)

    async def generate(self, prompt: str, system: str = "", json_mode: bool = False) -> str:
        async with self._sem:
            last_exc: Exception | None = None
            for adapter in self.chain:
                if isinstance(adapter, MockAdapter):
                    t0 = time.perf_counter()
                    out = await adapter.generate(prompt, system=system, json_mode=json_mode)
                    self._record_call(adapter.provider_name, t0, prompt + system, out)
                    return out

                for attempt in range(self.max_retries + 1):
                    t0 = time.perf_counter()
                    try:
                        out = await adapter.generate(prompt, system=system, json_mode=json_mode)
                        self._record_call(adapter.provider_name, t0, prompt + system, out)
                        return out
                    except Exception as exc:
                        last_exc = exc
                        self.error_count += 1
                        if attempt < self.max_retries:
                            # Exponential backoff: 2s, 4s, 8s...
                            delay = self.base_backoff * (2 ** attempt)
                            await asyncio.sleep(min(delay, 8.0))
            if last_exc:
                # Never leak API keys inside raised errors or fallback logs
                _ = redact_secrets(str(last_exc))
            fallback = MockAdapter()
            t0 = time.perf_counter()
            out = await fallback.generate(prompt, system=system, json_mode=json_mode)
            self._record_call("mock-failover", t0, prompt + system, out)
            return out

    def _record_call(self, provider: str, t0: float, inp: str, out: str) -> None:
        latency = (time.perf_counter() - t0) * 1000.0
        self.last_provider = provider
        self.last_latency_ms = latency
        self.latency_samples_ms.append(latency)
        if len(self.latency_samples_ms) > 100:
            self.latency_samples_ms = self.latency_samples_ms[-100:]
        self.estimated_tokens_used += self._estimate_tokens(inp) + self._estimate_tokens(out)

    def metrics(self) -> dict[str, Any]:
        samples = sorted(self.latency_samples_ms)
        p95 = samples[int(len(samples) * 0.95)] if samples else 0.0
        return {
            "active_provider": self.last_provider,
            "primary_model": self.model,
            "chain": [a.provider_name for a in self.chain],
            "last_latency_ms": round(self.last_latency_ms, 2),
            "p95_latency_ms": round(p95, 2),
            "error_count": self.error_count,
            "estimated_tokens_used": self.estimated_tokens_used,
        }


def build_llm(
    model: str | None = None,
    settings: dict[str, Any] | None = None,
    resilient: bool = True,
) -> LLMAdapter:
    """Build configured LLM adapter chain with graceful offline MockAdapter fallback."""
    cfg = (settings or {}).get("routing", {})
    app_cfg = (settings or {}).get("app", {})
    chosen_model = model or os.getenv("GEMINI_FAST_MODEL") or cfg.get("fast_model", "gemini-2.5-flash")
    timeout = float(cfg.get("request_timeout_seconds", 45.0))
    llm_conc = int(app_cfg.get("llm_concurrency", 2))
    max_retries = int(cfg.get("max_retries", 2))

    chain: list[LLMAdapter] = []
    gemini_key = os.getenv("GEMINI_API_KEY", "").strip()
    if gemini_key:
        chain.append(GeminiAdapter(gemini_key, model=chosen_model, timeout=timeout))

    openrouter_key = os.getenv("OPENROUTER_API_KEY", "").strip()
    if openrouter_key:
        or_model = os.getenv("OPENROUTER_MODEL", f"google/{chosen_model}")
        chain.append(OpenRouterAdapter(openrouter_key, model=or_model, timeout=timeout))

    ollama_url = os.getenv("OLLAMA_BASE_URL", "").strip()
    if ollama_url and cfg.get("default_provider") == "ollama":
        ollama_model = os.getenv("OLLAMA_MODEL") or cfg.get("ollama_model", "qwen2.5:3b")
        chain.insert(0, OllamaAdapter(ollama_url, model=ollama_model, timeout=timeout))

    chain.append(MockAdapter())

    if not resilient:
        return chain[0]
    return ResilientLLMAdapter(chain, max_concurrency=llm_conc, max_retries=max_retries)

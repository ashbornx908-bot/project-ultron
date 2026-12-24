"""Dynamic Query Router with intent cache and daily token budget cap (Part 1, 13, SEC-04)."""

from __future__ import annotations

import os
import re
import time
from collections import OrderedDict
from dataclasses import dataclass
from typing import Any

from core.llm import LLMAdapter, build_llm

_REASONING_KEYWORDS = re.compile(
    r"(?i)\b(code|debug|refactor|algorithm|architecture|theorem|proof|derive|"
    r"calculus|equation|optimize|benchmark|security audit|vulnerability|"
    r"multi[- ]step|plan|design|analyze|implement|compile|sql|regex)\b"
)
_LOCAL_RULES = {
    "ping": "pong — EventBus & core online.",
    "whoami": "ULTRON — modular, approval-based, local-first AI assistant.",
    "help": (
        "Commands: /remember <k> = <v>, /recall <k|query>, /forget <id|key>, "
        "/correct <key> = <new_v>, /export_memory, /swarm <task>, /approvals, "
        "/approve <id>, /deny <id>, /health, /backup, STOP_ALL, /reset, /exit"
    ),
}


@dataclass
class RouteDecision:
    tier: str  # local | fast | reasoning
    model: str
    reason: str
    cached: bool = False
    local_reply: str | None = None


class QueryRouter:
    """Routes simple commands locally, 70%+ routine queries to fast tier, complex to reasoning."""

    def __init__(self, settings: dict[str, Any] | None = None) -> None:
        cfg = (settings or {}).get("routing", {})
        self.fast_model: str = os.getenv("GEMINI_FAST_MODEL") or cfg.get("fast_model", "gemini-2.5-flash")
        self.reasoning_model: str = os.getenv("GEMINI_REASONING_MODEL") or cfg.get("reasoning_model", "gemini-2.5-pro")
        self.cache_size: int = int(cfg.get("intent_cache_size", 128))
        self.daily_token_budget: int = int(
            os.getenv("DAILY_TOKEN_BUDGET") or cfg.get("daily_token_budget", 250000)
        )
        self._cache: OrderedDict[str, RouteDecision] = OrderedDict()
        self._day_bucket: str = time.strftime("%Y-%m-%d")
        self._daily_tokens: int = 0
        self._settings = settings or {}
        self._adapters: dict[str, LLMAdapter] = {}

    def _roll_day(self) -> None:
        today = time.strftime("%Y-%m-%d")
        if today != self._day_bucket:
            self._day_bucket = today
            self._daily_tokens = 0

    def record_tokens(self, tokens: int) -> bool:
        """Record token usage and return True if within daily budget."""
        self._roll_day()
        self._daily_tokens += max(0, tokens)
        return self._daily_tokens <= self.daily_token_budget

    def budget_status(self) -> dict[str, Any]:
        self._roll_day()
        pct = round((self._daily_tokens / max(1, self.daily_token_budget)) * 100.0, 2)
        return {
            "date": self._day_bucket,
            "tokens_used": self._daily_tokens,
            "daily_budget": self.daily_token_budget,
            "percent_used": pct,
            "alert": pct >= 80.0,
            "exceeded": self._daily_tokens >= self.daily_token_budget,
        }

    def route(self, query: str) -> RouteDecision:
        key = (query or "").strip().lower()
        if not key:
            return RouteDecision(tier="local", model="local-rule", reason="empty query", local_reply="Standing by, Boss.")

        if key in self._cache:
            decision = self._cache[key]
            self._cache.move_to_end(key)
            return RouteDecision(
                tier=decision.tier,
                model=decision.model,
                reason=decision.reason,
                cached=True,
                local_reply=decision.local_reply,
            )

        if key in _LOCAL_RULES:
            decision = RouteDecision(
                tier="local",
                model="local-rule",
                reason="matched instant local command rule",
                local_reply=_LOCAL_RULES[key],
            )
        elif _REASONING_KEYWORDS.search(key) or len(key) > 320:
            # Downgrade automatically if daily budget is exhausted (SEC-04)
            if self.budget_status()["exceeded"]:
                decision = RouteDecision(
                    tier="fast",
                    model=self.fast_model,
                    reason="daily token budget reached; downgraded to fast tier",
                )
            else:
                decision = RouteDecision(
                    tier="reasoning",
                    model=self.reasoning_model,
                    reason="complex coding/math/planning intent",
                )
        else:
            decision = RouteDecision(
                tier="fast",
                model=self.fast_model,
                reason="routine conversational/lookup query",
            )

        self._cache[key] = decision
        if len(self._cache) > self.cache_size:
            self._cache.popitem(last=False)
        return decision

    def get_adapter(self, model: str) -> LLMAdapter:
        if model not in self._adapters:
            self._adapters[model] = build_llm(model=model, settings=self._settings, resilient=True)
        return self._adapters[model]

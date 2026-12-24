"""Asynchronous Event Bus — Project Ultron's nervous system (Part 1 & 11)."""

from __future__ import annotations

import asyncio
import time
from collections import defaultdict, deque
from dataclasses import dataclass, field
from typing import Any, Awaitable, Callable

EventHandler = Callable[["Event"], Awaitable[None]]


@dataclass
class Event:
    topic: str
    payload: dict[str, Any] = field(default_factory=dict)
    source: str = "core"
    timestamp: float = field(default_factory=time.time)


class EventBus:
    """Lightweight async pub/sub bus with wildcard support and latency tracking."""

    def __init__(self, history_size: int = 200) -> None:
        self._subs: dict[str, list[EventHandler]] = defaultdict(list)
        self._history: deque[Event] = deque(maxlen=history_size)
        self._last_latency_ms: float = 0.0
        self._published_count: int = 0
        self._error_count: int = 0

    def subscribe(self, topic: str, handler: EventHandler) -> None:
        if handler not in self._subs[topic]:
            self._subs[topic].append(handler)

    def unsubscribe(self, topic: str, handler: EventHandler) -> None:
        if topic in self._subs and handler in self._subs[topic]:
            self._subs[topic].remove(handler)

    async def publish(self, event: Event) -> float:
        """Dispatch event concurrently to topic and wildcard subscribers.

        Returns round-trip dispatch latency in milliseconds.
        """
        t0 = time.perf_counter()
        self._history.append(event)
        self._published_count += 1

        handlers = list(self._subs.get(event.topic, ()))
        if event.topic != "*":
            handlers.extend(self._subs.get("*", ()))

        if handlers:
            tasks = [asyncio.create_task(fn(event)) for fn in handlers]
            results = await asyncio.gather(*tasks, return_exceptions=True)
            for res in results:
                if isinstance(res, Exception):
                    self._error_count += 1

        latency_ms = (time.perf_counter() - t0) * 1000.0
        self._last_latency_ms = latency_ms
        return latency_ms

    async def emit(self, topic: str, payload: dict[str, Any] | None = None, source: str = "core") -> float:
        return await self.publish(Event(topic=topic, payload=payload or {}, source=source))

    def recent_events(self, limit: int = 25, topic: str | None = None) -> list[dict[str, Any]]:
        events = list(self._history)
        if topic:
            events = [e for e in events if e.topic == topic]
        return [
            {
                "topic": e.topic,
                "payload": e.payload,
                "source": e.source,
                "timestamp": e.timestamp,
            }
            for e in events[-limit:]
        ]

    def stats(self) -> dict[str, Any]:
        return {
            "topics": len(self._subs),
            "published": self._published_count,
            "errors": self._error_count,
            "last_latency_ms": round(self._last_latency_ms, 3),
            "history_count": len(self._history),
        }

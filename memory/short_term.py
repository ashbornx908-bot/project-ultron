"""Short-term working memory: bounded deque (18 turns) + active entity tracker (Part 2 & 6)."""

from __future__ import annotations

import re
import time
from collections import deque
from typing import Any


class ShortTermMemory:
    """In-RAM conversation buffer with sliding window and active entity tracking."""

    def __init__(self, max_turns: int = 18) -> None:
        self.max_turns = max_turns
        self._turns: deque[dict[str, Any]] = deque(maxlen=max_turns)
        self.entities: dict[str, str] = {}
        self.scratchpad: list[str] = []

    def add(self, role: str, content: str) -> None:
        self._turns.append({"role": role, "content": content, "ts": time.time()})
        self._track_entities(content)

    def _track_entities(self, text: str) -> None:
        # Lightweight entity extraction for resolving "that file", "it", etc.
        file_match = re.search(r"([a-zA-Z0-9_\-./]+\.(?:py|yaml|json|md|txt|html|ino|db))", text or "")
        if file_match:
            self.entities["last_file"] = file_match.group(1)
        url_match = re.search(r"(https?://\S+)", text or "")
        if url_match:
            self.entities["last_url"] = url_match.group(1).rstrip(".,)")

    def format_context(self, limit: int = 10) -> str:
        lines: list[str] = []
        if self.entities:
            ent_str = ", ".join(f"{k}={v}" for k, v in self.entities.items())
            lines.append(f"[Active Entities] {ent_str}")
        for turn in list(self._turns)[-limit:]:
            lines.append(f"{turn['role'].upper()}: {turn['content']}")
        return "\n".join(lines)

    def turns(self) -> list[dict[str, Any]]:
        return list(self._turns)

    def clear(self) -> None:
        self._turns.clear()
        self.entities.clear()
        self.scratchpad.clear()

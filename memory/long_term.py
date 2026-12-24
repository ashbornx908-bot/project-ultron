"""Long-term episodic memory, semantic knowledge graph, RAG cosine search & immutable audit log.

Exact SQLite schema from Blueprint Part 15 (Page 11):
- memories (id, content, category, embedding, importance, created_at)
- facts (subject, relation, object, updated_at, PRIMARY KEY (subject, relation))
- audit_log (id, agent_id, tool_name, args_summary, approved_by, status, created_at)
Plus tasks table for persistent Phase 8 task queue.

Never embeds passwords, API keys, OTPs, or secrets (Part 6 Privacy First / SEC-02).
"""

from __future__ import annotations

import hashlib
import json
import math
import re
import sqlite3
import time
from pathlib import Path
from typing import Any

from core.config import contains_secret, redact_secrets

_TOKEN_RE = re.compile(r"[a-zA-Z0-9_]+")
_EMBED_DIM = 64


def compute_local_embedding(text: str, dim: int = _EMBED_DIM) -> list[float]:
    """Deterministic zero-dependency normalized feature-hashing embedding for offline RAG."""
    vec = [0.0] * dim
    tokens = _TOKEN_RE.findall((text or "").lower())
    if not tokens:
        return vec
    for tok in tokens:
        digest = hashlib.blake2b(tok.encode("utf-8"), digest_size=8).digest()
        idx = int.from_bytes(digest[:4], "little") % dim
        sign = 1.0 if (digest[4] & 1) == 0 else -1.0
        vec[idx] += sign
    norm = math.sqrt(sum(v * v for v in vec))
    if norm > 0.0:
        vec = [v / norm for v in vec]
    return vec


def cosine_similarity(a: list[float], b: list[float]) -> float:
    """sim(q, m_i) = (q . m_i) / (||q|| * ||m_i||) — Blueprint Part 6."""
    if not a or not b or len(a) != len(b):
        return 0.0
    dot = sum(x * y for x, y in zip(a, b))
    na = math.sqrt(sum(x * x for x in a))
    nb = math.sqrt(sum(y * y for y in b))
    if na == 0.0 or nb == 0.0:
        return 0.0
    return dot / (na * nb)


class MemoryStore:
    """Hybrid SQLite + vector cosine search + semantic triples + append-only audit log."""

    def __init__(self, path: str | Path = "memory/ultron.db") -> None:
        self.path = Path(path)
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self.conn = sqlite3.connect(str(self.path), check_same_thread=False)
        self.conn.row_factory = sqlite3.Row
        self._init_schema()

    def _init_schema(self) -> None:
        self.conn.executescript(
            """
            CREATE TABLE IF NOT EXISTS memories (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                content TEXT NOT NULL,
                category TEXT DEFAULT 'general',
                embedding TEXT,
                importance REAL DEFAULT 0.5,
                created_at REAL NOT NULL
            );

            CREATE TABLE IF NOT EXISTS facts (
                subject TEXT NOT NULL,
                relation TEXT NOT NULL,
                object TEXT NOT NULL,
                updated_at REAL NOT NULL,
                PRIMARY KEY (subject, relation)
            );

            CREATE TABLE IF NOT EXISTS audit_log (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                agent_id TEXT NOT NULL,
                tool_name TEXT NOT NULL,
                args_summary TEXT,
                approved_by TEXT NOT NULL,
                status TEXT NOT NULL,
                created_at REAL NOT NULL
            );

            CREATE TABLE IF NOT EXISTS tasks (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                depends_on TEXT DEFAULT '[]',
                priority TEXT DEFAULT 'normal',
                status TEXT DEFAULT 'pending',
                created_at REAL NOT NULL,
                updated_at REAL NOT NULL
            );
            """
        )
        # Enforce append-only semantics on audit_log via SQLite triggers (Part 5 & 7)
        self.conn.executescript(
            """
            CREATE TRIGGER IF NOT EXISTS prevent_audit_update
            BEFORE UPDATE ON audit_log
            BEGIN
                SELECT RAISE(ABORT, 'audit_log is append-only');
            END;

            CREATE TRIGGER IF NOT EXISTS prevent_audit_delete
            BEFORE DELETE ON audit_log
            BEGIN
                SELECT RAISE(ABORT, 'audit_log is append-only');
            END;
            """
        )
        self.conn.commit()

    # --- Episodic Vector Memory (RAG) ---
    def add_memory(self, content: str, category: str = "general", importance: float = 0.5) -> int:
        if contains_secret(content):
            raise ValueError("Refusing to embed potential secret/credential into vector memory (SEC-02).")
        clean = redact_secrets(content.strip())
        if not clean:
            raise ValueError("Memory content cannot be empty.")
        emb = json.dumps(compute_local_embedding(clean))
        cur = self.conn.execute(
            "INSERT INTO memories (content, category, embedding, importance, created_at) VALUES (?, ?, ?, ?, ?)",
            (clean, category, emb, float(importance), time.time()),
        )
        self.conn.commit()
        return int(cur.lastrowid)

    def search_memories(self, query: str, top_k: int = 5, category: str | None = None) -> list[dict[str, Any]]:
        q_vec = compute_local_embedding(query)
        q_tokens = set(_TOKEN_RE.findall((query or "").lower()))
        if category:
            rows = self.conn.execute(
                "SELECT id, content, category, embedding, importance, created_at FROM memories WHERE category=?",
                (category,),
            ).fetchall()
        else:
            rows = self.conn.execute(
                "SELECT id, content, category, embedding, importance, created_at FROM memories"
            ).fetchall()

        scored: list[dict[str, Any]] = []
        for r in rows:
            emb = json.loads(r["embedding"]) if r["embedding"] else []
            sim = cosine_similarity(q_vec, emb)
            # Small lexical boost for exact keyword overlap
            content_tokens = set(_TOKEN_RE.findall(r["content"].lower()))
            overlap = len(q_tokens & content_tokens) / max(1, len(q_tokens)) if q_tokens else 0.0
            score = (0.75 * sim) + (0.25 * overlap)
            scored.append(
                {
                    "id": r["id"],
                    "content": r["content"],
                    "category": r["category"],
                    "importance": r["importance"],
                    "score": round(score, 4),
                    "created_at": r["created_at"],
                }
            )
        scored.sort(key=lambda x: (x["score"], x["importance"], x["created_at"]), reverse=True)
        return scored[:top_k]

    def forget_memory(self, memory_id: int) -> bool:
        cur = self.conn.execute("DELETE FROM memories WHERE id=?", (int(memory_id),))
        self.conn.commit()
        return cur.rowcount > 0

    def correct_memory(self, memory_id: int, new_content: str) -> bool:
        if contains_secret(new_content):
            raise ValueError("Refusing to store potential secret in memory (SEC-02).")
        clean = redact_secrets(new_content.strip())
        emb = json.dumps(compute_local_embedding(clean))
        cur = self.conn.execute(
            "UPDATE memories SET content=?, embedding=? WHERE id=?",
            (clean, emb, int(memory_id)),
        )
        self.conn.commit()
        return cur.rowcount > 0

    def list_memories(self, limit: int = 50) -> list[dict[str, Any]]:
        rows = self.conn.execute(
            "SELECT id, content, category, importance, created_at FROM memories ORDER BY id DESC LIMIT ?",
            (limit,),
        ).fetchall()
        return [dict(r) for r in rows]

    # --- Semantic Knowledge Graph Triples ---
    def remember_fact(self, subject: str, relation: str, obj: str) -> None:
        if contains_secret(obj):
            raise ValueError("Refusing to store potential secret in facts table (SEC-02).")
        s = subject.strip().lower()
        rel = relation.strip().lower()
        o = redact_secrets(obj.strip())
        self.conn.execute(
            "INSERT OR REPLACE INTO facts (subject, relation, object, updated_at) VALUES (?, ?, ?, ?)",
            (s, rel, o, time.time()),
        )
        self.conn.commit()

    def recall_fact(self, subject: str, relation: str = "is") -> str | None:
        row = self.conn.execute(
            "SELECT object FROM facts WHERE subject=? AND relation=?",
            (subject.strip().lower(), relation.strip().lower()),
        ).fetchone()
        return row["object"] if row else None

    def forget_fact(self, subject: str, relation: str | None = None) -> int:
        if relation:
            cur = self.conn.execute(
                "DELETE FROM facts WHERE subject=? AND relation=?",
                (subject.strip().lower(), relation.strip().lower()),
            )
        else:
            cur = self.conn.execute(
                "DELETE FROM facts WHERE subject=?",
                (subject.strip().lower(),),
            )
        self.conn.commit()
        return cur.rowcount

    def list_facts(self, limit: int = 100) -> list[dict[str, Any]]:
        rows = self.conn.execute(
            "SELECT subject, relation, object, updated_at FROM facts ORDER BY updated_at DESC LIMIT ?",
            (limit,),
        ).fetchall()
        return [dict(r) for r in rows]

    # --- Append-Only Audit Log ---
    def log_audit(
        self,
        agent_id: str,
        tool_name: str,
        args_summary: str,
        approved_by: str,
        status: str,
    ) -> int:
        cur = self.conn.execute(
            "INSERT INTO audit_log (agent_id, tool_name, args_summary, approved_by, status, created_at) "
            "VALUES (?, ?, ?, ?, ?, ?)",
            (agent_id, tool_name, redact_secrets(args_summary)[:300], approved_by, status, time.time()),
        )
        self.conn.commit()
        return int(cur.lastrowid)

    def recent_audit(self, limit: int = 50) -> list[dict[str, Any]]:
        rows = self.conn.execute(
            "SELECT id, agent_id, tool_name, args_summary, approved_by, status, created_at "
            "FROM audit_log ORDER BY id DESC LIMIT ?",
            (limit,),
        ).fetchall()
        return [dict(r) for r in rows]

    # --- Persistent Task Queue (Phase 8) ---
    def upsert_task(self, task: dict[str, Any]) -> None:
        now = time.time()
        self.conn.execute(
            "INSERT OR REPLACE INTO tasks (id, title, depends_on, priority, status, created_at, updated_at) "
            "VALUES (?, ?, ?, ?, ?, ?, ?)",
            (
                task["id"],
                task["title"],
                json.dumps(task.get("depends_on", [])),
                task.get("priority", "normal"),
                task.get("status", "pending"),
                now,
                now,
            ),
        )
        self.conn.commit()

    def list_tasks(self) -> list[dict[str, Any]]:
        rows = self.conn.execute("SELECT * FROM tasks ORDER BY updated_at DESC").fetchall()
        return [dict(r) for r in rows]

    # --- Maintenance, Compression & Privacy Export ---
    def export_memory(self) -> dict[str, Any]:
        return {
            "exported_at": time.time(),
            "facts": self.list_facts(limit=1000),
            "memories": self.list_memories(limit=1000),
            "tasks": self.list_tasks(),
        }

    def nightly_compress_and_vacuum(self, max_raw_logs: int = 200) -> dict[str, Any]:
        """Compress old low-importance memories into concise summary and VACUUM DB (Part 6 & 13)."""
        rows = self.conn.execute(
            "SELECT id, content FROM memories WHERE importance < 0.6 ORDER BY created_at ASC"
        ).fetchall()
        compressed = 0
        if len(rows) > max_raw_logs:
            batch = rows[: len(rows) - max_raw_logs]
            snippets = [r["content"][:80] for r in batch[-5:]]
            summary = "Daily compressed digest: " + " | ".join(snippets)
            self.add_memory(summary, category="digest", importance=0.8)
            ids = [r["id"] for r in batch]
            self.conn.executemany("DELETE FROM memories WHERE id=?", [(i,) for i in ids])
            self.conn.commit()
            compressed = len(ids)
        self.conn.execute("VACUUM")
        return {"compressed_count": compressed, "vacuum": "ok"}

    def close(self) -> None:
        self.conn.close()

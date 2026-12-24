"""Configuration loader, .env reader, and secret redaction (SEC-02).

Includes stdlib fallbacks for python-dotenv and PyYAML so Project Ultron runs
cleanly even on minimal Termux or fresh Python 3.12 environments.
"""

from __future__ import annotations

import os
import re
from pathlib import Path
from typing import Any

BASE_DIR = Path(__file__).resolve().parent.parent
DEFAULT_CONFIG_PATH = BASE_DIR / "config" / "settings.yaml"
DEFAULT_PERSONA_PATH = BASE_DIR / "config" / "persona_ultron.txt"
DEFAULT_ENV_PATH = BASE_DIR / ".env"

_SECRET_PATTERNS = [
    re.compile(r"AIza[0-9A-Za-z\-_]{20,}"),
    re.compile(r"sk-[0-9A-Za-z\-_]{16,}"),
    re.compile(r"ghp_[0-9A-Za-z]{20,}"),
    re.compile(r"(?i)(api[_-]?key|token|secret|password|passphrase)\s*[:=]\s*['\"]?([^\s'\",;]{6,})"),
]


def load_env_file(env_path: Path | None = None) -> int:
    """Load key=value pairs from .env without overriding existing env vars."""
    path = env_path or DEFAULT_ENV_PATH
    if not path.exists():
        return 0

    try:
        from dotenv import load_dotenv  # type: ignore

        load_dotenv(dotenv_path=path, override=False)
        return 1
    except ImportError:
        pass

    count = 0
    for raw_line in path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, val = line.split("=", 1)
        key = key.strip()
        val = val.strip().strip('"').strip("'")
        if key and key not in os.environ:
            os.environ[key] = val
            count += 1
    return count


def _parse_scalar(val: str) -> Any:
    val = val.strip()
    if not val:
        return ""
    if val.lower() == "true":
        return True
    if val.lower() == "false":
        return False
    if val.lower() in ("null", "none", "~"):
        return None
    if (val.startswith('"') and val.endswith('"')) or (
        val.startswith("'") and val.endswith("'")
    ):
        return val[1:-1]
    try:
        return int(val)
    except ValueError:
        pass
    try:
        return float(val)
    except ValueError:
        pass
    return val


def _simple_yaml_load(text: str) -> dict[str, Any]:
    """Minimal indentation-based YAML subset parser for settings.yaml fallback."""
    root: dict[str, Any] = {}
    stack: list[tuple[int, Any]] = [(-1, root)]

    for raw_line in text.splitlines():
        stripped = raw_line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        indent = len(raw_line) - len(raw_line.lstrip(" "))

        while len(stack) > 1 and indent <= stack[-1][0]:
            stack.pop()

        parent = stack[-1][1]
        if stripped.startswith("- "):
            item = _parse_scalar(stripped[2:])
            if isinstance(parent, list):
                parent.append(item)
            continue

        if ":" in stripped:
            key, rest = stripped.split(":", 1)
            key = key.strip()
            rest = rest.strip()
            if rest == "":
                # Peek ahead logic handled lazily: create dict, swap to list if next is "- "
                container: Any = {}
                parent[key] = container
                stack.append((indent, container))
            else:
                parent[key] = _parse_scalar(rest)

    # Convert dict placeholders whose children became nothing? (Handle lists via second pass below)
    return _fix_yaml_lists(text, root)


def _fix_yaml_lists(text: str, _ignored: dict[str, Any]) -> dict[str, Any]:
    """Clean two-pass parser supporting nested dicts and scalar lists."""
    lines: list[tuple[int, str]] = []
    for raw in text.splitlines():
        s = raw.strip()
        if not s or s.startswith("#"):
            continue
        lines.append((len(raw) - len(raw.lstrip(" ")), s))

    def parse_block(idx: int, min_indent: int) -> tuple[Any, int]:
        if idx >= len(lines):
            return {}, idx
        if lines[idx][1].startswith("- "):
            arr: list[Any] = []
            while idx < len(lines) and lines[idx][0] >= min_indent and lines[idx][1].startswith("- "):
                arr.append(_parse_scalar(lines[idx][1][2:]))
                idx += 1
            return arr, idx

        obj: dict[str, Any] = {}
        while idx < len(lines) and lines[idx][0] >= min_indent:
            ind, s = lines[idx]
            if ind > min_indent:
                break
            if ":" not in s:
                idx += 1
                continue
            key, rest = s.split(":", 1)
            key = key.strip()
            rest = rest.strip()
            idx += 1
            if rest == "":
                if idx < len(lines) and lines[idx][0] > ind:
                    val, idx = parse_block(idx, lines[idx][0])
                    obj[key] = val
                else:
                    obj[key] = {}
            else:
                obj[key] = _parse_scalar(rest)
        return obj, idx

    parsed, _ = parse_block(0, 0)
    return parsed if isinstance(parsed, dict) else {}


def load_settings(config_path: Path | None = None) -> dict[str, Any]:
    """Load settings.yaml with safe PyYAML or stdlib fallback."""
    load_env_file()
    path = config_path or DEFAULT_CONFIG_PATH
    if not path.exists():
        return {}
    raw = path.read_text(encoding="utf-8")
    try:
        import yaml  # type: ignore

        data = yaml.safe_load(raw)
        return data if isinstance(data, dict) else {}
    except ImportError:
        return _simple_yaml_load(raw)


def load_persona(persona_path: Path | None = None) -> str:
    path = persona_path or DEFAULT_PERSONA_PATH
    if path.exists():
        return path.read_text(encoding="utf-8").strip()
    return "You are ULTRON, a concise, safety-bounded local-first AI assistant."


def is_serverless() -> bool:
    """Return True when running inside a read-only serverless environment like Vercel."""
    return bool(os.getenv("VERCEL") or os.getenv("AWS_LAMBDA_FUNCTION_NAME"))


def resolve_path(rel_or_abs: str | Path) -> Path:
    p = Path(rel_or_abs)
    return p if p.is_absolute() else (BASE_DIR / p).resolve()


def resolve_runtime_path(rel_or_abs: str | Path) -> Path:
    """Resolve writable runtime paths (SQLite DB, workspace) to /tmp on serverless hosts."""
    p = Path(rel_or_abs)
    if p.is_absolute():
        return p
    if is_serverless():
        return (Path("/tmp/project-ultron") / p).resolve()
    return (BASE_DIR / p).resolve()


def get_env_secret_values() -> list[str]:
    """Collect active secret values from env so logs can redact exact matches."""
    names = (
        "GEMINI_API_KEY",
        "OPENROUTER_API_KEY",
        "ULTRON_API_TOKEN",
        "ULTRON_BACKUP_PASSPHRASE",
        "HOME_ASSISTANT_TOKEN",
    )
    vals: list[str] = []
    for name in names:
        v = os.getenv(name, "").strip()
        if len(v) >= 6:
            vals.append(v)
    return vals


def redact_secrets(text: str) -> str:
    """Redact API keys, tokens, and secret assignments from logs/errors/memory."""
    if not text:
        return text
    out = text
    for secret in get_env_secret_values():
        if secret in out:
            out = out.replace(secret, "[REDACTED]")
    for pat in _SECRET_PATTERNS:
        if pat.groups >= 2:
            out = pat.sub(lambda m: f"{m.group(1)}=[REDACTED]", out)
        else:
            out = pat.sub("[REDACTED]", out)
    return out


def contains_secret(text: str) -> bool:
    """Return True if text appears to contain a secret credential or OTP."""
    if not text:
        return False
    for secret in get_env_secret_values():
        if secret in text:
            return True
    for pat in _SECRET_PATTERNS:
        if pat.search(text):
            return True
    return False

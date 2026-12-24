# Project Ultron — Ultimate AI System (2026 Blueprint 0–100%)

A modular, approval-based, local-first AI assistant implementing all 15 engineering parts of **Project Ultron: The Ultimate AI System (0–100% Blueprint)** using verified real-world technologies and strict human-in-the-loop safety.

## Quickstart

```bash
cd project-ultron
cp .env.example .env          # Optional: add GEMINI_API_KEY (runs cleanly in offline mock mode without it)
python3 main.py --healthcheck # Verify EventBus (<5ms), SafetyGate, Memory, Plugins, Swarm
python3 tests/test_core.py    # Run full functional + security QA suite
python3 main.py --chat        # Launch interactive terminal REPL
python3 main.py --serve       # Launch Red Reactor Orb HUD + FastAPI/WebSocket server on 127.0.0.1:8765
```

> **Note:** Core modules include stdlib fallbacks for `python-dotenv`, `pyyaml`, and `httpx`, so Project Ultron runs immediately even on minimal Termux/Python 3.12 environments.

## Deploy on Vercel

This repository ships ready for Vercel Python Serverless (`vercel.json` + `api/index.py`):

[![Deploy with Vercel](https://vercel.com/button)](https://vercel.com/new/clone?repository-url=https%3A%2F%2Fgithub.com%2Fashbornx908-bot%2Fproject-ultron&envDescription=Optional%20API%20keys%20(works%20in%20offline%20mock%20mode%20without%20them)&env=GEMINI_API_KEY)

- Optional environment variable: `GEMINI_API_KEY` (works cleanly in offline mock mode if omitted)
- In serverless mode (`VERCEL=1`), SQLite memory and workspace files automatically use `/tmp/project-ultron/` (ephemeral per warm container) and the HUD runs cleanly over REST without WebSockets.

## Architecture Map

| Subsystem | Files | Purpose |
| --- | --- | --- |
| **Config & Secrets** | `config/settings.yaml`, `config/persona_ultron.txt`, `core/config.py` | `.env`/YAML loading, `redact_secrets()` & secret blocking (SEC-02) |
| **Event Bus** | `core/event_bus.py` | Async pub/sub nervous system with latency metrics & history |
| **LLM Engine & Router** | `core/llm.py`, `core/router.py` | `GeminiAdapter`, `OpenRouterAdapter`, `OllamaAdapter`, `MockAdapter`, `Semaphore(2)`, exponential backoff, failover, intent cache, daily token budget (SEC-04) |
| **Reasoning & Planner** | `core/planner.py` | Bounded ReAct loop (`max_steps=6`), JSON fence stripper + retry, critic pass, Task DAG decomposition |
| **Safety & Governance** | `core/safety.py` | Deterministic Tier 1/2/3 policy, shell allowlist/blocklist, `<external_data>` XML prompt-injection wrapper (SEC-01), `ApprovalManager` (SEC-06), `STOP_ALL` kill-switch (SEC-08) |
| **Memory & Backups** | `memory/short_term.py`, `memory/long_term.py`, `memory/backup.py` | 18-turn deque + entity tracker, exact blueprint SQLite schema (`memories`, `facts`, `audit_log` append-only triggers, `tasks`), cosine vector RAG, nightly compress + `VACUUM`, AES-256-GCM encrypted backup/restore (SEC-07) |
| **Perception** | `perception/audio_in.py`, `perception/vision_in.py` | Energy VAD (700ms hangover, 220ms barge-in), STT adapter, consent speaker ID, 1024px image resize, OCR wrapped in `<external_data>` |
| **Actuation & Plugins** | `actuation/safe_math.py`, `actuation/tools.py`, `actuation/voice_out.py`, `actuation/android_bridge.py` | Appendix A.2 AST math, 10 standardized JSON-manifest plugins (Appendix F), clause-by-clause TTS + FFmpeg Ultron filter, Termux/MacroDroid/Home Assistant/MQTT bridges |
| **Swarm Intelligence** | `swarm/coordinator.py`, `swarm/workers.py` | `PRIME` coordinator + parallel `SENTRY-RESEARCH`, `SENTRY-CODE`, `SENTRY-SEC`, `SENTRY-WATCH` with timeouts |
| **HUD & Server** | `hud/orb.html`, `server.py` | Single-file zero-dependency Red Reactor Orb HUD (standalone & live WS/REST API with optional Bearer token) |
| **Robotics (Optional)** | `hardware/esp32_controller.ino`, `hardware/BOM_AND_WIRING.md` | ESP32 DevKit V1 pan-tilt servos, WS2812B 12-LED ring, soft bounds, hardware E-stop |
| **QA & Tests** | `tests/test_core.py` | Appendix I smoke tests + SEC-01..SEC-08 security & regression suite |

## Daily Command Cheat Sheet

| Action | Command |
| --- | --- |
| Healthcheck | `python3 main.py --healthcheck` |
| Interactive chat | `python3 main.py --chat` |
| HUD + API Server | `python3 main.py --serve` |
| Run Swarm | `python3 main.py --swarm "audit system status"` |
| Decompose Goal DAG | `python3 main.py --decompose "gather docs and then write tests"` |
| Encrypted Backup | `ULTRON_BACKUP_PASSPHRASE=yourpass python3 main.py --backup` |
| Restore Backup | `ULTRON_BACKUP_PASSPHRASE=yourpass python3 main.py --restore memory/backups/<file>.ubk` |
| Export Memory | `python3 main.py --export-memory` |
| Run Test Suite | `python3 tests/test_core.py` |
| Android Wake-Lock | `termux-wake-lock` |
| Emergency Stop | Type `STOP_ALL`, click HUD button, or `pkill -f "project-ultron"` |

## Security Checklist (OWASP LLM Alignment)

- **SEC-01 Prompt Injection:** Untrusted web/OCR text wrapped inside `<external_data>` XML tags; closing tag breakouts neutralized; Tier 3 tools blocked during research turns.
- **SEC-02 Secret Exposure:** `.env` gitignored; keys redacted from logs/errors and blocked from vector memory.
- **SEC-03 Privilege Escalation:** No root/sudo; deterministic shell allowlist/blocklist + operator chaining rejection in `core/safety.py`.
- **SEC-04 Runaway Loop / Cost:** Hard `max_steps=6` cap on ReAct loops and daily token budget tracker with auto-downgrade.
- **SEC-05 Unchecked Code Exec:** Isolated Python subprocess (`-I`, stripped env, timeout cap).
- **SEC-06 Unauthorized Actions:** Tier 3 tools strictly pause for human approval via `ApprovalManager`.
- **SEC-07 Data Loss:** AES-256-GCM + PBKDF2-SHA256 encrypted backups with SHA-256 verification and safe restore.
- **SEC-08 Loss of Control:** Always-available `STOP_ALL` kill-switch cancelling tasks, terminating subprocesses, stopping voice, and resetting servos to safe neutral.

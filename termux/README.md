# Project Ultron — Termux Zero-Laptop Companion Daemon

Run the cold movie-style `ULTRON-PRIME` daemon with 4 `SENTRY` sub-agents, `edge-tts` metallic voice filter, MacroDroid webhooks, and `SENTRY-WATCH` low-battery monitoring directly inside **Termux** on Android.

## One-Time Setup
```bash
pkg update && pkg upgrade -y
pkg install python git curl ffmpeg termux-api -y
python -m venv .venv
source .venv/bin/activate
pip install httpx pyyaml edge-tts
cp .env.example .env
chmod 600 .env
# Edit .env with your own GEMINI_API_KEY and MacroDroid webhook URL (never commit .env!)
```

## Launch & Kill-Switch
```bash
termux-wake-lock
export $(grep -v '^#' .env | xargs)
python ultron_daemon.py
```
- Inside prompt: type `STOP_ALL` (or `exit`).
- From another Termux tab: `pkill -f ultron_daemon.py && termux-wake-unlock`.
- Set **Unrestricted** battery mode for **Termux**, **Termux:API**, and **MacroDroid**.

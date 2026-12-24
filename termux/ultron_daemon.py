"""Always-on Termux Android daemon: SENTRY-WATCH battery watchdog + MacroDroid webhook + live Gemini CLI."""

import asyncio
import json
import os
import subprocess
import httpx
from core.persona import SENTRY_ROLES, ULTRON_SYSTEM_PROMPT
from core.safety import SafetyGate
from core.voice import speak

safety = SafetyGate()


def get_battery_status() -> dict:
    try:
        out = subprocess.check_output(["termux-battery-status"], timeout=5)
        return json.loads(out.decode())
    except Exception:
        return {"percentage": -1, "status": "UNKNOWN"}


async def notify_macrodroid(event_name: str, payload: str = "") -> None:
    url = os.getenv("MACRODROID_WEBHOOK_URL", "").strip()
    if not url or not safety.check(f"webhook:{event_name}", risk_tier="low"):
        return
    try:
        async with httpx.AsyncClient(timeout=8) as client:
            await client.get(url, params={"event": event_name, "msg": payload})
    except Exception as exc:
        print(f"[SENTRY-WATCH] Webhook failed: {exc}")


async def query_gemini(prompt: str, sentry_role: str = "") -> str:
    api_key = os.getenv("GEMINI_API_KEY", "").strip()
    if not api_key:
        return "GEMINI_API_KEY not set in environment (.env). Offline commands: status, STOP_ALL, exit."
    model = os.getenv("ULTRON_FAST_MODEL", "gemini-2.5-flash").strip() or "gemini-2.5-flash"
    sys_text = ULTRON_SYSTEM_PROMPT
    if sentry_role and sentry_role in SENTRY_ROLES:
        sys_text += f"\nActive Role: {sentry_role} — {SENTRY_ROLES[sentry_role]}"

    url = f"https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent"
    payload = {
        "systemInstruction": {"parts": [{"text": sys_text}]},
        "contents": [{"role": "user", "parts": [{"text": prompt}]}],
    }
    try:
        async with httpx.AsyncClient(timeout=30) as client:
            resp = await client.post(url, params={"key": api_key}, json=payload)
            resp.raise_for_status()
            data = resp.json()
            return data["candidates"][0]["content"]["parts"][0]["text"].strip()
    except Exception as exc:
        return f"Gemini request failed: {exc}"


async def sentry_watch_loop() -> None:
    while not safety.stop_event.is_set():
        bat = get_battery_status()
        pct = bat.get("percentage", -1)
        if 0 < pct <= 20 and bat.get("status") != "CHARGING":
            alert = f"Boss, power reserves are down to {pct} percent. Connect charger."
            print(f"[SENTRY-WATCH] {alert}")
            await speak(alert)
            await notify_macrodroid("low_battery", str(pct))
        try:
            await asyncio.wait_for(safety.stop_event.wait(), timeout=300)
        except asyncio.TimeoutError:
            pass


async def main() -> None:
    print("[ULTRON-PRIME] Online. Commands: status | /sentry <research|code|sec|watch> <task> | STOP_ALL | exit")
    watch_task = asyncio.create_task(sentry_watch_loop())
    await speak("Ultron online. Systems nominal, Boss.")

    loop = asyncio.get_running_loop()
    while not safety.stop_event.is_set():
        cmd = (await loop.run_in_executor(None, input, "\nBOSS > ")).strip()
        if not cmd:
            continue
        if cmd.upper() == "STOP_ALL":
            safety.trigger_stop_all()
            break
        if cmd.lower() in ("exit", "quit"):
            safety.trigger_stop_all()
            break
        if cmd.lower() == "status":
            bat = get_battery_status()
            reply = f"Power at {bat.get('percentage', '?')} percent. Status: {bat.get('status', 'UNKNOWN')}."
            print(f"ULTRON > {reply}")
            await speak(reply)
            continue

        role = ""
        prompt = cmd
        if cmd.lower().startswith("/sentry "):
            parts = cmd.split(" ", 2)
            if len(parts) >= 3:
                role = f"SENTRY-{parts[1].upper()}"
                prompt = parts[2]
        reply = await query_gemini(prompt, sentry_role=role)
        print(f"ULTRON{(' [' + role + ']') if role else ''} > {reply}")
        await speak(reply[:280])

    watch_task.cancel()


if __name__ == "__main__":
    asyncio.run(main())

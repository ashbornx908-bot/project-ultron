"""Device, Android (Termux:API / MacroDroid), Smart Home & Robotics Bridges (Part 4 & 9)."""

from __future__ import annotations

import json
import os
import shutil
import subprocess
import urllib.request
from typing import Any

from core.safety import SafetyGate, is_safe_cmd


class AndroidBridge:
    """Safe no-root Android bridge via Termux:API and MacroDroid webhooks."""

    def __init__(self, safety_gate: SafetyGate) -> None:
        self.safety_gate = safety_gate
        self.webhook_url = os.getenv("MACRODROID_WEBHOOK_URL", "").strip()

    def run_allowlisted(self, command: str) -> dict[str, Any]:
        ok, reason = is_safe_cmd(command)
        if not ok:
            return {"ok": False, "error": reason}
        binary = command.strip().split()[0]
        if not shutil.which(binary):
            return {
                "ok": False,
                "error": f"Command '{binary}' is allowlisted but not installed on this host.",
                "allowlist_status": reason,
            }
        proc = subprocess.Popen(
            command.strip().split(),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        self.safety_gate.kill_switch.register_process(proc)
        try:
            stdout, stderr = proc.communicate(timeout=10.0)
            return {
                "ok": proc.returncode == 0,
                "stdout": stdout.strip()[:2000],
                "stderr": stderr.strip()[:500],
                "returncode": proc.returncode,
            }
        except subprocess.TimeoutExpired:
            proc.terminate()
            return {"ok": False, "error": "Command timed out (10s cap)."}
        finally:
            self.safety_gate.kill_switch.unregister_process(proc)

    def trigger_macrodroid(self, action_name: str, payload: dict[str, Any] | None = None) -> dict[str, Any]:
        if not self.webhook_url:
            return {
                "ok": False,
                "error": "MACRODROID_WEBHOOK_URL not configured in .env.",
                "action": action_name,
            }
        url = f"{self.webhook_url.rstrip('/')}/{action_name}"
        data = json.dumps(payload or {}).encode("utf-8")
        req = urllib.request.Request(url, data=data, headers={"Content-Type": "application/json"}, method="POST")
        try:
            with urllib.request.urlopen(req, timeout=10.0) as resp:
                return {"ok": True, "status": resp.status, "body": resp.read().decode("utf-8")[:500]}
        except Exception as exc:
            return {"ok": False, "error": str(exc)}


class SmartHomeBridge:
    """Home Assistant REST API bridge with graceful unconfigured status."""

    def __init__(self) -> None:
        self.base_url = os.getenv("HOME_ASSISTANT_URL", "").strip().rstrip("/")
        self.token = os.getenv("HOME_ASSISTANT_TOKEN", "").strip()

    def call_service(self, domain: str, service: str, entity_id: str) -> dict[str, Any]:
        if not self.base_url or not self.token:
            return {
                "ok": False,
                "simulated": True,
                "note": "HOME_ASSISTANT_URL / HOME_ASSISTANT_TOKEN not set in .env.",
                "would_call": f"{domain}.{service} -> {entity_id}",
            }
        url = f"{self.base_url}/api/services/{domain}/{service}"
        body = json.dumps({"entity_id": entity_id}).encode("utf-8")
        req = urllib.request.Request(
            url,
            data=body,
            headers={"Authorization": f"Bearer {self.token}", "Content-Type": "application/json"},
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=10.0) as resp:
                return {"ok": True, "status": resp.status}
        except Exception as exc:
            return {"ok": False, "error": str(exc)}


class RoboticsBridge:
    """MQTT command bridge with strict servo soft bounds & neutral E-stop reset (Part 9)."""

    def __init__(self, settings: dict[str, Any] | None = None) -> None:
        rcfg = (settings or {}).get("robotics", {})
        self.enabled: bool = bool(rcfg.get("enabled", False))
        self.prefix: str = rcfg.get("mqtt_topic_prefix", "ultron")
        self.pan_min = int(rcfg.get("pan_min_deg", 20))
        self.pan_max = int(rcfg.get("pan_max_deg", 160))
        self.tilt_min = int(rcfg.get("tilt_min_deg", 30))
        self.tilt_max = int(rcfg.get("tilt_max_deg", 150))
        self.neutral_pan = int(rcfg.get("neutral_pan_deg", 90))
        self.neutral_tilt = int(rcfg.get("neutral_tilt_deg", 90))
        self.current_pan = self.neutral_pan
        self.current_tilt = self.neutral_tilt

    def clamp_angles(self, pan: int, tilt: int) -> tuple[int, int]:
        cp = max(self.pan_min, min(self.pan_max, int(pan)))
        ct = max(self.tilt_min, min(self.tilt_max, int(tilt)))
        return cp, ct

    def set_pan_tilt(self, pan: int, tilt: int) -> dict[str, Any]:
        cp, ct = self.clamp_angles(pan, tilt)
        self.current_pan = cp
        self.current_tilt = ct
        return {
            "ok": True,
            "topic": f"{self.prefix}/servo",
            "payload": {"pan": cp, "tilt": ct},
            "hardware_enabled": self.enabled,
            "clamped": (cp != pan or ct != tilt),
        }

    def reset_safe_neutral(self) -> dict[str, Any]:
        """Called automatically by KillSwitch STOP_ALL hook."""
        return self.set_pan_tilt(self.neutral_pan, self.neutral_tilt)

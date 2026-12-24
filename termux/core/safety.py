"""Safety gate, tiered risk approval, audit log, and instant STOP_ALL kill-switch."""

import asyncio
from datetime import datetime


class SafetyGate:
    def __init__(self):
        self.stop_event = asyncio.Event()
        self.audit_log = []

    def check(self, action_name: str, risk_tier: str = "low") -> bool:
        ts = datetime.now().strftime("%Y-%m-%d %H:%M:%S")
        if self.stop_event.is_set():
            self.audit_log.append(f"[{ts}] BLOCKED (STOP_ALL): {action_name}")
            return False
        if risk_tier.lower() in ("medium", "high"):
            msg = f"[{ts}] [PENDING_APPROVAL] {action_name} (risk={risk_tier})"
            print(msg)
            self.audit_log.append(msg)
            return False
        self.audit_log.append(f"[{ts}] APPROVED: {action_name}")
        return True

    def trigger_stop_all(self):
        self.stop_event.set()
        print("[ULTRON-PRIME] STOP_ALL engaged. All autonomous tasks halted.")

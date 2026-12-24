"""Simple persona-free scheduled reminder loop for Termux (Normal Automation Guide §04)."""

import time
from datetime import datetime

SCHEDULE = {
    "07:00": "Good morning! Check today's tasks and battery.",
    "18:00": "Study session starting now.",
    "22:00": "Wrap up work and charge the phone.",
}


def check_reminders(schedule: dict) -> None:
    now = datetime.now().strftime("%H:%M")
    if now in schedule:
        print(f"[REMINDER {now}] {schedule[now]}")


if __name__ == "__main__":
    print("Simple reminder loop started. Press Ctrl+C to stop.")
    while True:
        check_reminders(SCHEDULE)
        time.sleep(60)

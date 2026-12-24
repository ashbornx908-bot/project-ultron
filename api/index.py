"""Vercel Python Serverless entrypoint for Project Ultron (FastAPI + Red Reactor Orb HUD)."""

from __future__ import annotations

import os
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

os.environ.setdefault("VERCEL", "1")

from server import create_app

app = create_app()

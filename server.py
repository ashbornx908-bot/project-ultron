"""FastAPI + WebSocket Bridge serving the Red Reactor Orb HUD and Ultron REST API."""

from __future__ import annotations

import os
from pathlib import Path
from typing import Any

from fastapi import Depends, FastAPI, Header, HTTPException, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse, HTMLResponse
from pydantic import BaseModel

from main import UltronSystem

HUD_PATH = Path(__file__).resolve().parent / "hud" / "orb.html"


class ChatPayload(BaseModel):
    message: str


class SwarmPayload(BaseModel):
    goal: str
    command: str = ""


class ApprovalDecisionPayload(BaseModel):
    approved: bool
    actor: str = "operator"


class MemoryPayload(BaseModel):
    content: str
    category: str = "general"
    importance: float = 0.6


def _require_bearer(authorization: str | None = Header(default=None)) -> None:
    """Enforce scoped Bearer token if ULTRON_API_TOKEN is set in .env (Part 7)."""
    expected = os.getenv("ULTRON_API_TOKEN", "").strip()
    if not expected:
        return
    if not authorization or authorization.strip() != f"Bearer {expected}":
        raise HTTPException(status_code=401, detail="Invalid or missing Bearer token.")


def create_app(ultron: UltronSystem | None = None) -> FastAPI:
    system = ultron or UltronSystem()
    app = FastAPI(title="Project Ultron API", version="1.0.0")
    clients: set[WebSocket] = set()

    async def _broadcast(event: Any) -> None:
        dead: list[WebSocket] = []
        payload = {"topic": event.topic, "payload": event.payload, "timestamp": event.timestamp}
        for ws in list(clients):
            try:
                await ws.send_json(payload)
            except Exception:
                dead.append(ws)
        for ws in dead:
            clients.discard(ws)

    system.bus.subscribe("state.change", _broadcast)

    @app.get("/", response_class=HTMLResponse)
    async def serve_hud():
        if HUD_PATH.exists():
            return FileResponse(str(HUD_PATH))
        return HTMLResponse("<h1>Ultron HUD missing</h1>", status_code=404)

    @app.get("/api/health")
    async def health():
        return await system.healthcheck()

    @app.post("/api/chat", dependencies=[Depends(_require_bearer)])
    async def chat(body: ChatPayload):
        return await system.handle_message(body.message)

    @app.post("/api/swarm", dependencies=[Depends(_require_bearer)])
    async def run_swarm(body: SwarmPayload):
        await system.set_state("thinking", f"Swarm: {body.goal[:40]}")
        res = await system.swarm.run_goal(body.goal, command_to_check=body.command)
        await system.set_state("idle")
        return res

    @app.get("/api/plugins", dependencies=[Depends(_require_bearer)])
    async def plugins():
        return {"plugins": system.tools.manifests()}

    @app.get("/api/memory", dependencies=[Depends(_require_bearer)])
    async def memory_list():
        return system.memory.export_memory()

    @app.post("/api/memory", dependencies=[Depends(_require_bearer)])
    async def memory_add(body: MemoryPayload):
        try:
            mid = system.memory.add_memory(body.content, category=body.category, importance=body.importance)
            return {"ok": True, "id": mid}
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc))

    @app.delete("/api/memory/{memory_id}", dependencies=[Depends(_require_bearer)])
    async def memory_delete(memory_id: int):
        ok = system.memory.forget_memory(memory_id)
        return {"ok": ok, "id": memory_id}

    @app.get("/api/audit", dependencies=[Depends(_require_bearer)])
    async def audit():
        return {"entries": system.memory.recent_audit(limit=50)}

    @app.get("/api/approvals", dependencies=[Depends(_require_bearer)])
    async def approvals():
        return {"pending": system.safety_gate.approvals.pending()}

    @app.post("/api/approvals/{request_id}", dependencies=[Depends(_require_bearer)])
    async def resolve_approval(request_id: str, body: ApprovalDecisionPayload):
        req = system.safety_gate.approvals.resolve(request_id, approved=body.approved, actor=body.actor)
        if not req:
            raise HTTPException(status_code=404, detail="Pending approval not found.")
        system.memory.log_audit(body.actor, req.tool_name, req.args_summary, body.actor, req.status)
        return req.to_dict()

    @app.post("/api/stop_all", dependencies=[Depends(_require_bearer)])
    async def stop_all():
        return await system.stop_all("HUD STOP_ALL button")

    @app.post("/api/reset", dependencies=[Depends(_require_bearer)])
    async def reset():
        return await system.reset_kill_switch()

    @app.websocket("/ws")
    async def websocket_endpoint(ws: WebSocket):
        await ws.accept()
        clients.add(ws)
        try:
            await ws.send_json({"topic": "state.change", "payload": {"state": system.state}})
            while True:
                data = await ws.receive_text()
                if data.strip().upper() == "STOP_ALL":
                    res = await system.stop_all("WebSocket STOP_ALL")
                    await ws.send_json({"topic": "kill_switch", "payload": res})
        except WebSocketDisconnect:
            clients.discard(ws)

    return app

"""Сервер «Умный транспорт — Чебоксары».
Запуск: python server.py   (SOURCE=demo по умолчанию, SOURCE=buscheb для реального)
Источник опрашивается один раз для всех клиентов; позиции хранятся в памяти.
"""
import asyncio
import os
import time
from contextlib import asynccontextmanager
from datetime import datetime, timezone
from pathlib import Path

import uvicorn
from fastapi import FastAPI
from fastapi.responses import FileResponse
from fastapi.staticfiles import StaticFiles

from sources import BuschebSource, DemoSource, SourceError

POLL_SECONDS = float(os.getenv("POLL_SECONDS", "10"))
SOURCE = os.getenv("SOURCE", "buscheb").lower()
source = DemoSource() if SOURCE == "demo" else BuschebSource()

state = {"vehicles": [], "routes": [], "last_success": None, "last_error": None}


def iso(ts: float) -> str:
    return datetime.fromtimestamp(ts, timezone.utc).isoformat(timespec="seconds")


async def poll_loop():
    while True:
        try:
            # Источник отвечает медленно и ходит в сеть блокирующе — уводим в поток,
            # иначе на время запроса зависают и /api/status, и отдача страницы.
            if not state["routes"]:
                state["routes"] = [r.__dict__ for r in await asyncio.to_thread(source.routes)]
            items = await asyncio.to_thread(source.fetch)
            received = time.time()
            for v in items:
                v.setdefault("direction", None)
                v.setdefault("source_timestamp", None)
                v["received_at"] = iso(received)
            state["vehicles"] = items
            state["last_success"] = received
            state["last_error"] = None
        except SourceError as e:
            state["last_error"] = str(e)
        except Exception as e:  # сеть, разбор и т.п.: не роняем сервер
            state["last_error"] = f"{type(e).__name__}: {e}"
        await asyncio.sleep(POLL_SECONDS)


@asynccontextmanager
async def lifespan(_: FastAPI):
    task = asyncio.create_task(poll_loop())
    yield
    task.cancel()


app = FastAPI(title="Умный транспорт — Чебоксары", lifespan=lifespan)


@app.get("/api/routes")
async def api_routes():
    return state["routes"]


@app.get("/api/vehicles")
async def api_vehicles(route_id: str | None = None):
    items = state["vehicles"]
    if route_id:
        items = [v for v in items if v["route_id"] == route_id]
    return items


@app.get("/api/status")
async def api_status():
    ok = state["last_success"]
    return {
        "source": source.name,
        "is_demo": source.is_demo,
        "poll_seconds": POLL_SECONDS,
        "last_success": iso(ok) if ok else None,
        "data_age_s": round(time.time() - ok, 1) if ok else None,
        "last_error": state["last_error"],
        "vehicle_count": len(state["vehicles"]),
    }


STATIC = Path(__file__).parent / "static"
app.mount("/static", StaticFiles(directory=STATIC), name="static")


@app.get("/")
async def index():
    return FileResponse(STATIC / "index.html")


if __name__ == "__main__":
    # 0.0.0.0: сервер доступен телефону в той же Wi-Fi сети
    uvicorn.run(app, host="0.0.0.0", port=int(os.getenv("PORT", "8000")))

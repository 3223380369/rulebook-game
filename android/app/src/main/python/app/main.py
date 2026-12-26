"""《守则》FastAPI 服务端：提供游戏 API、模型管理 API 并托管前端静态资源。"""
from __future__ import annotations

import asyncio
from pathlib import Path

from fastapi import FastAPI, Body
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, JSONResponse
from fastapi.staticfiles import StaticFiles

from app.config import STATIC_DIR, DEFAULT_PORT, load_models_config, save_models_config, USER_MODELS_JSON, USER_DATA_DIR
from app.engine.scenarios import SCENARIOS
from app.engine.game import Game
from app.ai.director import Director
from app.ai.provider import probe_provider, probe_slots
from app.models.manager import engine_overview, run_auto_setup

VERSION = "1.3.0"

CONFIG = load_models_config()
DIRECTOR = Director(CONFIG)
GAMES: dict[str, Game] = {}

app = FastAPI(title="诡夜守则 · 规则怪谈多模型游戏", version=VERSION)
app.add_middleware(
    CORSMiddleware, allow_origins=["*"], allow_credentials=False,
    allow_methods=["*"], allow_headers=["*"],
)
app.mount("/static", StaticFiles(directory=str(STATIC_DIR)), name="static")


@app.get("/")
async def index():
    return FileResponse(str(STATIC_DIR / "index.html"))


@app.get("/favicon.ico")
async def favicon_ico():
    from fastapi import HTTPException
    p = STATIC_DIR / "favicon.ico"
    if not p.exists():
        raise HTTPException(status_code=404)
    return FileResponse(str(p), media_type="image/x-icon")


@app.get("/favicon.png")
async def favicon_png():
    from fastapi import HTTPException
    p = STATIC_DIR / "favicon.png"
    if not p.exists():
        raise HTTPException(status_code=404)
    return FileResponse(str(p), media_type="image/png")


@app.get("/api/health")
async def health():
    return {"ok": True, "version": VERSION, "port": DEFAULT_PORT}


@app.get("/api/templates")
async def templates():
    return {"templates": SCENARIOS}


@app.get("/api/models")
async def get_models():
    probes = await probe_slots(CONFIG)
    return {
        "config": CONFIG,
        "probes": probes,
        "overview": await engine_overview(CONFIG),
        "user_config_path": str(USER_MODELS_JSON),
    }


@app.put("/api/models")
async def update_models(payload: dict = Body(...)):
    if "slots" in payload:
        for k, v in payload["slots"].items():
            if k in CONFIG["slots"] and isinstance(v, dict):
                CONFIG["slots"][k].update(v)
    for key in ("ollama_url", "timeout_seconds", "llamacpp"):
        if key in payload:
            if isinstance(payload[key], dict) and isinstance(CONFIG.get(key), dict):
                CONFIG[key].update(payload[key])
            else:
                CONFIG[key] = payload[key]
    save_models_config(CONFIG)
    return {"ok": True}


@app.post("/api/models/preset")
async def apply_preset(payload: dict = Body(...)):
    name = payload.get("name", "quick_dual_model")
    preset = CONFIG.get("presets", {}).get(name)
    if name == "quick_dual_model":
        assign = preset["assignment"] if preset else {}
        for s, m in assign.items():
            if s not in CONFIG["slots"]:
                continue
            CONFIG["slots"][s]["model"] = m
            # 同步 GGUF 仓库映射，避免 llama.cpp 模式下拿错权重
            if m.startswith("qwen2.5:3b"):
                CONFIG["slots"][s].update({"gguf_repo": "Qwen/Qwen2.5-3B-Instruct-GGUF",
                                           "gguf_file": "qwen2.5-3b-instruct-q4_k_m.gguf"})
            elif m.startswith("qwen2.5:1.5b"):
                CONFIG["slots"][s].update({"gguf_repo": "Qwen/Qwen2.5-1.5B-Instruct-GGUF",
                                           "gguf_file": "qwen2.5-1.5b-instruct-q4_k_m.gguf"})
    save_models_config(CONFIG)
    return {"ok": True, "config": CONFIG}


@app.post("/api/models/connect-local-engine")
def connect_local_engine_ep(payload: dict = Body(...)):
    from .ai.provider import connect_openai_engine
    res = connect_openai_engine(CONFIG, payload.get("base_url", ""), payload.get("api_key", ""))
    if not res.get("ok"):
        return JSONResponse({"error": res["error"]}, status_code=400)
    save_models_config(CONFIG)
    return res


@app.post("/api/models/offline-mode")
async def set_offline_mode(payload: dict = Body(...)):
    offline = bool(payload.get("offline", True))
    for sc in CONFIG["slots"].values():
        sc["provider"] = "mock" if offline else payload.get("provider", "ollama")
    save_models_config(CONFIG)
    return {"ok": True, "provider": "mock" if offline else payload.get("provider", "ollama")}


@app.post("/api/models/setup")
async def start_setup(payload: dict = Body(...)):
    provider = payload.get("provider", "ollama")
    mode = payload.get("mode", "quick")
    # 若当前是离线 mock 模式，切回对应 provider
    for sc in CONFIG["slots"].values():
        if sc.get("provider") == "mock":
            sc["provider"] = provider
    asyncio.create_task(run_auto_setup(CONFIG, mode, provider))
    return {"ok": True}


@app.post("/api/game/new")
async def new_game(req: dict = Body(...)):
    g = Game(req, CONFIG, DIRECTOR)
    GAMES[g.id] = g
    # 仅保留最近 20 局，避免长期挂机占用内存
    if len(GAMES) > 20:
        oldest = sorted(GAMES.values(), key=lambda x: x.seed)[:5]
        for o in oldest:
            GAMES.pop(o.id, None)
    return g.to_public()


@app.get("/api/game/{gid}")
async def get_game(gid: str):
    g = GAMES.get(gid)
    if not g:
        return JSONResponse({"error": "游戏不存在或已清理"}, status_code=404)
    return g.to_public()


@app.post("/api/game/{gid}/action")
async def game_action(gid: str, payload: dict = Body(...)):
    g = GAMES.get(gid)
    if not g:
        return JSONResponse({"error": "游戏不存在"}, status_code=404)
    res = await g.handle(payload)
    if isinstance(res, dict) and res.get("error") and len(res) == 1:
        return JSONResponse(res, status_code=400)
    return res

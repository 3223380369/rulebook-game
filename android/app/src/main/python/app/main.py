"""《守则》FastAPI 服务端：提供游戏 API、模型管理 API 并托管前端静态资源。"""
from __future__ import annotations

import asyncio
import secrets
import threading
import time
import urllib.parse
from pathlib import Path

from fastapi import FastAPI, Body, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, JSONResponse
from fastapi.staticfiles import StaticFiles
from starlette.middleware.base import BaseHTTPMiddleware

from app.config import (STATIC_DIR, DEFAULT_PORT, DEFAULT_HOST, LAN_MODE, API_TOKEN,
                        CORS_ORIGINS, load_models_config, save_models_config,
                        USER_MODELS_JSON, USER_DATA_DIR)
from app.engine.scenarios import SCENARIOS
from app.engine.game import Game
from app.ai.director import Director
from app.ai.provider import chat_once, probe_provider, probe_slots
from app.models.manager import engine_overview, run_auto_setup

VERSION = "1.3.0"

CONFIG = load_models_config()
DIRECTOR = Director(CONFIG)
GAMES: dict[str, Game] = {}
CONFIG_LOCK = threading.RLock()      # CONFIG 被同步端点、异步端点与后台部署任务共享写入
SETUP_TASKS: dict[str, asyncio.Task] = {}  # 保存强引用防 GC，同时按 provider+mode 去重

app = FastAPI(title="诡夜守则 · 规则怪谈多模型游戏", version=VERSION)


async def token_guard(request, call_next):
    """局域网模式下所有 /api/ 接口（除 health 探针）必须携带访问令牌。"""
    path = request.url.path
    # /v1/ 是给安卓「连接电脑游玩」用的 OpenAI 兼容代理，与 /api/ 同样需要鉴权
    guarded = path.startswith("/api/") or path.startswith("/v1/")
    if API_TOKEN and guarded and path != "/api/health":
        supplied = request.headers.get("x-rulebook-token", "")
        auth = request.headers.get("authorization", "")
        if auth.lower().startswith("bearer "):
            supplied = auth[7:].strip()
        if not secrets.compare_digest(supplied, API_TOKEN):
            return JSONResponse(
                {"error": "需要访问令牌：请在启动窗口查看 Token，用带 ?token= 的地址打开，或设置请求头 X-Rulebook-Token"},
                status_code=401,
            )
    return await call_next(request)


# 先注册 token 守卫（内层），再注册 CORS（外层），保证 401 响应也能带上正确的跨域头
app.add_middleware(BaseHTTPMiddleware, dispatch=token_guard)
app.add_middleware(
    CORSMiddleware, allow_origins=CORS_ORIGINS, allow_credentials=False,
    allow_methods=["*"], allow_headers=["*", "X-Rulebook-Token", "Authorization"],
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
    return {"ok": True, "version": VERSION, "port": DEFAULT_PORT,
            "lan_mode": LAN_MODE, "auth_required": bool(API_TOKEN)}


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
    with CONFIG_LOCK:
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
    with CONFIG_LOCK:
        return _apply_preset_locked(payload)


def _apply_preset_locked(payload: dict) -> dict:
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
    with CONFIG_LOCK:
        res = connect_openai_engine(CONFIG, payload.get("base_url", ""), payload.get("api_key", ""))
        if not res.get("ok"):
            return JSONResponse({"error": res["error"]}, status_code=400)
        save_models_config(CONFIG)
    return res


@app.post("/api/models/offline-mode")
async def set_offline_mode(payload: dict = Body(...)):
    offline = bool(payload.get("offline", True))
    with CONFIG_LOCK:
        for sc in CONFIG["slots"].values():
            sc["provider"] = "mock" if offline else payload.get("provider", "ollama")
        save_models_config(CONFIG)
    return {"ok": True, "provider": "mock" if offline else payload.get("provider", "ollama")}


@app.post("/api/models/setup")
async def start_setup(payload: dict = Body(...)):
    provider = payload.get("provider", "ollama")
    mode = payload.get("mode", "quick")
    key = f"{provider}:{mode}"
    prev = SETUP_TASKS.get(key)
    if prev is not None and not prev.done():
        return {"ok": True, "already_running": True}
    with CONFIG_LOCK:
        # 若当前是离线 mock 模式，切回对应 provider
        for sc in CONFIG["slots"].values():
            if sc.get("provider") == "mock":
                sc["provider"] = provider
    task = asyncio.create_task(run_auto_setup(CONFIG, mode, provider))
    SETUP_TASKS[key] = task
    return {"ok": True}


@app.post("/api/game/new")
async def new_game(req: dict = Body(...)):
    g = Game(req, CONFIG, DIRECTOR)
    GAMES[g.id] = g
    # 仅保留最近 20 局，避免长期挂机占用内存
    if len(GAMES) > 20:
        # dict 插入序即创建序；seed 是随机数，不能当年龄用
        oldest_ids = list(GAMES.keys())[:5]
        for oid in oldest_ids:
            GAMES.pop(oid, None)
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

# ---------- OpenAI 兼容代理（安卓「连接电脑游玩」模式） ----------
# 安卓侧把所有角色槽位设成 provider=openai、base_url=<PC>/v1，因此 PC 端必须提供
# /v1/models 与 /v1/chat/completions，否则请求 404 后被静默降级成离线人格。

def _self_referential(sc: dict) -> bool:
    """防止代理选中一个又指回本服务的 openai 槽位造成 HTTP 无限递归。"""
    if sc.get("provider") not in ("openai", "llamacpp"):
        return False
    base = sc.get("base_url") or ""
    if not base:
        return True  # 无地址时 chat_once 会自己兜底，交给代理只会绕回本机
    try:
        u = urllib.parse.urlparse(base if "://" in base else "http://" + base)
        return (u.port or 80) == DEFAULT_PORT and u.path.rstrip("/").endswith("/v1")
    except Exception:  # noqa: BLE001
        return False


def _proxy_slot(model_name: str) -> dict | None:
    """按 model 字段挑槽位：槽位名 > 已配置模型名 > 第一个可用真实后端。"""
    with CONFIG_LOCK:
        slots = dict(CONFIG.get("slots", {}))
    if model_name in slots and not _self_referential(slots[model_name]):
        return slots[model_name]
    for sc in slots.values():
        if sc.get("model") == model_name and not _self_referential(sc):
            return sc
    for sc in slots.values():
        if sc.get("provider") not in ("mock", "", None) and not _self_referential(sc):
            return sc
    return None


def _v1_error(msg: str, status: int = 503) -> JSONResponse:
    return JSONResponse({"error": {"message": msg, "type": "engine_unavailable"}}, status_code=status)


@app.get("/v1/models")
async def v1_models():
    with CONFIG_LOCK:
        slots = dict(CONFIG.get("slots", {}))
    data = []
    for name, sc in slots.items():
        if sc.get("provider") in ("mock", "", None) or _self_referential(sc):
            continue
        mid = sc.get("model") or name
        data.append({"id": mid, "object": "model", "owned_by": "rulebook-pc", "slot": name})
        data.append({"id": name, "object": "model", "owned_by": "rulebook-pc", "slot": name})
    # 至少给一个占位，避免某些客户端把空列表当作"引擎未加载模型"
    if not data:
        data.append({"id": "offline-persona", "object": "model", "owned_by": "rulebook-pc", "slot": ""})
    return {"object": "list", "data": data}


@app.post("/v1/chat/completions")
async def v1_chat_completions(request: Request):
    try:
        body = await request.json()
    except Exception:  # noqa: BLE001
        return _v1_error("请求体不是合法 JSON", 400)
    msgs = [{"role": str(m.get("role", "user")), "content": str(m.get("content", ""))}
            for m in (body.get("messages") or []) if isinstance(m, dict)]
    if not msgs:
        return _v1_error("messages 不能为空", 400)
    model_name = str(body.get("model") or "")
    sc = _proxy_slot(model_name)
    if sc is None:
        return _v1_error("电脑端当前没有可用的真实模型槽位（全是离线人格），请在模型面板先部署模型")
    # 用副本覆盖采样参数，绝不改全局 CONFIG
    slot_cfg = dict(sc)
    try:
        if body.get("temperature") is not None:
            slot_cfg["temperature"] = float(body["temperature"])
        if body.get("max_tokens") is not None:
            slot_cfg["max_tokens"] = max(16, min(2048, int(body["max_tokens"])))
    except (TypeError, ValueError):
        return _v1_error("temperature / max_tokens 参数非法", 400)
    try:
        txt, tag = await chat_once(slot_cfg, msgs, CONFIG)
    except Exception as e:  # noqa: BLE001
        # 让安卓侧捕获异常后落回离线人格，而不是把游戏卡死
        return _v1_error(f"电脑端推理失败：{(str(e).strip() or type(e).__name__)[:120]}")
    now = int(time.time())
    return {
        "id": f"chatcmpl-{now}", "object": "chat.completion", "created": now,
        "model": model_name or tag,
        "choices": [{"index": 0, "finish_reason": "stop",
                     "message": {"role": "assistant", "content": txt}}],
        "usage": {"prompt_tokens": 0, "completion_tokens": 0, "total_tokens": 0},
    }


"""统一模型调用层：支持 Ollama、OpenAI 兼容接口（PocketPal / MobiInfer / llama.cpp server / LM Studio）与离线 Mock。

外部 OpenAI 兼容引擎对接要点（来自 PocketPal / MobiInfer 源码审计）：
- PocketPal 本地服务 MAX_ADMITTED_REQUESTS=2，第 3 个并发直接返回 503 server_busy，不排队；
- 原版 PocketPal 本地 API 需 Plus 解锁，未加载模型或 Auto Offload 时返回 503 no_model，/v1/models 返回空 data；
- PocketPal 单条请求 max_tokens 上限 2048；支持 chat_template_kwargs.enable_thinking=False；
- 因此本模块对每个 base_url 用独立信号量限制并发 + 503/429 指数退避重试，避免静默掉回离线假人格。
"""
from __future__ import annotations

import asyncio
import json
import random
import re
import threading
import time
import urllib.parse
import urllib.request
from typing import Any

THINK_RE = re.compile(r"<think>.*?</think>", re.S | re.I)
UNCLOSED_THINK_RE = re.compile(r"<think>.*", re.S | re.I)

# base_url -> 信号量与并发上限配置（threading.BoundedSemaphore 与事件循环无关，兼容 Android 每请求独立 asyncio.run）
_LIMITERS: dict[str, threading.BoundedSemaphore] = {}
_LIMITER_COUNTS: dict[str, int] = {}
_LIMITERS_LOCK = threading.Lock()


def clean_text(text: str) -> str:
    text = THINK_RE.sub("", text or "")
    text = UNCLOSED_THINK_RE.sub("", text)
    text = text.replace("<|im_start|>", "").replace("<|im_end|>", "")
    text = text.replace("<|eot_id|>", "").replace("<|endoftext|>", "")
    text = re.sub(r"^\s*(assistant|助手|回复)\s*[:：]\s*", "", text.strip(), flags=re.I)
    return text.strip()


class LLMError(Exception):
    pass


def _get_limiter(base: str, conc: int) -> threading.BoundedSemaphore:
    key = base.rstrip("/")
    with _LIMITERS_LOCK:
        sem = _LIMITERS.get(key)
        if sem is None or _LIMITER_COUNTS.get(key) != conc:
            sem = threading.BoundedSemaphore(max(1, conc))
            _LIMITERS[key] = sem
            _LIMITER_COUNTS[key] = conc
        return sem


async def _acquire_async(sem: threading.BoundedSemaphore) -> None:
    while not sem.acquire(blocking=False):
        await asyncio.sleep(0.05)


def normalize_openai_base(raw: str) -> str:
    """把用户输入统一成 OpenAI base_url（带 /v1）：支持填 http://127.0.0.1:8080 或 .../v1。"""
    u = (raw or "").strip().rstrip("/")
    if not u:
        u = "http://127.0.0.1:8080"
    if not u.startswith(("http://", "https://")):
        u = "http://" + u
    parsed = urllib.parse.urlparse(u)
    path = parsed.path.rstrip("/")
    if not path:
        u = u + "/v1"
    elif not path.endswith("/v1") and not path.endswith("/v1/chat/completions"):
        # 若用户误填到 /chat/completions 结尾，剥掉后缀
        if path.endswith("/chat/completions"):
            u = urllib.parse.urlunparse(parsed._replace(path=path[: -len("/chat/completions")]))
        else:
            u = u + "/v1"
    else:
        if path.endswith("/chat/completions"):
            u = urllib.parse.urlunparse(parsed._replace(path=path[: -len("/chat/completions")]))
        else:
            u = urllib.parse.urlunparse(parsed._replace(path=path))
    return u.rstrip("/")


def _http_probe_models(base: str, api_key: str, timeout: float = 4.0) -> tuple[bool, list[dict], str, str]:
    """纯标准库请求 GET {base}/models，返回 (ok, models, owned_by, error_detail)。"""
    hdrs = {"User-Agent": "Rulebook-Engine/1.3"}
    if api_key:
        hdrs["Authorization"] = f"Bearer {api_key}"
    try:
        req = urllib.request.Request(base.rstrip("/") + "/models", headers=hdrs)
        with urllib.request.urlopen(req, timeout=timeout) as r:
            body = json.loads(r.read().decode("utf-8") or "{}")
        items = body.get("data") or []
        owned_by = ""
        if items and isinstance(items[0], dict):
            owned_by = str(items[0].get("owned_by") or "")
        return True, items if isinstance(items, list) else [], owned_by, ""
    except Exception as e:  # noqa: BLE001
        code = getattr(e, "code", None)
        detail = f"HTTP {code}" if code else f"{type(e).__name__}: {e}"
        return False, [], "", detail


async def chat_once(slot_cfg: dict, messages: list[dict], global_cfg: dict) -> tuple[str, str]:
    """返回 (回复文本, 实际使用的模型标签)。失败抛 LLMError。"""
    provider = slot_cfg.get("provider", "ollama")
    timeout = float(global_cfg.get("timeout_seconds", 60))
    temp = float(slot_cfg.get("temperature", 0.8))
    max_tokens = int(slot_cfg.get("max_tokens", 200))
    model = slot_cfg.get("model", "local")

    if provider == "android_local":
        try:
            from app.android_bridge import chat_with_local_model
            txt = chat_with_local_model(slot_cfg, messages, max_tokens, temp)
            return clean_text(txt), f"手机本地/{slot_cfg.get('gguf_file', model)}"
        except Exception as e:  # noqa: BLE001
            raise LLMError(f"android_local: {e}") from e

    import httpx

    if provider == "ollama":
        base = (slot_cfg.get("base_url") or global_cfg.get("ollama_url", "http://127.0.0.1:11434")).rstrip("/")
        async with httpx.AsyncClient(timeout=httpx.Timeout(max(timeout, 60.0), connect=4.0)) as client:
            try:
                r = await client.post(f"{base}/api/chat", json={
                    "model": model, "messages": messages, "stream": False,
                    "options": {"temperature": temp, "num_predict": max_tokens, "num_ctx": 4096},
                })
                r.raise_for_status()
                txt = r.json().get("message", {}).get("content", "")
                return clean_text(txt), f"ollama/{model}"
            except Exception as e:  # noqa: BLE001
                raise LLMError(f"ollama {type(e).__name__}: {str(e)[:120]}") from e

    if provider in ("openai", "llamacpp"):
        base = (slot_cfg.get("base_url") or "http://127.0.0.1:11501/v1").rstrip("/")
        headers = {"User-Agent": "Rulebook-Engine/1.3"}
        if slot_cfg.get("api_key"):
            headers["Authorization"] = f"Bearer {slot_cfg['api_key']}"

        # 单模型本机引擎并发过高只会互相抢 CPU/触发 server_busy；PocketPal 限制在途 <=2，默认保守串行（conc=1）
        conc = int(global_cfg.get("external_concurrency", 1) or 1)
        if slot_cfg.get("concurrency"):
            conc = int(slot_cfg["concurrency"])
        conc = max(1, min(4, conc))
        sem = _get_limiter(base, conc)

        body = {
            "model": model, "messages": messages, "temperature": temp,
            "max_tokens": min(max_tokens, 2048), "stream": False,
        }
        if slot_cfg.get("disable_thinking", True):
            body["chat_template_kwargs"] = {"enable_thinking": False}

        last_err = "unknown"
        # 预算放大重试：针对思考链未关死导致 content 为空的情况
        budgets = [body["max_tokens"], min(1024, max(512, body["max_tokens"] * 3))]
        async with httpx.AsyncClient(timeout=httpx.Timeout(max(timeout, 120.0), connect=5.0)) as client:
            for budget in budgets:
                body["max_tokens"] = budget
                await _acquire_async(sem)
                try:
                    max_attempts = 5
                    for attempt in range(max_attempts):
                        try:
                            r = await client.post(f"{base}/chat/completions", headers=headers, json=body)
                            if r.status_code == 400 and "chat_template_kwargs" in body:
                                body.pop("chat_template_kwargs", None)
                                r = await client.post(f"{base}/chat/completions", headers=headers, json=body)
                            if r.status_code in (429, 503) and attempt < max_attempts - 1:
                                ra = r.headers.get("Retry-After")
                                delay = float(ra) if (ra and ra.isdigit()) else (0.7 * (2 ** attempt) + random.uniform(0.1, 0.5))
                                delay = min(delay, 8.0)
                                await asyncio.sleep(delay)
                                continue
                            if r.status_code >= 400:
                                raise LLMError(f"HTTP {r.status_code}: {r.text[:100]}")
                            msg = r.json()["choices"][0].get("message", {}) or {}
                            txt = clean_text(msg.get("content") or "")
                            if not txt and msg.get("reasoning_content"):
                                # 若思考内容里已经写出了台词，剥离标签后再取一次
                                txt = clean_text(str(msg.get("reasoning_content") or ""))
                            if txt:
                                return txt, f"{provider}/{model}"
                            last_err = "模型返回空内容（可能思考链耗尽预算）"
                            break  # 换更大预算再试一次
                        except httpx.HTTPError as he:
                            last_err = f"{type(he).__name__}: {str(he)[:80]}"
                            if attempt < max_attempts - 1:
                                await asyncio.sleep(0.8 * (2 ** attempt) + random.uniform(0.1, 0.4))
                                continue
                            raise LLMError(last_err) from he
                finally:
                    sem.release()
        raise LLMError(last_err)

    if provider == "mock":
        return "", "mock"
    raise LLMError(f"未知 provider: {provider}")


async def probe_provider(slot_cfg: dict, global_cfg: dict) -> dict[str, Any]:
    """探测该模型槽位的服务是否在线、模型是否已拉取（携带 API Key，并识别 PocketPal 空模型列表）。"""
    provider = slot_cfg.get("provider", "ollama")
    model = slot_cfg.get("model", "")
    if provider == "mock":
        return {"status": "mock", "detail": "离线人格模式（无需模型）", "model": "offline-persona"}
    if provider == "android_local":
        try:
            from app.android_bridge import is_local_model_ready
            ok, detail = is_local_model_ready(slot_cfg)
            return {"status": "online" if ok else "offline", "detail": detail, "model": slot_cfg.get("gguf_file", model)}
        except Exception as e:  # noqa: BLE001
            return {"status": "offline", "detail": f"手机模型未就绪：{e}", "model": model}

    import httpx
    try:
        if provider == "ollama":
            base = (slot_cfg.get("base_url") or global_cfg.get("ollama_url", "http://127.0.0.1:11434")).rstrip("/")
            async with httpx.AsyncClient(timeout=3.0) as client:
                r = await client.get(f"{base}/api/tags")
                r.raise_for_status()
                names = [m.get("name", "") for m in r.json().get("models", [])]
                ok = model in names or any(n.split(":")[0] == model.split(":")[0] for n in names)
                return {"status": "online" if ok else "model_missing",
                        "detail": "就绪" if ok else f"Ollama 在线但未拉取 {model}（已自动降级离线人格）", "model": model}
        else:
            base = (slot_cfg.get("base_url") or "http://127.0.0.1:11501/v1").rstrip("/")
            hdrs = {"Authorization": f"Bearer {slot_cfg['api_key']}"} if slot_cfg.get("api_key") else {}
            async with httpx.AsyncClient(timeout=4.0) as client:
                r = await client.get(f"{base}/models", headers=hdrs)
                r.raise_for_status()
                items = r.json().get("data") or []
                if not items:
                    return {"status": "model_missing",
                            "detail": "引擎在线但未加载模型（请在 PocketPal/MobiInfer 先加载模型；PocketPal 建议关闭 Auto Offload）",
                            "model": model}
                return {"status": "online", "detail": f"服务在线（{len(items)} 个模型）", "model": model}
    except httpx.HTTPStatusError as e:
        return {"status": "offline", "detail": f"引擎返回 HTTP {e.response.status_code}（请检查 API Key 或服务状态）", "model": model}
    except Exception as e:  # noqa: BLE001
        return {"status": "offline", "detail": f"连接失败，本局将自动使用离线人格兜底（{type(e).__name__}）", "model": model}


async def probe_slots(cfg: dict) -> dict[str, dict]:
    """按引擎端点去重合并探测：多个角色绑定同一个 PocketPal/MobiInfer 时只发 1 次 /models 请求。"""
    keys = list(cfg["slots"].keys())
    cache: dict[tuple, Any] = {}
    tasks = {}
    for k, sc in cfg["slots"].items():
        prov = sc.get("provider")
        if prov in ("openai", "llamacpp"):
            dk = ("oai", sc.get("base_url", ""), sc.get("api_key", ""))
        elif prov == "ollama":
            dk = ("ollama", sc.get("base_url", cfg.get("ollama_url", "")), sc.get("model", ""))
        else:
            dk = (prov, k, sc.get("gguf_file", ""))
        if dk not in tasks:
            tasks[dk] = probe_provider(sc, cfg)
        cache.setdefault(dk, dk)
    dkeys = list(tasks.keys())
    results = await asyncio.gather(*(tasks[dk] for dk in dkeys))
    by_dk = dict(zip(dkeys, results))
    out = {}
    for k in keys:
        sc = cfg["slots"][k]
        prov = sc.get("provider")
        if prov in ("openai", "llamacpp"):
            dk = ("oai", sc.get("base_url", ""), sc.get("api_key", ""))
        elif prov == "ollama":
            dk = ("ollama", sc.get("base_url", cfg.get("ollama_url", "")), sc.get("model", ""))
        else:
            dk = (prov, k, sc.get("gguf_file", ""))
        out[k] = by_dk[dk]
    return out


def connect_openai_engine(cfg: dict, base_url: str, api_key: str = "") -> dict:
    """连接本机/局域网内的 OpenAI 兼容推理引擎（MobiInfer、PocketPal、llama-server 等）并接管全部槽位。"""
    base = normalize_openai_base(base_url)
    ok, items, owned_by, err = _http_probe_models(base, api_key.strip(), timeout=8.0)
    if not ok:
        return {"ok": False, "error": f"未连上 {base}（{err}）。请先确认该引擎已加载模型并开启「本地 API 服务」（MobiInfer / PocketPal 默认端口均为 8080）；若设了 API Key 请一并填写。注意原版 PocketPal 本地 API 需要 Plus 解锁。"}
    if not items:
        return {"ok": False, "error": f"{base} 服务在线但未加载模型（模型列表为空）：请先在 MobiInfer / PocketPal 里加载模型（PocketPal 若开了 Auto Offload，切后台会自动卸载模型，建议先关闭 Auto Offload）。"}

    model_id = "local"
    for it in items:
        if isinstance(it, dict) and it.get("id"):
            model_id = str(it["id"])
            break

    is_pocketpal = (owned_by.lower() == "pocketpal")
    engine_kind = "pocketpal" if is_pocketpal else "openai"
    cfg["external_engine_kind"] = engine_kind
    cfg["external_concurrency"] = 1  # 单模型串行推理最稳，配合 503 退避彻底避开 PocketPal server_busy
    cfg["timeout_seconds"] = max(float(cfg.get("timeout_seconds", 60)), 120.0)

    for k, sc in cfg["slots"].items():
        sc["provider"] = "openai"
        sc["base_url"] = base
        sc["model"] = model_id
        sc["api_key"] = api_key.strip()
        sc["disable_thinking"] = True
        sc["temperature"] = 0.85 if k != "host" else 0.75
        sc["max_tokens"] = 220 if k != "host" else 260
    return {
        "ok": True, "model_id": model_id, "base_url": base, "engine_kind": engine_kind, "config": cfg,
        "hint": "已按 PocketPal 本地服务限制启用串行推理与 503 退避重试，建议关闭 PocketPal 的 Auto Offload。" if is_pocketpal else "已启用串行推理与繁忙自动重试。",
    }

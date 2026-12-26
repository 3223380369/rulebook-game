"""统一模型调用层：支持 Ollama、OpenAI 兼容接口（llama.cpp server / LM Studio / vLLM）与离线 Mock。"""
from __future__ import annotations

import re
from typing import Any

THINK_RE = re.compile(r"<think>.*?</think>", re.S | re.I)


def clean_text(text: str) -> str:
    text = THINK_RE.sub("", text or "")
    text = text.replace("<|im_start|>", "").replace("<|im_end|>", "")
    text = re.sub(r"^\s*(assistant|助手|回复)\s*[:：]\s*", "", text.strip(), flags=re.I)
    return text.strip()


class LLMError(Exception):
    pass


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
    try:
        async with httpx.AsyncClient(timeout=httpx.Timeout(timeout, connect=4.0)) as client:
            if provider == "ollama":
                base = slot_cfg.get("base_url") or global_cfg.get("ollama_url", "http://127.0.0.1:11434")
                r = await client.post(f"{base.rstrip('/')}/api/chat", json={
                    "model": model, "messages": messages, "stream": False,
                    "options": {"temperature": temp, "num_predict": max_tokens, "num_ctx": 4096},
                })
                r.raise_for_status()
                txt = r.json().get("message", {}).get("content", "")
                return clean_text(txt), f"ollama/{model}"
            elif provider in ("openai", "llamacpp"):
                base = slot_cfg.get("base_url", "http://127.0.0.1:11501/v1")
                headers = {}
                if slot_cfg.get("api_key"):
                    headers["Authorization"] = f"Bearer {slot_cfg['api_key']}"
                body = {
                    "model": model, "messages": messages, "temperature": temp,
                    "max_tokens": max_tokens, "stream": False,
                }
                if slot_cfg.get("disable_thinking"):
                    # PocketPal / llama.cpp 支持关闭思考链，避免 0.6B~4B 模型把输出预算烧在 <think> 上
                    body["chat_template_kwargs"] = {"enable_thinking": False}
                r = await client.post(f"{base.rstrip('/')}/chat/completions", headers=headers, json=body)
                if r.status_code == 400 and "chat_template_kwargs" in body:
                    body.pop("chat_template_kwargs", None)
                    r = await client.post(f"{base.rstrip('/')}/chat/completions", headers=headers, json=body)
                r.raise_for_status()
                txt = r.json()["choices"][0]["message"]["content"]
                return clean_text(txt), f"{provider}/{model}"
            elif provider == "mock":
                return "", "mock"
    except Exception as e:  # noqa: BLE001
        raise LLMError(f"{type(e).__name__}: {e}") from e
    raise LLMError(f"未知 provider: {provider}")


async def probe_provider(slot_cfg: dict, global_cfg: dict) -> dict[str, Any]:
    """探测该模型槽位的服务是否在线、模型是否已拉取。"""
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
        async with httpx.AsyncClient(timeout=3.0) as client:
            if provider == "ollama":
                base = (slot_cfg.get("base_url") or global_cfg.get("ollama_url", "http://127.0.0.1:11434")).rstrip("/")
                r = await client.get(f"{base}/api/tags")
                r.raise_for_status()
                names = [m.get("name", "") for m in r.json().get("models", [])]
                ok = model in names or any(n.split(":")[0] == model.split(":")[0] for n in names)
                return {"status": "online" if ok else "model_missing",
                        "detail": "就绪" if ok else f"Ollama 在线但未拉取 {model}（已自动降级离线人格）", "model": model}
            else:
                base = slot_cfg.get("base_url", "http://127.0.0.1:11501/v1").rstrip("/")
                r = await client.get(f"{base}/models")
                r.raise_for_status()
                return {"status": "online", "detail": "服务在线", "model": model}
    except Exception as e:  # noqa: BLE001
        return {"status": "offline", "detail": f"连接失败，本局将自动使用离线人格兜底（{type(e).__name__}）", "model": model}


def connect_openai_engine(cfg: dict, base_url: str, api_key: str = "") -> dict:
    """连接本机/局域网内的 OpenAI 兼容推理引擎（MobiInfer、PocketPal、llama-server 等）并接管全部槽位。

    纯标准库实现，Android 内置服务端与 PC FastAPI 均可直接调用。
    """
    import json
    import urllib.request

    base = (base_url or "http://127.0.0.1:8080/v1").strip().rstrip("/")
    hdrs = {"User-Agent": "Rulebook-Engine/1.2"}
    if api_key:
        hdrs["Authorization"] = f"Bearer {api_key}"
    model_id = "default"
    try:
        req = urllib.request.Request(base + "/models", headers=hdrs)
        with urllib.request.urlopen(req, timeout=6) as r:
            mj = json.loads(r.read().decode("utf-8"))
        items = mj.get("data") or []
        if items and isinstance(items[0], dict) and items[0].get("id"):
            model_id = str(items[0]["id"])
    except Exception as e:  # noqa: BLE001
        return {"ok": False, "error": f"未连上 {base}（{type(e).__name__}: {e}）。请先确认该引擎已加载模型并开启「本地 API 服务」（MobiInfer / PocketPal 默认端口均为 8080）；若设了 API Key 请一并填写。"}

    for k, sc in cfg["slots"].items():
        sc["provider"] = "openai"
        sc["base_url"] = base
        sc["model"] = model_id
        sc["api_key"] = api_key
        sc["disable_thinking"] = True
        sc["temperature"] = 0.85 if k != "host" else 0.75
        sc["max_tokens"] = 220 if k != "host" else 260
    return {"ok": True, "model_id": model_id, "base_url": base, "config": cfg}

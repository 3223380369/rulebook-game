"""在 Android (Chaquopy) 中调用 Java 原生 llama.cpp 运行时（LocalModelRuntime）的桥接层。"""
from __future__ import annotations

from pathlib import Path

# 手机本地模式解析 GGUF 文件存放目录：优先槽位显式路径，其次环境变量目录
import os


def models_dir() -> Path:
    return Path(os.environ.get("RULEBOOK_MOBILE_MODELS_DIR", "models"))


def resolve_gguf_path(slot_cfg: dict) -> Path:
    fname = slot_cfg.get("gguf_file") or slot_cfg.get("model", "")
    p = Path(fname)
    if p.is_absolute():
        return p
    return models_dir() / fname


def get_runtime():
    from java import jclass  # type: ignore
    return jclass("com.rulebook.game.LocalModelRuntime").getInstance()


def is_local_model_ready(slot_cfg: dict) -> tuple[bool, str]:
    fname = slot_cfg.get("gguf_file") or slot_cfg.get("model", "")
    p = resolve_gguf_path(slot_cfg)
    if p.exists() and p.stat().st_size > 1024 * 1024:
        mb = p.stat().st_size / 1024 / 1024
        try:
            rt = get_runtime()
            speed = str(rt.getLastSpeedText())
            return True, f"已装进手机（{mb:.0f}MB）" + (f" · {speed}" if speed else "")
        except Exception:
            return True, f"模型已下载到手机（{mb:.0f}MB）"
    return False, f"手机本地尚未下载 {fname}（点下方下载按钮即可装进手机）"


def chat_with_local_model(slot_cfg: dict, messages: list[dict], max_tokens: int, temperature: float) -> str:
    p = resolve_gguf_path(slot_cfg)
    if not p.exists():
        raise RuntimeError(f"手机本地未找到模型文件: {p.name}")
    system = "\n".join(str(m.get("content", "")) for m in messages if m.get("role") == "system")
    user_parts = []
    for m in messages:
        role = m.get("role")
        if role == "user":
            user_parts.append(str(m.get("content", "")))
        elif role == "assistant":
            user_parts.append("（对方刚才说：" + str(m.get("content", "")) + "）")
    user = "\n".join(user_parts)[-2600:]  # 控制上下文长度适配手机 2048 上下文
    rt = get_runtime()
    return str(rt.chat(str(p.resolve()), system, user, int(min(max_tokens, 320)), float(temperature)))

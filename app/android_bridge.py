"""在 Android (Chaquopy) 中调用 Java 原生 llama.cpp 运行时（LocalModelRuntime）的桥接层。"""
from __future__ import annotations

import os
from pathlib import Path


def models_dir() -> Path:
    # 绝不默认使用 /tmp：优先 Java 显式注入的环境变量，其次 HOME/models
    home = Path(os.environ.get("HOME") or os.getcwd())
    return Path(os.environ.get("RULEBOOK_MOBILE_MODELS_DIR", str(home / "models")))


def resolve_gguf_path(slot_cfg: dict) -> Path:
    fname = slot_cfg.get("gguf_file") or slot_cfg.get("model", "")
    if fname and not str(fname).endswith(".gguf") and "." not in Path(str(fname)).name:
        # 若用户填了不带扩展名的 GGUF 文件名，补全后缀尝试
        cand = models_dir() / (str(fname) + ".gguf")
        if cand.exists():
            fname = str(fname) + ".gguf"
    p = Path(str(fname))
    if p.is_absolute():
        return p
    return models_dir() / str(fname)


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
    return False, f"手机本地尚未下载 {Path(str(fname)).name}（点下方下载按钮即可装进手机）"


def _compact_user_context(user: str, max_chars: int) -> str:
    """超长上下文压缩：保留开头背景设定与最近发生的事，中间早期流水略去，避免硬切掉关键语境。"""
    if len(user) <= max_chars:
        return user
    head = int(max_chars * 0.28)
    tail = max_chars - head - 40
    return user[:head] + "\n……（中间较早的记录略去）……\n" + user[-tail:]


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
    # n_ctx=2048：中文 1 字约 1~1.3 token，用户内容控制在 ~1350 字以内，system 由 Java/C++ 单独完整保留
    user = _compact_user_context("\n".join(user_parts), 1350)
    rt = get_runtime()
    return str(rt.chat(str(p.resolve()), system, user, int(min(max(max_tokens, 64), 360)), float(temperature)))

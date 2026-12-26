"""全局路径与模型槽位配置管理。

支持两种运行形态：
1. 源码运行：读写项目内 app/models_config.json（或 user_data 覆盖配置）。
2. PyInstaller EXE：可写配置与模型运行时放在 EXE 同级 user_data/ 目录，避免写进只读临时目录。
"""
from __future__ import annotations

import json
import os
import sys
from pathlib import Path

APP_DIR = Path(__file__).resolve().parent
PROJECT_ROOT = APP_DIR.parent


def runtime_base_dir() -> Path:
    if getattr(sys, "frozen", False):
        return Path(sys.executable).resolve().parent
    return PROJECT_ROOT


USER_DATA_DIR = Path(os.environ.get("RULEBOOK_DATA_DIR", runtime_base_dir() / "user_data"))
RUNTIME_DIR = Path(os.environ.get("RULEBOOK_RUNTIME_DIR", USER_DATA_DIR / "runtime"))
STATIC_DIR = Path(os.environ.get("RULEBOOK_STATIC_DIR", APP_DIR / "static"))
DEFAULT_MODELS_JSON = Path(os.environ.get("RULEBOOK_MODELS_JSON", APP_DIR / "models_config.json"))
USER_MODELS_JSON = USER_DATA_DIR / "models_config.json"

DEFAULT_PORT = int(os.environ.get("RULEBOOK_PORT", "8787"))


def load_models_config() -> dict:
    src = USER_MODELS_JSON if USER_MODELS_JSON.exists() else DEFAULT_MODELS_JSON
    with open(src, "r", encoding="utf-8") as f:
        cfg = json.load(f)
    # 环境变量可整体覆盖 provider 模式（ollama / llamacpp / openai / mock）
    forced = os.environ.get("RULEBOOK_PROVIDER")
    if forced:
        for slot in cfg.get("slots", {}).values():
            if slot.get("provider") != "mock" or forced == "mock":
                slot["provider"] = forced
    return cfg


def save_models_config(cfg: dict) -> None:
    USER_DATA_DIR.mkdir(parents=True, exist_ok=True)
    tmp = USER_MODELS_JSON.with_suffix(".json.tmp")
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(cfg, f, ensure_ascii=False, indent=2)
    os.replace(tmp, USER_MODELS_JSON)

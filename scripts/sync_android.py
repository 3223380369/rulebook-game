#!/usr/bin/env python3
"""把主项目的 Python 游戏引擎与前端静态文件同步进 Android 工程内置包中。"""
from __future__ import annotations

import shutil
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
APP_PKG = ROOT / "app"
ANDROID = ROOT / "android"
DST_PY = ANDROID / "app" / "src" / "main" / "python" / "app"
DST_WEB = ANDROID / "app" / "src" / "main" / "assets" / "web"
DST_CFG = ANDROID / "app" / "src" / "main" / "assets"


def main():
    if DST_PY.exists():
        shutil.rmtree(DST_PY)
    shutil.copytree(
        APP_PKG, DST_PY,
        ignore=shutil.ignore_patterns("__pycache__", "static", "*.pyc"),
    )
    DST_WEB.mkdir(parents=True, exist_ok=True)
    for name in ("index.html", "style.css", "game.js"):
        shutil.copy2(APP_PKG / "static" / name, DST_WEB / name)
    shutil.copy2(APP_PKG / "models_config.json", DST_CFG / "models_config.json")

    # Android 打包时排除包内非代码的大 JSON（默认模型配置已放 assets，构建时同步到文件目录）
    cfg_in_pkg = DST_PY / "models_config.json"
    # Chaquopy 打包非 py 文件无问题，保留一份在包内兜底
    _ = cfg_in_pkg
    print(f"[sync] Python engine -> {DST_PY}")
    print(f"[sync] Web assets -> {DST_WEB}")


if __name__ == "__main__":
    main()

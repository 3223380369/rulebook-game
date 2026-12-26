#!/usr/bin/env python3
"""开发/本地运行入口：python run_dev.py"""
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import uvicorn
from app.config import DEFAULT_PORT


def lan_ip() -> str:
    import socket
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:
        return "127.0.0.1"


if __name__ == "__main__":
    print("=" * 60)
    print("  《守则》规则怪谈 · 多本地模型驱动")
    print(f"  本机游玩：http://127.0.0.1:{DEFAULT_PORT}")
    print(f"  局域网/手机 APK 连接地址：http://{lan_ip()}:{DEFAULT_PORT}")
    print("=" * 60)
    uvicorn.run("app.main:app", host="0.0.0.0", port=DEFAULT_PORT, reload=False)

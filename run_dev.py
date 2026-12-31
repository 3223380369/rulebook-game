#!/usr/bin/env python3
"""开发/本地运行入口：python run_dev.py"""
import os
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
if "--lan" in sys.argv:
    os.environ["RULEBOOK_HOST"] = "0.0.0.0"
    sys.argv.remove("--lan")

import uvicorn
from app.config import DEFAULT_PORT, DEFAULT_HOST, API_TOKEN, LAN_MODE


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
    if LAN_MODE:
        print(f"  局域网/手机 APK 连接地址：http://{lan_ip()}:{DEFAULT_PORT}?token={API_TOKEN}")
        print(f"  访问令牌（也可用环境变量 RULEBOOK_TOKEN 固定）：{API_TOKEN}")
        print("  请只在可信网络内开启局域网模式；关闭本窗口即停止服务。")
    else:
        print("  默认仅监听本机 127.0.0.1。需局域网游玩：python run_dev.py --lan")
        print("  （或设置环境变量 RULEBOOK_HOST=0.0.0.0）")
    print("=" * 60)
    sys.stdout.flush()  # 无 tty / 重定向启动时也保证含令牌的横幅先打印
    uvicorn.run("app.main:app", host=DEFAULT_HOST, port=DEFAULT_PORT, reload=False)

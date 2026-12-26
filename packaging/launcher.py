"""PyInstaller 打包后的 EXE 启动器：启动本地服务、打印局域网地址、自动打开浏览器。"""
import os
import socket
import sys
import threading
import time
import webbrowser
from pathlib import Path

# PyInstaller onefile 运行时资源目录
BUNDLE_DIR = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parent.parent))
sys.path.insert(0, str(BUNDLE_DIR))

import uvicorn
from app.config import DEFAULT_PORT


def lan_ip() -> str:
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:
        return "127.0.0.1"


def main():
    port = DEFAULT_PORT
    ip = lan_ip()
    print("\n" + "=" * 64)
    print("  《守则》规则怪谈 · 本地多模型服务端 已启动")
    print(f"  电脑浏览器游玩：http://127.0.0.1:{port}")
    print(f"  安卓 APK / 其他设备（同一 WiFi）连接地址：http://{ip}:{port}")
    print("  提示：首次使用本地真模型，请点击网页右上角「模型部署」一键拉取。")
    print("  关闭本窗口即可停止游戏服务。")
    print("=" * 64 + "\n")

    def open_browser():
        time.sleep(1.5)
        try:
            webbrowser.open(f"http://127.0.0.1:{port}")
        except Exception:
            pass

    threading.Thread(target=open_browser, daemon=True).start()
    uvicorn.run("app.main:app", host="0.0.0.0", port=port, reload=False, log_level="info")


if __name__ == "__main__":
    main()

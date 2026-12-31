"""《诡夜守则》PyInstaller 打包后的 EXE 启动器：启动本地服务、打印局域网地址、自动打开浏览器。"""
import json
import os
import socket
import sys
import threading
import time
import urllib.request
import webbrowser
from pathlib import Path

# PyInstaller onefile 运行时资源目录
BUNDLE_DIR = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parent.parent))
sys.path.insert(0, str(BUNDLE_DIR))

import uvicorn
from app.config import DEFAULT_PORT, DEFAULT_HOST, API_TOKEN, LAN_MODE


def lan_ip() -> str:
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:
        return "127.0.0.1"


def is_our_server(port: int) -> bool:
    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{port}/api/health", timeout=1.5) as r:
            if r.status != 200:
                return False
            obj = json.loads(r.read().decode("utf-8") or "{}")
            return bool(obj.get("ok"))
    except Exception:
        return False


def pick_port(start_port: int) -> tuple[int, bool]:
    """端口已被本游戏占用则直接复用已有实例；被其它程序占用则顺延找空闲端口。"""
    if is_our_server(start_port):
        return start_port, True
    for port in range(start_port, start_port + 12):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                s.bind(("0.0.0.0", port))
                return port, False
            except OSError:
                continue
    return start_port, False


def main():
    if os.name == "nt":
        try:
            import ctypes
            ctypes.windll.kernel32.SetConsoleTitleW("诡夜守则 - 本地多模型服务端")
        except Exception:
            pass

    port, reuse = pick_port(DEFAULT_PORT)
    ip = lan_ip()
    print("\n" + "=" * 68)
    print("  《诡夜守则》规则怪谈 · 本地多模型服务端 已启动")
    if reuse:
        print("  检测到游戏服务已在运行，将直接为你打开游戏页面。")
    print(f"  电脑浏览器游玩：http://127.0.0.1:{port}")
    if LAN_MODE:
        print(f"  安卓 APK / 其他设备（同一 WiFi）连接地址：http://{ip}:{port}?token={API_TOKEN}")
        print(f"  访问令牌：{API_TOKEN}（可用环境变量 RULEBOOK_TOKEN 固定）")
        print("  请只在可信网络内开启局域网模式。")
    else:
        print("  默认仅监听本机 127.0.0.1；需局域网游玩请设置 RULEBOOK_HOST=0.0.0.0")
    print("  提示：首次使用本地真模型，请点击网页右上角「模型部署」一键拉取。")
    print("  关闭本窗口即可停止游戏服务。")
    print("=" * 68 + "\n")

    def open_browser():
        time.sleep(1.5)
        try:
            webbrowser.open(f"http://127.0.0.1:{port}")
        except Exception:
            pass

    threading.Thread(target=open_browser, daemon=True).start()
    if reuse:
        while True:
            time.sleep(3600)
    sys.stdout.flush()  # 无 tty / 重定向启动时也保证含令牌的横幅先打印
    uvicorn.run("app.main:app", host=DEFAULT_HOST, port=port, reload=False, log_level="info")


if __name__ == "__main__":
    main()

"""手机本机离线模式的内置游戏服务端（仅用 Python 标准库，无需 pip 依赖）。

由 Android Chaquopy 在后台线程启动，提供与电脑版 FastAPI 完全一致的 REST API 与网页资源。
游戏引擎直接复用 app.engine.game.Game，大模型推理通过 app.android_bridge 调用手机上的 llama.cpp。
"""
from __future__ import annotations

import asyncio
import json
import mimetypes
import os
import re
import threading
import time
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

# 启动时由 Java 注入三个目录：静态网页目录、用户可写配置目录、手机模型存放目录
STATIC_DIR = Path(os.environ.get("RULEBOOK_STATIC_DIR", "/tmp"))
USER_CFG_JSON = Path(os.environ.get("RULEBOOK_USER_CFG_JSON", "/tmp/models_config.json"))
MODELS_JSON = Path(os.environ.get("RULEBOOK_MODELS_JSON", STATIC_DIR / "models_config.json"))

os.environ["RULEBOOK_MOBILE_MODELS_DIR"] = os.environ.get("RULEBOOK_MOBILE_MODELS_DIR", str(USER_CFG_JSON.parent / "models"))
MODELS_DIR = Path(os.environ["RULEBOOK_MOBILE_MODELS_DIR"])
MODELS_DIR.mkdir(parents=True, exist_ok=True)

from app.engine.scenarios import SCENARIOS
from app.engine.game import Game
from app.ai.director import Director
from app.ai.provider import probe_provider, connect_openai_engine

VERSION = "1.2.0-mobile"


def load_config() -> dict:
    src = USER_CFG_JSON if USER_CFG_JSON.exists() else MODELS_JSON
    with open(src, "r", encoding="utf-8") as f:
        cfg = json.load(f)
    # 手机默认模型名默认对应手机 GGUF 文件名映射
    default_ggufs = {
        "qwen2.5:3b": "qwen2.5-3b-instruct-q4_k_m.gguf",
        "qwen2.5:1.5b": "qwen2.5-1.5b-instruct-q4_k_m.gguf",
        "llama3.2:3b": "qwen2.5-1.5b-instruct-q4_k_m.gguf",
        "gemma2:2b": "qwen2.5-0.5b-instruct-q4_k_m.gguf",
        "deepseek-r1:1.5b": "qwen2.5-0.5b-instruct-q4_k_m.gguf",
    }
    for k, sc in cfg["slots"].items():
        if sc.get("provider") not in ("mock", "android_local"):
            sc["provider"] = "mock" if sc.get("_force_mock") else "android_local"
        if sc.get("provider") == "android_local" and not sc.get("gguf_file"):
            sc["gguf_file"] = default_ggufs.get(sc.get("model"), "qwen2.5-1.5b-instruct-q4_k_m.gguf")
        # 首次未下载任何模型时自动用离线人格，用户点下载后切真模型
        fname = sc.get("gguf_file") or default_ggufs.get(sc.get("model"), "")
        sc["gguf_file"] = fname
        fpath = MODELS_DIR / fname
        if sc["provider"] == "android_local" and not (fpath.exists() and fpath.stat().st_size > 1024 * 1024):
            sc["provider"] = "mock"
    return cfg


CONFIG = load_config()
DIRECTOR = Director(CONFIG)
GAMES: dict[str, Game] = {}
TASKS: dict[str, dict] = {}


def save_config():
    with open(USER_CFG_JSON, "w", encoding="utf-8") as f:
        json.dump(CONFIG, f, ensure_ascii=False, indent=2)


# 手机本机可下载的精选 GGUF 模型池（PocketPal 式小模型池）
PHONE_MODEL_CATALOG = [
    {"gguf_file": "qwen2.5-0.5b-instruct-q4_k_m.gguf", "repo": "Qwen/Qwen2.5-0.5B-Instruct-GGUF",
     "title": "通义千问 Qwen2.5 0.5B（超轻量·约 0.4GB·入门首选）"},
    {"gguf_file": "qwen2.5-1.5b-instruct-q4_k_m.gguf", "repo": "Qwen/Qwen2.5-1.5B-Instruct-GGUF",
     "title": "通义千问 Qwen2.5 1.5B（中文自然·约 1.1GB·推荐主力）"},
    {"gguf_file": "qwen2.5-3b-instruct-q4_k_m.gguf", "repo": "Qwen/Qwen2.5-3B-Instruct-GGUF",
     "title": "通义千问 Qwen2.5 3B（更聪明·约 2.0GB·适合 8GB+ 内存手机）"},
]


def _download_task(mode: str, provider: str = "android_local", selected_files: list | None = None):
    tid = f"phone_dl_{int(time.time())}"
    TASKS[tid] = {"state": "running", "progress": 0, "log": ["开始准备手机本机模型…"], "started": time.time()}
    t = TASKS[tid]

    def log(msg):
        t["log"].append(msg)
        t["log"] = t["log"][-40:]

    try:
        if mode == "quick":
            targets = PHONE_MODEL_CATALOG[:2]  # 0.5B + 1.5B 双模型
        elif mode == "tiny":
            targets = PHONE_MODEL_CATALOG[:1]
        elif mode == "full":
            targets = PHONE_MODEL_CATALOG[:3]
        elif selected_files:
            targets = [c for c in PHONE_MODEL_CATALOG if c["gguf_file"] in selected_files]
        else:
            targets = PHONE_MODEL_CATALOG[:2]

        for item in targets:
            fname = item["gguf_file"]
            dest = MODELS_DIR / fname
            if dest.exists() and dest.stat().st_size > 50 * 1024 * 1024:
                log(f"已有本地模型：{fname}，跳过下载")
                continue
            tmp = dest.with_suffix(".gguf.part")
            urls = [
                f"https://modelscope.cn/models/{item['repo']}/resolve/master/{fname}",
                f"https://hf-mirror.com/{item['repo']}/resolve/main/{fname}",
                f"https://huggingface.co/{item['repo']}/resolve/main/{fname}",
            ]
            ok = False
            url_queue = [u for u in urls for _ in range(2)]  # 每个源重试两次，规避镜像偶发 429
            for url in url_queue:
                try:
                    log(f"下载 {fname}（从 {url.split('/')[2]}）…")
                    pos = tmp.stat().st_size if tmp.exists() else 0
                    headers = {"User-Agent": "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36"}
                    if pos:
                        headers["Range"] = f"bytes={pos}-"
                    req = urllib.request.Request(url, headers=headers)
                    with urllib.request.urlopen(req, timeout=40) as resp, open(tmp, "ab" if pos and resp.status == 206 else "wb") as out:
                        if resp.status != 206:
                            pos = 0
                        total = int(resp.headers.get("Content-Length") or 0) + pos
                        downloaded = pos
                        last_pct = -1
                        while True:
                            chunk = resp.read(1024 * 256)
                            if not chunk:
                                break
                            out.write(chunk)
                            downloaded += len(chunk)
                            if total > 0:
                                pct = int(downloaded * 100 / total)
                                if pct != last_pct:
                                    last_pct = pct
                                    t["progress"] = pct
                                    t["log"][-1] = f"下载 {fname}: {pct}% ({downloaded // 1048576}/{total // 1048576} MB)"
                    tmp.rename(dest)
                    ok = True
                    log(f"{fname} 下载完成！")
                    break
                except Exception as e:  # noqa: BLE001
                    log(f"下载源 {url.split('/')[2]} 暂时受限或中断（{type(e).__name__}），切换线路重试…")
                    time.sleep(3)
            if not ok:
                raise RuntimeError(f"{fname} 下载失败，请检查网络后重试（已下载部分可断点续传）")

        # 把已下载的模型绑定到不同槽位：让不同角色使用不同的本机模型
        have = [c["gguf_file"] for c in PHONE_MODEL_CATALOG if (MODELS_DIR / c["gguf_file"]).exists() and (MODELS_DIR / c["gguf_file"]).stat().st_size > 50 * 1024 * 1024]
        if not have:
            have = [targets[0]["gguf_file"]]
        prefer = have[-1] if len(have) == 1 else None
        keys = list(CONFIG["slots"].keys())
        for i, k in enumerate(keys):
            fname = have[i % len(have)]
            # 主持人与难度推理槽优先用较大的模型
            if prefer is None and k in ("host", "survivor_2") and len(have) >= 2:
                fname = have[-1]
            CONFIG["slots"][k]["provider"] = "android_local" if provider != "mock" else "mock"
            CONFIG["slots"][k]["gguf_file"] = fname
            CONFIG["slots"][k]["model"] = fname.replace(".gguf", "")
        save_config()
        log("全部就绪！所有角色已绑定手机本机模型，开始离线怪谈吧。")
        t["state"] = "done"
        t["progress"] = 100
    except Exception as e:  # noqa: BLE001
        t["state"] = "error"
        log(f"出错：{e}")


def mobile_overview() -> dict:
    downloaded = []
    for f in sorted(MODELS_DIR.glob("*.gguf")):
        if f.stat().st_size > 1024 * 1024:
            downloaded.append({"name": f.name, "mb": round(f.stat().st_size / 1024 / 1024)})
    speed = ""
    try:
        from java import jclass  # type: ignore
        speed = str(jclass("com.rulebook.game.LocalModelRuntime").getInstance().getLastSpeedText())
    except Exception:
        pass
    return {
        "runtime_mode": "android_local",
        "ollama_running": False,
        "ollama_models": [],
        "llama_binary": "内置 llama.cpp 原生引擎（arm64 本机 CPU 推理）",
        "gguf_present": {d["name"]: True for d in downloaded},
        "phone_models_downloaded": downloaded,
        "phone_model_catalog": PHONE_MODEL_CATALOG,
        "phone_speed": speed,
        "running_servers": ["手机本机进程"],
        "tasks": TASKS,
    }


async def probe_all():
    res = await asyncio.gather(*(probe_provider(sc, CONFIG) for sc in CONFIG["slots"].values()))
    return dict(zip(CONFIG["slots"].keys(), res))


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format, *args):  # noqa: A002
        pass

    def _send_json(self, obj, status=200):
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        self.wfile.write(data)

    def _send_file(self, path: Path):
        if not path.exists() or not path.is_file():
            self._send_json({"error": "not found"}, 404)
            return
        data = path.read_bytes()
        ctype = mimetypes.guess_type(str(path))[0] or "application/octet-stream"
        if path.suffix == ".html":
            ctype = "text/html; charset=utf-8"
        elif path.suffix in (".css", ".js"):
            ctype = "text/css; charset=utf-8" if path.suffix == ".css" else "application/javascript; charset=utf-8"
        self.send_response(200)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(data)

    def do_OPTIONS(self):
        self._send_json({"ok": True})

    def do_GET(self):
        path = self.path.split("?")[0]
        try:
            if path in ("/", "/index.html"):
                return self._send_file(STATIC_DIR / "index.html")
            if path.startswith("/static/"):
                safe = Path(path).name
                return self._send_file(STATIC_DIR / safe)
            if path == "/api/health":
                return self._send_json({"ok": True, "version": VERSION, "mode": "android_local"})
            if path == "/api/templates":
                return self._send_json({"templates": SCENARIOS})
            if path == "/api/models":
                probes = asyncio.run(probe_all())
                return self._send_json({
                    "config": CONFIG, "probes": probes, "overview": mobile_overview(),
                    "user_config_path": str(USER_CFG_JSON),
                })
            m = re.match(r"^/api/game/([a-zA-Z0-9]+)$", path)
            if m:
                g = GAMES.get(m.group(1))
                if not g:
                    return self._send_json({"error": "游戏不存在"}, 404)
                return self._send_json(g.to_public())
            self._send_json({"error": "unknown route"}, 404)
        except Exception as e:  # noqa: BLE001
            self._send_json({"error": f"{type(e).__name__}: {e}"}, 500)

    def _body(self) -> dict:
        length = int(self.headers.get("Content-Length", 0) or 0)
        raw = self.rfile.read(length) if length else b"{}"
        try:
            return json.loads(raw.decode("utf-8"))
        except Exception:
            return {}

    def do_PUT(self):
        if self.path.startswith("/api/models"):
            payload = self._body()
            if "slots" in payload:
                for k, v in payload["slots"].items():
                    if k in CONFIG["slots"] and isinstance(v, dict):
                        CONFIG["slots"][k].update(v)
                        # 选了 gguf 文件的槽位若文件存在自动切成 android_local
                        if v.get("gguf_file") and not v.get("provider"):
                            CONFIG["slots"][k]["provider"] = "android_local"
            if "timeout_seconds" in payload:
                CONFIG["timeout_seconds"] = payload["timeout_seconds"]
            save_config()
            return self._send_json({"ok": True})
        self._send_json({"error": "unknown route"}, 404)

    def do_POST(self):
        path = self.path.split("?")[0]
        payload = self._body()
        try:
            if path == "/api/models/preset":
                save_config()
                return self._send_json({"ok": True, "config": CONFIG})
            if path == "/api/models/connect-local-engine":
                res = connect_openai_engine(CONFIG, payload.get("base_url", ""), payload.get("api_key", ""))
                if not res.get("ok"):
                    return self._send_json({"error": res["error"]}, 400)
                save_config()
                return self._send_json(res)

            if path == "/api/models/offline-mode":
                offline = bool(payload.get("offline", True))
                for sc in CONFIG["slots"].values():
                    sc["provider"] = "mock" if offline else "android_local"
                save_config()
                return self._send_json({"ok": True})
            if path == "/api/models/setup":
                mode = payload.get("mode", "quick")
                sel = payload.get("files") or None
                t = threading.Thread(target=_download_task, args=(mode, payload.get("provider", "android_local"), sel), daemon=True)
                t.start()
                return self._send_json({"ok": True})
            if path == "/api/game/new":
                # 每次开局前同步已下载的 GGUF 到槽位（若用户下载了模型但当前还是 mock）
                g = Game(payload, CONFIG, DIRECTOR)
                GAMES[g.id] = g
                return self._send_json(g.to_public())
            m = re.match(r"^/api/game/([a-zA-Z0-9]+)/action$", path)
            if m:
                g = GAMES.get(m.group(1))
                if not g:
                    return self._send_json({"error": "游戏不存在"}, 404)
                res = asyncio.run(g.handle(payload))
                if isinstance(res, dict) and set(res.keys()) == {"error"}:
                    return self._send_json(res, 400)
                return self._send_json(res)
            self._send_json({"error": "unknown route"}, 404)
        except Exception as e:  # noqa: BLE001
            import traceback
            traceback.print_exc()
            self._send_json({"error": f"{type(e).__name__}: {e}"}, 500)


_SERVER: ThreadingHTTPServer | None = None


def start_server(port: int = 18787) -> int:
    """在后台非阻塞线程启动（供 Chaquopy 调用后立即返回），实际 serve_forever 在该线程持续运行。"""
    global _SERVER
    _SERVER = ThreadingHTTPServer(("127.0.0.1", int(port)), Handler)
    _SERVER.daemon_threads = True
    t = threading.Thread(target=_SERVER.serve_forever, name="RulebookEmbeddedHTTP", daemon=True)
    t.start()
    return int(port)

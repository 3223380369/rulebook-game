"""手机本机离线模式的内置游戏服务端（仅用 Python 标准库，无需 pip 依赖）。

由 Android Chaquopy 在后台线程启动，提供与电脑版 FastAPI 一致的 REST API 与网页资源。
游戏引擎直接复用 app.engine.game.Game，大模型推理通过 app.android_bridge 调用手机上的 llama.cpp。
所有可写路径默认落在 Android 应用私有目录（HOME/filesDir），绝不写 /tmp。
"""
from __future__ import annotations

import asyncio
import json
import mimetypes
import os
import re
import shutil
import threading
import time
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from app.engine.scenarios import SCENARIOS
from app.engine.game import Game
from app.ai.director import Director
from app.ai.provider import probe_slots, connect_openai_engine

VERSION = "1.3.0-mobile"

# 目录初始值全部来自安全可写位置（Java 会在 import 前通过 asMap 写入环境变量并显式传参）
_HOME = Path(os.environ.get("RULEBOOK_FILES_DIR") or os.environ.get("HOME") or Path.cwd())
STATIC_DIR = Path(os.environ.get("RULEBOOK_STATIC_DIR", str(_HOME / "www")))
USER_CFG_JSON = Path(os.environ.get("RULEBOOK_USER_CFG_JSON", str(_HOME / "user_models_config.json")))
MODELS_JSON = Path(os.environ.get("RULEBOOK_MODELS_JSON", str(_HOME / "default_models_config.json")))
MODELS_DIR = Path(os.environ.get("RULEBOOK_MOBILE_MODELS_DIR", str(_HOME / "models")))
_MODELS_JSON_ACTIVE = False  # 标记 CONFIG 当前是否来自出厂默认配置（决定 ollama 槽位是否转换为手机槽位）

DEFAULT_GGUF_MAP = {
    "qwen2.5:3b": "qwen2.5-3b-instruct-q4_k_m.gguf",
    "qwen2.5:1.5b": "qwen2.5-1.5b-instruct-q4_k_m.gguf",
    "llama3.2:3b": "qwen2.5-1.5b-instruct-q4_k_m.gguf",
    "gemma2:2b": "qwen2.5-0.5b-instruct-q4_k_m.gguf",
    "deepseek-r1:1.5b": "qwen2.5-0.5b-instruct-q4_k_m.gguf",
}

# 手机本机可下载的精选 GGUF 模型池（文件名、ModelScope/HF 仓库、说明均已联网实测 200 可达）
PHONE_MODEL_CATALOG = [
    {"gguf_file": "qwen2.5-0.5b-instruct-q4_k_m.gguf", "repo": "Qwen/Qwen2.5-0.5B-Instruct-GGUF",
     "size_bytes": 491400032,
     "title": "通义千问 Qwen2.5 0.5B（超轻量·约 470MB·入门首选）"},
    {"gguf_file": "qwen2.5-1.5b-instruct-q4_k_m.gguf", "repo": "Qwen/Qwen2.5-1.5B-Instruct-GGUF",
     "size_bytes": 1110000000,
     "title": "通义千问 Qwen2.5 1.5B（中文自然·约 1.1GB·推荐主力）"},
    {"gguf_file": "qwen2.5-3b-instruct-q4_k_m.gguf", "repo": "Qwen/Qwen2.5-3B-Instruct-GGUF",
     "size_bytes": 2000000000,
     "title": "通义千问 Qwen2.5 3B（更聪明·约 2.0GB·适合 8GB+ 内存手机）"},
]


def _factory_cfg_path() -> Path:
    if MODELS_JSON.exists():
        return MODELS_JSON
    return Path(__file__).resolve().parent / "models_config.json"


def load_config(from_saved: bool | None = None) -> dict:
    if from_saved is None:
        from_saved = USER_CFG_JSON.exists()
    src = USER_CFG_JSON if (from_saved and USER_CFG_JSON.exists()) else _factory_cfg_path()
    try:
        with open(src, "r", encoding="utf-8") as f:
            cfg = json.load(f)
    except Exception:
        with open(_factory_cfg_path(), "r", encoding="utf-8") as f:
            cfg = json.load(f)
        from_saved = False

    for sc in cfg.get("slots", {}).values():
        prov = sc.get("provider", "mock")
        # 出厂默认 JSON 里写的是电脑版 ollama，首次在手机上启动需映射成手机本地/离线槽位；
        # 用户保存过的配置（包括已连接的 openai 外部引擎）必须原样保留，不能重启就丢！
        if not from_saved and prov not in ("mock", "android_local"):
            prov = "android_local"
        if prov not in ("mock", "android_local", "openai", "llamacpp", "ollama"):
            prov = "mock"
        sc["provider"] = prov
        fname = sc.get("gguf_file") or DEFAULT_GGUF_MAP.get(sc.get("model"), "qwen2.5-1.5b-instruct-q4_k_m.gguf")
        sc["gguf_file"] = fname
        fpath = MODELS_DIR / fname
        if sc["provider"] == "android_local" and not (fpath.exists() and fpath.stat().st_size > 1024 * 1024):
            sc["provider"] = "mock"
    return cfg


def _ensure_writable_dirs():
    for d in (MODELS_DIR, USER_CFG_JSON.parent):
        try:
            d.mkdir(parents=True, exist_ok=True)
        except OSError:
            pass


_ensure_writable_dirs()
CONFIG = load_config()
DIRECTOR = Director(CONFIG)
GAMES: dict[str, Game] = {}
GAME_LOCKS: dict[str, threading.RLock] = {}
GAME_GUARD = threading.Lock()
TASKS: dict[str, dict] = {}


def save_config():
    _ensure_writable_dirs()
    tmp = USER_CFG_JSON.with_suffix(".json.part")
    try:
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(CONFIG, f, ensure_ascii=False, indent=2)
        os.replace(tmp, USER_CFG_JSON)
    except OSError as e:
        print("save_config failed:", e)


def _download_task(mode: str, provider: str = "android_local", selected_files: list | None = None):
    tid = f"phone_dl_{int(time.time() * 1000)}"
    TASKS[tid] = {"state": "running", "progress": 0, "log": ["开始准备手机本机模型…"], "started": time.time()}
    t = TASKS[tid]

    def log(msg):
        t["log"].append(msg)
        t["log"] = t["log"][-40:]

    try:
        if mode == "quick":
            targets = PHONE_MODEL_CATALOG[:2]
        elif mode == "tiny":
            targets = PHONE_MODEL_CATALOG[:1]
        elif mode == "full":
            targets = PHONE_MODEL_CATALOG[:3]
        elif selected_files:
            targets = [c for c in PHONE_MODEL_CATALOG if c["gguf_file"] in selected_files]
            if not targets:
                raise RuntimeError("所选模型文件不在内置下载列表中")
        else:
            targets = PHONE_MODEL_CATALOG[:2]

        # 存储空间预检（参考 MobiInfer StoragePreflight.kt）
        try:
            free_b = shutil.disk_usage(str(MODELS_DIR)).free
            need_b = 0
            for item in targets:
                dest = MODELS_DIR / item["gguf_file"]
                if not (dest.exists() and dest.stat().st_size > 50 * 1024 * 1024):
                    tmp_part = dest.with_suffix(".gguf.part")
                    done_b = tmp_part.stat().st_size if tmp_part.exists() else 0
                    need_b += max(0, item["size_bytes"] - done_b)
            if free_b < need_b + 300 * 1024 * 1024:
                raise RuntimeError(
                    f"手机剩余存储空间不足：还需下载约 {need_b / 1073741824:.2f}GB，"
                    f"当前仅剩 {free_b / 1073741824:.2f}GB（需额外预留 0.3GB 余量）。请先清理空间或改下 0.5B 小模型。")
        except OSError:
            pass

        for item in targets:
            fname = item["gguf_file"]
            dest = MODELS_DIR / fname
            if dest.exists() and dest.stat().st_size > 50 * 1024 * 1024:
                # 已存在文件也校验 GGUF 魔数，防止损坏文件被误判为完成
                try:
                    with open(dest, "rb") as chk:
                        if chk.read(4) == b"GGUF":
                            log(f"已有本地模型：{fname}，跳过下载")
                            continue
                except OSError:
                    pass

            tmp = dest.with_suffix(".gguf.part")
            urls = [
                f"https://modelscope.cn/models/{item['repo']}/resolve/master/{fname}",
                f"https://modelscope.cn/models/{item['repo']}/resolve/master/{fname}",
                f"https://hf-mirror.com/{item['repo']}/resolve/main/{fname}",
                f"https://hf-mirror.com/{item['repo']}/resolve/main/{fname}",
                f"https://huggingface.co/{item['repo']}/resolve/main/{fname}",
            ]
            ok = False
            last_reason = ""
            for url in urls:
                try:
                    log(f"下载 {fname}（从 {url.split('/')[2]}）…")
                    pos = tmp.stat().st_size if tmp.exists() else 0
                    headers = {"User-Agent": "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36"}
                    if pos:
                        headers["Range"] = f"bytes={pos}-"
                    req = urllib.request.Request(url, headers=headers)
                    # 注意：HTTPResponse.read(amt) 在连接提前断开时可能直接返回短数据而不抛异常，
                    # 因此必须自行累计下载字节并与 Content-Length 核对，且落盘前检查 GGUF 魔数！
                    with urllib.request.urlopen(req, timeout=45) as resp:
                        append = bool(pos and resp.status == 206)
                        if not append:
                            pos = 0
                        total = int(resp.headers.get("Content-Length") or 0) + pos
                        downloaded = pos
                        last_pct = -1
                        last_t = time.time()
                        with open(tmp, "ab" if append else "wb") as out:
                            while True:
                                chunk = resp.read(256 * 1024)
                                if not chunk:
                                    break
                                out.write(chunk)
                                downloaded += len(chunk)
                                now = time.time()
                                if total > 0 and (now - last_t > 0.4 or downloaded >= total):
                                    pct = int(downloaded * 100 / total)
                                    if pct != last_pct:
                                        last_pct = pct
                                        t["progress"] = min(99, pct)
                                        t["log"][-1] = f"下载 {fname}: {pct}% ({downloaded // 1048576}/{total // 1048576} MB)"
                                    last_t = now

                    actual_b = tmp.stat().st_size if tmp.exists() else 0
                    if total > 0 and actual_b < total:
                        raise IOError(f"传输提前中断（{actual_b}/{total} 字节，已保留断点可续传）")
                    with open(tmp, "rb") as chk:
                        magic = chk.read(4)
                    if magic != b"GGUF" or actual_b < 40 * 1024 * 1024:
                        tmp.unlink(missing_ok=True)
                        raise IOError("下载内容不是有效的 GGUF 模型文件（文件头校验失败），切换线路重试")
                    os.replace(tmp, dest)
                    ok = True
                    log(f"{fname} 下载完成并校验通过！")
                    break
                except Exception as e:  # noqa: BLE001
                    last_reason = f"{type(e).__name__}: {e}"
                    log(f"线路暂不可用或中断（{last_reason[:90]}），3 秒后切换/重试…")
                    time.sleep(3)
            if not ok:
                raise RuntimeError(f"{fname} 下载失败（{last_reason[:100]}）。请检查网络后重试，已下载部分支持断点续传。")

        # 把已下载的模型绑定到不同槽位：让不同角色使用不同的本机模型
        have = [c["gguf_file"] for c in PHONE_MODEL_CATALOG
                if (MODELS_DIR / c["gguf_file"]).exists() and (MODELS_DIR / c["gguf_file"]).stat().st_size > 50 * 1024 * 1024]
        if not have:
            have = [targets[0]["gguf_file"]]
        target_mode_provider = "android_local" if provider != "mock" else "mock"
        # 主持人优先用大模型（若已下载），其余角色交错分配
        larger_first = sorted(have, key=lambda f: (0 if "3b" in f else (1 if "1.5b" in f else 2)))
        for i, k in enumerate(CONFIG["slots"].keys()):
            fname = have[i % len(have)]
            if k in ("host", "survivor_2"):
                fname = larger_first[0]
            CONFIG["slots"][k]["provider"] = target_mode_provider
            CONFIG["slots"][k]["gguf_file"] = fname
            CONFIG["slots"][k]["model"] = fname[:-5] if fname.endswith(".gguf") else fname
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
    try:
        free_gb = round(shutil.disk_usage(str(MODELS_DIR)).free / (1024 ** 3), 1)
    except OSError:
        free_gb = -1
    return {
        "runtime_mode": "android_local",
        "ollama_running": False,
        "ollama_models": [],
        "llama_binary": "内置 llama.cpp 原生引擎（arm64 本机 CPU 推理）",
        "gguf_present": {d["name"]: True for d in downloaded},
        "phone_models_downloaded": downloaded,
        "phone_model_catalog": PHONE_MODEL_CATALOG,
        "phone_speed": speed,
        "phone_free_gb": free_gb,
        "running_servers": ["手机本机进程"],
        "tasks": TASKS,
    }


async def probe_all():
    return await probe_slots(CONFIG)


MIME_MAP = {
    ".html": "text/html; charset=utf-8",
    ".css": "text/css; charset=utf-8",
    ".js": "application/javascript; charset=utf-8",
    ".json": "application/json; charset=utf-8",
    ".png": "image/png",
    ".ico": "image/x-icon",
    ".ttf": "font/ttf",
    ".woff2": "font/woff2",
}


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format, *args):  # noqa: A002
        pass

    def _send_json(self, obj, status=200):
        try:
            data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("Access-Control-Allow-Origin", "*")
            self.end_headers()
            self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _send_file(self, path: Path):
        try:
            if not path.exists() or not path.is_file():
                self._send_json({"error": "not found"}, 404)
                return
            data = path.read_bytes()
            ctype = MIME_MAP.get(path.suffix.lower()) or mimetypes.guess_type(str(path))[0] or "application/octet-stream"
            self.send_response(200)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError):
            pass
        except Exception as e:  # noqa: BLE001
            self._send_json({"error": str(e)}, 500)

    def do_OPTIONS(self):
        self.send_response(204)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, PUT, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Content-Type, Authorization")
        self.send_header("Content-Length", "0")
        self.end_headers()

    def do_GET(self):
        path = self.path.split("?")[0]
        try:
            if path in ("/", "/index.html"):
                return self._send_file(STATIC_DIR / "index.html")
            if path in ("/favicon.ico", "/favicon.png"):
                fname = "favicon.ico" if path.endswith(".ico") else "favicon.png"
                f = STATIC_DIR / fname
                if not f.exists():
                    f = Path(__file__).resolve().parent / "static" / fname
                return self._send_file(f)
            if path.startswith("/static/"):
                from urllib.parse import unquote
                rel = unquote(path[len("/static/"):])
                base = STATIC_DIR.resolve()
                target = (base / rel).resolve()
                if target != base and str(target).startswith(str(base) + os.sep):
                    if target.exists():
                        return self._send_file(target)
                # 兜底：包内静态目录（若 Chaquopy 同步了 app/static）
                pkg_static = (Path(__file__).resolve().parent / "static").resolve()
                alt = (pkg_static / rel).resolve()
                if str(alt).startswith(str(pkg_static) + os.sep):
                    return self._send_file(alt)
                return self._send_json({"error": "not found"}, 404)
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
                gid = m.group(1)
                with GAME_GUARD:
                    g = GAMES.get(gid)
                    lock = GAME_LOCKS.get(gid)
                if not g:
                    return self._send_json({"error": "游戏不存在"}, 404)
                if lock is not None:
                    with lock:
                        return self._send_json(g.to_public())
                return self._send_json(g.to_public())
            self._send_json({"error": "unknown route"}, 404)
        except Exception as e:  # noqa: BLE001
            self._send_json({"error": f"{type(e).__name__}: {e}"}, 500)

    def _body(self) -> dict:
        length = min(int(self.headers.get("Content-Length", 0) or 0), 4 * 1024 * 1024)
        raw = self.rfile.read(length) if length else b"{}"
        try:
            obj = json.loads(raw.decode("utf-8"))
            return obj if isinstance(obj, dict) else {}
        except Exception:
            return {}

    def do_PUT(self):
        path = self.path.split("?")[0]
        if path == "/api/models":
            payload = self._body()
            if "slots" in payload and isinstance(payload["slots"], dict):
                for k, v in payload["slots"].items():
                    if k in CONFIG["slots"] and isinstance(v, dict):
                        sc = CONFIG["slots"][k]
                        sc.update(v)
                        # 手机本地槽位选择 gguf_file 后同步 model 展示名；若只改了 .gguf 的 model 文本也同步 gguf_file
                        if sc.get("provider") == "android_local":
                            if isinstance(v.get("gguf_file"), str) and v["gguf_file"].strip():
                                sc["gguf_file"] = v["gguf_file"].strip()
                                if "model" not in v:
                                    fn = sc["gguf_file"]
                                    sc["model"] = fn[:-5] if fn.endswith(".gguf") else fn
                            elif isinstance(v.get("model"), str) and v["model"].strip().endswith(".gguf"):
                                sc["gguf_file"] = v["model"].strip()
                        # 若切到 android_local 但所选 GGUF 还没下载，自动回退 mock 保证立即可玩
                        if sc.get("provider") == "android_local":
                            fn = sc.get("gguf_file", "")
                            if not fn or not (MODELS_DIR / fn).exists():
                                sc["provider"] = "mock"
            for key in ("ollama_url", "timeout_seconds", "llamacpp", "external_concurrency"):
                if key in payload:
                    CONFIG[key] = payload[key]
            save_config()
            return self._send_json({"ok": True, "config": CONFIG})
        self._send_json({"error": "unknown route"}, 404)

    def do_POST(self):
        path = self.path.split("?")[0]
        payload = self._body()
        try:
            if path == "/api/models/preset":
                name = payload.get("name", "quick_dual_model")
                preset = (CONFIG.get("presets") or {}).get(name)
                if name == "quick_dual_model" and isinstance(preset, dict):
                    have = [c["gguf_file"] for c in PHONE_MODEL_CATALOG if (MODELS_DIR / c["gguf_file"]).exists()]
                    for s, m in (preset.get("assignment") or {}).items():
                        if s not in CONFIG["slots"]:
                            continue
                        if have:
                            # 映射到最接近的已下载手机模型
                            want = "3b" if "3b" in m else "1.5b"
                            fname = next((f for f in have if want in f), have[0])
                            CONFIG["slots"][s]["provider"] = "android_local"
                            CONFIG["slots"][s]["gguf_file"] = fname
                            CONFIG["slots"][s]["model"] = fname[:-5]
                        else:
                            CONFIG["slots"][s]["provider"] = "mock"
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
                prov = payload.get("provider") or "android_local"
                if prov not in ("android_local", "openai", "ollama", "mock"):
                    prov = "android_local"
                for sc in CONFIG["slots"].values():
                    sc["provider"] = "mock" if offline else prov
                    if not offline and prov == "android_local":
                        fn = sc.get("gguf_file") or DEFAULT_GGUF_MAP.get(sc.get("model"), "")
                        if not fn or not (MODELS_DIR / fn).exists():
                            sc["provider"] = "mock"
                save_config()
                return self._send_json({"ok": True})
            if path == "/api/models/setup":
                mode = payload.get("mode", "quick")
                sel = payload.get("files") or None
                t = threading.Thread(target=_download_task, args=(mode, payload.get("provider", "android_local"), sel), daemon=True)
                t.start()
                return self._send_json({"ok": True})
            if path == "/api/game/new":
                g = Game(payload, CONFIG, DIRECTOR)
                with GAME_GUARD:
                    GAMES[g.id] = g
                    GAME_LOCKS[g.id] = threading.RLock()
                    if len(GAMES) > 20:
                        # dict 插入序即创建序；seed 是随机数，不能当年龄用
                        for old_id in list(GAMES.keys())[:5]:
                            GAMES.pop(old_id, None)
                            GAME_LOCKS.pop(old_id, None)
                return self._send_json(g.to_public())
            m = re.match(r"^/api/game/([a-zA-Z0-9]+)/action$", path)
            if m:
                gid = m.group(1)
                with GAME_GUARD:
                    g = GAMES.get(gid)
                    lock = GAME_LOCKS.get(gid)
                if not g or lock is None:
                    return self._send_json({"error": "游戏不存在"}, 404)
                if not lock.acquire(blocking=False):
                    return self._send_json({"error": "AI 正在处理上一条指令，请稍候再试"}, 409)
                try:
                    res = asyncio.run(g.handle(payload))
                    if isinstance(res, dict) and set(res.keys()) == {"error"}:
                        return self._send_json(res, 400)
                    return self._send_json(res)
                finally:
                    lock.release()
            self._send_json({"error": "unknown route"}, 404)
        except Exception as e:  # noqa: BLE001
            import traceback
            traceback.print_exc()
            self._send_json({"error": f"{type(e).__name__}: {e}"}, 500)


class _ReusableHTTPServer(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True


_SERVER: _ReusableHTTPServer | None = None
_SERVER_PORT: int | None = None


def _configure_paths(static_dir=None, user_cfg=None, models_json=None, models_dir=None):
    global STATIC_DIR, USER_CFG_JSON, MODELS_JSON, MODELS_DIR, CONFIG, _MODELS_JSON_ACTIVE
    changed = False
    for name, val in (("STATIC_DIR", static_dir), ("USER_CFG_JSON", user_cfg), ("MODELS_JSON", models_json), ("MODELS_DIR", models_dir)):
        if val:
            p = Path(val)
            if name == "STATIC_DIR" and STATIC_DIR != p:
                STATIC_DIR = p; changed = True
            elif name == "USER_CFG_JSON" and USER_CFG_JSON != p:
                USER_CFG_JSON = p; changed = True
            elif name == "MODELS_JSON" and MODELS_JSON != p:
                MODELS_JSON = p; changed = True
            elif name == "MODELS_DIR" and MODELS_DIR != p:
                MODELS_DIR = p; changed = True
    _ensure_writable_dirs()
    if changed and _MODELS_JSON_ACTIVE:
        CONFIG = load_config()
        DIRECTOR.cfg = CONFIG


def start_server(port: int = 18787, static_dir=None, user_cfg=None, models_json=None, models_dir=None) -> int:
    """启动或复用 127.0.0.1 上的内置 HTTP 服务（幂等：重复点击或返回面板后再次进入均不会报端口占用）。"""
    global _SERVER, _SERVER_PORT, _MODELS_JSON_ACTIVE
    _configure_paths(static_dir, user_cfg, models_json, models_dir)
    _MODELS_JSON_ACTIVE = True
    # 显式参数就位后重新加载一次配置，确保读到刚写入的目录路径（保留已保存的 openai 配置）
    CONFIG = load_config()
    DIRECTOR.cfg = CONFIG

    if _SERVER is not None:
        if int(port) == 0 or _SERVER_PORT == int(port):
            return int(_SERVER_PORT)
        try:
            _SERVER.shutdown()
            _SERVER.server_close()
        except Exception:
            pass
        _SERVER = None
        _SERVER_PORT = None

    try:
        srv = _ReusableHTTPServer(("127.0.0.1", int(port)), Handler)
    except OSError:
        # 端口已被占用：若占用者正是我们的引擎健康检查响应，直接复用
        try:
            with urllib.request.urlopen(f"http://127.0.0.1:{int(port)}/api/health", timeout=2) as r:
                if r.status == 200:
                    _SERVER_PORT = int(port)
                    return int(port)
        except Exception:
            pass
        raise

    _SERVER = srv
    _SERVER_PORT = int(srv.server_address[1])
    t = threading.Thread(target=srv.serve_forever, name="RulebookEmbeddedHTTP", daemon=True)
    t.start()
    return _SERVER_PORT

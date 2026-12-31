"""本地模型运行时管理：Ollama 拉取与 llama.cpp 多模型实例一键部署。

目标：让用户在 EXE 里点一下"一键部署本地模型"，就能让不同 AI 角色跑在本地不同模型上。
- 若用户已有 Ollama：调用 Ollama HTTP API 拉取模型，角色通过 11434 端口并发调用不同模型。
- 若无 Ollama：自动下载 llama.cpp server 二进制与 GGUF 模型文件，为每个不同模型启动独立本地进程端口。
"""
from __future__ import annotations

import atexit
import asyncio
import os
import platform
import re
import shutil
import subprocess
import sys
import time
import zipfile
from pathlib import Path
from typing import Any

import httpx

from app.config import RUNTIME_DIR, save_models_config

TASKS: dict[str, dict[str, Any]] = {}
_PROCS: dict[int, subprocess.Popen] = {}


def stop_all_servers() -> int:
    """显式关停本进程拉起的全部 llama-server（退出时由 atexit 自动调用）。"""
    stopped = 0
    for port, proc in list(_PROCS.items()):
        if proc.poll() is None:
            try:
                proc.terminate()
                proc.wait(timeout=3)
            except Exception:  # noqa: BLE001
                try:
                    proc.kill()
                except Exception:  # noqa: BLE001
                    pass
            stopped += 1
        _PROCS.pop(port, None)
    return stopped


atexit.register(stop_all_servers)


def _safe_extract(zf: zipfile.ZipFile, dest_dir: Path) -> None:
    """解压前逐条校验路径，阻断 Zip Slip（绝对路径 / .. 逃逸 / 符号链接）。"""
    root = dest_dir.resolve()
    for info in zf.infolist():
        name = info.filename
        if name.startswith("/") or name.startswith("\\") or re.match(r"^[A-Za-z]:", name):
            raise RuntimeError(f"压缩包内存在绝对路径条目：{name}")
        # Windows 上 zip 也可能用反斜杠做分隔符
        parts = name.replace("\\", "/").split("/")
        if ".." in parts:
            raise RuntimeError(f"压缩包内存在路径逃逸条目：{name}")
        target = (root / Path(*parts)).resolve()
        if not (target == root or root in target.parents):
            raise RuntimeError(f"压缩包条目越出解压目录：{name}")
        # 拒绝符号链接条目（Unix 下 external_attr 高位有 S_IFLNK）
        if (info.external_attr >> 16) & 0o170000 == 0o120000:
            raise RuntimeError(f"压缩包内存在符号链接条目：{name}")


def assert_gguf(path: Path) -> None:
    """校验 GGUF 魔数，避免把下载失败的 HTML/错误页当作模型权重落盘。"""
    with open(path, "rb") as fp:
        magic = fp.read(4)
    if magic != b"GGUF":
        raise RuntimeError(f"{path.name} 不是有效的 GGUF 文件（魔数为 {magic!r}），疑似下载到了错误页面")


def _task(tid: str) -> dict:
    return TASKS.setdefault(tid, {"state": "running", "progress": 0, "log": [], "started": time.time()})

def log_task(tid: str, msg: str, pct: int | None = None):
    t = _task(tid)
    t["log"].append(msg)
    t["log"] = t["log"][-40:]
    if pct is not None:
        t["progress"] = pct


async def engine_overview(cfg: dict) -> dict:
    ollama_ok = False
    ollama_models: list[str] = []
    try:
        async with httpx.AsyncClient(timeout=2.0) as c:
            r = await c.get(cfg.get("ollama_url", "http://127.0.0.1:11434").rstrip("/") + "/api/tags")
            if r.status_code == 200:
                ollama_ok = True
                ollama_models = [m["name"] for m in r.json().get("models", [])]
    except Exception:  # noqa: BLE001
        pass
    bin_path = find_llama_binary()
    gguf_dir = RUNTIME_DIR / "gguf"
    ggufs = {}
    for slot, sc in cfg["slots"].items():
        fname = sc.get("gguf_file")
        if fname:
            p = gguf_dir / fname
            ggufs[fname] = p.exists() and p.stat().st_size > 1024 * 1024
    return {
        "ollama_running": ollama_ok,
        "ollama_models": ollama_models,
        "llama_binary": str(bin_path) if bin_path else None,
        "gguf_present": ggufs,
        "running_servers": [p for p, proc in _PROCS.items() if proc.poll() is None],
        "tasks": TASKS,
    }


def find_llama_binary() -> Path | None:
    llama_dir = RUNTIME_DIR / "llama"
    names = ["llama-server.exe"] if platform.system() == "Windows" else ["llama-server"]
    if llama_dir.exists():
        for p in llama_dir.rglob("*"):
            if p.name in names and p.is_file():
                return p
    sys_bin = shutil.which("llama-server")
    return Path(sys_bin) if sys_bin else None


async def _download_file(url: str, dest: Path, tid: str, label: str, headers: dict | None = None):
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_suffix(dest.suffix + ".part")
    pos = tmp.stat().st_size if tmp.exists() else 0
    hdrs = dict(headers or {})
    if pos:
        hdrs["Range"] = f"bytes={pos}-"
    async with httpx.AsyncClient(timeout=httpx.Timeout(30.0, read=120.0), follow_redirects=True) as client:
        async with client.stream("GET", url, headers=hdrs) as r:
            if pos and r.status_code != 206:
                pos = 0
                tmp.unlink(missing_ok=True)
            r.raise_for_status()
            total = int(r.headers.get("content-length", 0)) + pos
            mode = "ab" if pos else "wb"
            with open(tmp, mode) as f:
                done = pos
                last_log = 0
                async for chunk in r.aiter_bytes(1024 * 256):
                    f.write(chunk)
                    done += len(chunk)
                    if total and done - last_log > total * 0.02:
                        last_log = done
                        log_task(tid, f"下载 {label}: {done * 100 // total}%", int(done * 100 // total))
    tmp.replace(dest)
    log_task(tid, f"{label} 下载完成")


async def _ensure_llama_binary(cfg: dict, tid: str) -> Path:
    bin_p = find_llama_binary()
    if bin_p:
        return bin_p
    log_task(tid, "正在获取 llama.cpp 最新发行版本信息…")
    async with httpx.AsyncClient(timeout=30, follow_redirects=True) as c:
        r = await c.get("https://api.github.com/repos/ggml-org/llama.cpp/releases/latest",
                        headers={"User-Agent": "rulebook-game"})
        r.raise_for_status()
        data = r.json()
    tag = data["tag_name"]
    sysname = platform.system()
    machine = platform.machine().lower()
    if sysname == "Windows":
        asset_pat = "win-cpu-x64.zip" if "arm" not in machine else "win-cpu-arm64.zip"
    elif sysname == "Darwin":
        asset_pat = "macos-arm64.zip" if "arm" in machine else "macos-x64.zip"
    else:
        asset_pat = "ubuntu-x64.zip"
    asset = next((a for a in data.get("assets", []) if asset_pat in a["name"]), None)
    if not asset:
        raise RuntimeError(f"未找到适配 {sysname}/{machine} 的 llama.cpp 预编译包，请手动放置 llama-server 到 {RUNTIME_DIR}/llama/")
    zip_path = RUNTIME_DIR / "llama" / "release.zip"
    await _download_file(asset["browser_download_url"], zip_path, tid, "llama.cpp 运行时")
    dest_dir = RUNTIME_DIR / "llama" / tag
    dest_dir.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(zip_path) as zf:
        _safe_extract(zf, dest_dir)   # 先校验再解压，阻断 Zip Slip
        zf.extractall(dest_dir)
    found = find_llama_binary()
    if not found:
        raise RuntimeError("解压后未找到 llama-server")
    if sysname != "Windows":
        for p in found.parent.iterdir():
            if p.is_file():
                p.chmod(0o755)
    log_task(tid, f"llama.cpp 运行时就绪：{found}")
    return found


async def _ensure_gguf(cfg: dict, repo: str, filename: str, tid: str) -> Path:
    dest = RUNTIME_DIR / "gguf" / filename
    if dest.exists() and dest.stat().st_size > 10 * 1024 * 1024:
        assert_gguf(dest)
        return dest
    mirrors = [cfg["llamacpp"].get("hf_mirror"), cfg["llamacpp"].get("hf_official")]
    last_err: Exception | None = None
    for m in [x for x in mirrors if x]:
        url = f"{m.rstrip('/')}/{repo}/resolve/main/{filename}"
        try:
            log_task(tid, f"从 {m} 下载模型 {filename}…")
            await _download_file(url, dest, tid, filename)
            try:
                assert_gguf(dest)
            except RuntimeError:
                # 错误页/残缺包不能留着当缓存，删掉后换源重试
                dest.unlink(missing_ok=True)
                raise
            return dest
        except Exception as e:  # noqa: BLE001
            last_err = e
            log_task(tid, f"镜像下载失败（{type(e).__name__}），切换备用源…")
    raise RuntimeError(f"模型 {filename} 下载失败：{last_err}")


def start_llama_servers(cfg: dict, slot_models: dict[str, str], port_map: dict[str, int], binary: Path, tid: str) -> None:
    lc = cfg["llamacpp"]
    gguf_dir = RUNTIME_DIR / "gguf"
    for model_key, port in port_map.items():
        if port in _PROCS and _PROCS[port].poll() is None:
            continue
        fname = slot_models[model_key]
        model_path = gguf_dir / fname
        assert_gguf(model_path)
        log_file = open(RUNTIME_DIR / f"llama-{port}.log", "a", encoding="utf-8")
        cmd = [str(binary), "-m", str(model_path), "--host", lc.get("host", "127.0.0.1"),
               "--port", str(port), "-c", str(lc.get("ctx_size", 4096)),
               "-t", str(lc.get("threads", 4))]
        if int(lc.get("gpu_layers", 0)) > 0:
            cmd += ["-ngl", str(lc["gpu_layers"])]
        proc = subprocess.Popen(cmd, stdout=log_file, stderr=subprocess.STDOUT)
        _PROCS[port] = proc
        log_task(tid, f"已启动本地模型进程：{fname} @ 端口 {port} (PID {proc.pid})")


async def run_auto_setup(cfg: dict, mode: str, provider: str) -> dict:
    """mode: quick(2个模型省内存) | full(全部模型)。provider: ollama | llamacpp"""
    tid = f"setup_{provider}_{mode}"
    t = _task(tid)
    try:
        slots = cfg["slots"]
        if mode == "quick":
            # 只使用 1.5B 与 3B 两个模型，角色交错绑定
            m_small = slots["survivor_1"]["model"]  # qwen2.5:1.5b
            m_mid = slots["host"]["model"]  # qwen2.5:3b
            assign = {
                "host": m_mid, "survivor_1": m_small, "survivor_2": m_mid,
                "survivor_3": m_small, "survivor_4": m_small, "survivor_5": m_mid,
            }
        else:
            assign = {k: v["model"] for k, v in slots.items()}

        if provider == "ollama":
            base = cfg.get("ollama_url", "http://127.0.0.1:11434").rstrip("/")
            for m in dict.fromkeys(assign.values()):
                log_task(tid, f"Ollama 拉取模型 {m}（大模型首次下载较久，请耐心）…")
                async with httpx.AsyncClient(timeout=httpx.Timeout(None, connect=10)) as c:
                    async with c.stream("POST", f"{base}/api/pull", json={"name": m, "stream": True}) as r:
                        r.raise_for_status()
                        async for line in r.aiter_lines():
                            if '"status"' in line:
                                t["log"][-1] = f"[{m}] " + line[:160]
            for k, m in assign.items():
                slots[k]["provider"] = "ollama"
                slots[k]["model"] = m
                slots[k].pop("base_url", None)
            save_models_config(cfg)
            log_task(tid, "全部模型就绪！Ollama 模式已配置完成。", 100)
        else:
            binary = await _ensure_llama_binary(cfg, tid)
            # 收集需要下载的 gguf：模型名 -> (repo, file)
            gguf_for_model = {}
            for sname, sc in slots.items():
                gguf_for_model[sc["model"]] = (sc["gguf_repo"], sc["gguf_file"])
            needed_models = list(dict.fromkeys(assign.values()))
            # quick 模式下 small/mid 已经映射到默认的 1.5B 和 3B
            for m in needed_models:
                if m not in gguf_for_model:
                    # 例如 deepseek-r1:1.5b 复用 qwen 1.5b 的 gguf 条目（或走小模型默认 GGUF）
                    gguf_for_model[m] = (slots["survivor_1"]["gguf_repo"], slots["survivor_1"]["gguf_file"])
            for i, m in enumerate(needed_models):
                repo, fname = gguf_for_model[m]
                await _ensure_gguf(cfg, repo, fname, tid)
                log_task(tid, f"模型文件进度 {i + 1}/{len(needed_models)}", int((i + 1) * 70 / len(needed_models)))

            # 按 GGUF 文件去重分配端口（同一模型权重共用一个本地进程，节省内存）
            gguf_ports: dict[str, int] = {}
            p_cur = int(cfg["llamacpp"].get("base_port", 11501))
            for m in needed_models:
                fname = gguf_for_model[m][1]
                if fname not in gguf_ports:
                    gguf_ports[fname] = p_cur
                    p_cur += 1
            clean_ports = {f: p for f, p in gguf_ports.items()}
            # start_llama_servers 接收 port_map（key=标识, value=port），另需 fname 列表：直接启动
            lc = cfg["llamacpp"]
            gguf_dir = RUNTIME_DIR / "gguf"
            for fname, prt in clean_ports.items():
                if prt in _PROCS and _PROCS[prt].poll() is None:
                    continue
                log_file = open(RUNTIME_DIR / f"llama-{prt}.log", "a", encoding="utf-8")
                cmd = [str(binary), "-m", str(gguf_dir / fname), "--host", lc.get("host", "127.0.0.1"),
                       "--port", str(prt), "-c", str(lc.get("ctx_size", 4096)), "-t", str(lc.get("threads", 4))]
                if int(lc.get("gpu_layers", 0)) > 0:
                    cmd += ["-ngl", str(lc["gpu_layers"])]
                env = dict(os.environ)
                lib_dir = str(Path(binary).resolve().parent)
                env["LD_LIBRARY_PATH"] = lib_dir + ((":" + env["LD_LIBRARY_PATH"]) if env.get("LD_LIBRARY_PATH") else "")
                _PROCS[prt] = subprocess.Popen(cmd, stdout=log_file, stderr=subprocess.STDOUT, env=env)
                log_task(tid, f"启动本地模型进程 {fname} (端口 {prt})…")

            for k, m in assign.items():
                fname = gguf_for_model[m][1]
                slots[k]["provider"] = "llamacpp"
                slots[k]["base_url"] = f"http://{lc.get('host', '127.0.0.1')}:{gguf_ports[fname]}/v1"
                slots[k]["model"] = fname
            save_models_config(cfg)
            log_task(tid, "本地 llama.cpp 多模型服务已全部拉起！无需 Ollama。", 100)
        t["state"] = "done"
        t["progress"] = 100
    except Exception as e:  # noqa: BLE001
        t["state"] = "error"
        t["error"] = str(e)
        log_task(tid, f"部署失败：{e}")
    return t

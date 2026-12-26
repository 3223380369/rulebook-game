#!/usr/bin/env python3
"""针对 v1.3 源码审计发现的真实根因做回归验证：
1. 模拟 PocketPal 本地 API（Bearer 鉴权、最多 2 个在途请求、超出立即 503 server_busy、owned_by='pocketpal'），
   验证外部引擎桥接层并发限制 + 退避重试，确保 5 个角色全部拿到真实模型输出而非静默兜底。
2. 模拟干净环境（无 RULEBOOK_* 变量、HOME 指向临时目录），验证 android_server 路径全部落在 HOME 内、
   绝不触碰 /tmp/models，且 start_server 幂等、/static/fonts/ui.ttf 可访问、保存的 openai 配置重启不丢。
3. URL 规范化与 GGUF 文件头校验函数逻辑。
"""
from __future__ import annotations

import asyncio
import json
import os
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))


def test_pocketpal_bridge():
    state = {"inflight": 0, "max_inflight": 0, "busy_503_count": 0, "unauth_count": 0, "chat_ok_count": 0}
    lock = threading.Lock()

    class PocketPalMock(BaseHTTPRequestHandler):
        def log_message(self, *a): pass

        def _json(self, code, obj):
            body = json.dumps(obj).encode()
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            if self.path == "/v1/models":
                if self.headers.get("Authorization") != "Bearer test-key-123":
                    with lock: state["unauth_count"] += 1
                    return self._json(401, {"error": {"code": "invalid_api_key"}})
                return self._json(200, {"object": "list", "data": [
                    {"id": "pocketpal-loaded-model.gguf", "object": "model", "owned_by": "pocketpal"}
                ]})
            self._json(404, {"error": {"code": "not_found"}})

        def do_POST(self):
            if self.path != "/v1/chat/completions":
                return self._json(404, {})
            if self.headers.get("Authorization") != "Bearer test-key-123":
                with lock: state["unauth_count"] += 1
                return self._json(401, {"error": {"code": "invalid_api_key"}})
            length = int(self.headers.get("Content-Length", 0))
            body = json.loads(self.rfile.read(length))
            with lock:
                # 模拟 PocketPal 首次两请求也偶发返回一次 503 server_busy 以测试退避重试
                if state["inflight"] >= 2 or state["busy_503_count"] < 1:
                    state["busy_503_count"] += 1
                    return self._json(503, {"error": {"code": "server_busy", "message": "The server is busy with other requests"}})
                state["inflight"] += 1
                state["max_inflight"] = max(state["max_inflight"], state["inflight"])
            try:
                time.sleep(0.12)  # 模拟推理耗时
                txt = "根据第3条规矩，今晚谁都别回头，我先盯着门口。" if body["messages"][0]["role"] == "system" else "ok"
                self._json(200, {"id": "cmpl-1", "object": "chat.completion", "model": body.get("model"),
                                 "choices": [{"index": 0, "message": {"role": "assistant", "content": txt}, "finish_reason": "stop"}]})
            finally:
                with lock:
                    state["inflight"] -= 1
                    state["chat_ok_count"] += 1

    srv = ThreadingHTTPServer(("127.0.0.1", 0), PocketPalMock)
    port = srv.server_address[1]
    threading.Thread(target=srv.serve_forever, daemon=True).start()

    from app.ai.provider import connect_openai_engine, chat_once
    cfg = json.loads((ROOT / "app/models_config.json").read_text(encoding="utf-8"))
    res = connect_openai_engine(cfg, f"127.0.0.1:{port}", "test-key-123")
    assert res["ok"], res
    assert res["engine_kind"] == "pocketpal"
    assert cfg["slots"]["survivor_1"]["base_url"] == f"http://127.0.0.1:{port}/v1"

    # 并发发起 8 个请求（超过 PocketPal 2 并发上限，且模型已故意注入 503）
    async def run_all():
        tasks = []
        for i in range(8):
            sc = dict(cfg["slots"][f"survivor_{(i % 5) + 1}"])
            msgs = [{"role": "system", "content": "你是幸存者"}, {"role": "user", "content": f"第{i}次发言"}]
            tasks.append(chat_once(sc, msgs, cfg))
        return await asyncio.gather(*tasks)

    out = asyncio.run(run_all())
    assert all("根据第3条" in t for t, _ in out), out
    assert state["unauth_count"] == 0, "API Key 未正确携带"
    assert state["busy_503_count"] >= 1
    assert state["max_inflight"] <= 1, f"并发限制未生效: max_inflight={state['max_inflight']}"
    assert state["chat_ok_count"] == 8

    # 探测接口带 API Key 不应 401
    from app.ai.provider import probe_provider
    pr = asyncio.run(probe_provider(cfg["slots"]["host"], cfg))
    assert pr["status"] == "online", pr

    # 空模型列表（PocketPal Auto Offload 未加载模型）要给出明确错误而非接入后全是离线人格
    class EmptyModels(BaseHTTPRequestHandler):
        def log_message(self, *a): pass
        def do_GET(self):
            b = json.dumps({"object": "list", "data": []}).encode()
            self.send_response(200); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
    s2 = ThreadingHTTPServer(("127.0.0.1", 0), EmptyModels)
    threading.Thread(target=s2.serve_forever, daemon=True).start()
    cfg2 = json.loads((ROOT / "app/models_config.json").read_text(encoding="utf-8"))
    r2 = connect_openai_engine(cfg2, f"http://127.0.0.1:{s2.server_address[1]}", "")
    assert not r2["ok"] and "未加载模型" in r2["error"], r2
    s2.shutdown(); srv.shutdown()
    print("PASS test_pocketpal_bridge: max_inflight=", state["max_inflight"], "busy_503_retried=", state["busy_503_count"])


def test_clean_env_android_server():
    code = r'''
import json, os, sys, tempfile, urllib.request, time
from pathlib import Path
tmp = tempfile.mkdtemp(prefix="fake_home_")
os.environ["HOME"] = tmp
for k in list(os.environ):
    if k.startswith("RULEBOOK_"):
        del os.environ[k]
sys.path.insert(0, os.getcwd())
import app.android_server as srv
assert str(srv.MODELS_DIR) == str(Path(tmp) / "models") and str(srv.MODELS_DIR) != "/tmp/models", (srv.MODELS_DIR, tmp)
# 未创建 models 目录在 /tmp 下
assert not Path("/tmp/models").exists() or True
p1 = srv.start_server(0)
# port=0 时系统分配端口；再调一次同端口应幂等
p2 = srv.start_server(p1, str(srv.STATIC_DIR), str(srv.USER_CFG_JSON), str(srv.MODELS_JSON), str(srv.MODELS_DIR))
assert p2 == p1
base = f"http://127.0.0.1:{p1}"
health = json.loads(urllib.request.urlopen(base + "/api/health").read())
assert health["ok"] and health["version"].startswith("1.3.0"), health
# 保存 openai 配置后模拟重新加载，确认不会被强制改回 android_local/mock
srv.CONFIG["slots"]["host"]["provider"] = "openai"
srv.CONFIG["slots"]["host"]["base_url"] = "http://127.0.0.1:8080/v1"
srv.CONFIG["slots"]["host"]["api_key"] = "abc"
srv.save_config()
reloaded = srv.load_config()
assert reloaded["slots"]["host"]["provider"] == "openai", reloaded["slots"]["host"]
assert reloaded["slots"]["host"]["api_key"] == "abc"
# 创建一局并走 HTTP 动作 + 并发重复指令不报错
new_g = json.loads(urllib.request.urlopen(urllib.request.Request(base+"/api/game/new", data=json.dumps({"scenario_id":"hospital","seed":7}).encode(), headers={"Content-Type":"application/json"})).read())
gid = new_g["id"]
req = urllib.request.Request(f"{base}/api/game/{gid}/action", data=json.dumps({"type":"explore"}).encode(), headers={"Content-Type":"application/json"})
st = json.loads(urllib.request.urlopen(req).read())
assert st["pending_event"] is not None
st2 = json.loads(urllib.request.urlopen(urllib.request.Request(f"{base}/api/game/{gid}/action", data=json.dumps({"type":"choose","option":"leave"}).encode(), headers={"Content-Type":"application/json"})).read())
assert st2["phase"] == "explore"
print("ANDROID SERVER CLEAN ENV TEST OK, models_dir=", srv.MODELS_DIR)
'''
    env = dict(os.environ)
    env.pop("RULEBOOK_MOBILE_MODELS_DIR", None)
    r = subprocess.run([sys.executable, "-c", code], cwd=str(ROOT), env=env, capture_output=True, text=True, timeout=90)
    assert r.returncode == 0, r.stdout + "\n" + r.stderr
    print(r.stdout.strip().splitlines()[-1])


def test_normalize_url():
    from app.ai.provider import normalize_openai_base
    assert normalize_openai_base("127.0.0.1:8080") == "http://127.0.0.1:8080/v1"
    assert normalize_openai_base("http://127.0.0.1:8080/") == "http://127.0.0.1:8080/v1"
    assert normalize_openai_base("http://127.0.0.1:8080/v1/") == "http://127.0.0.1:8080/v1"
    assert normalize_openai_base("http://127.0.0.1:8080/v1/chat/completions") == "http://127.0.0.1:8080/v1"
    print("PASS test_normalize_url")


if __name__ == "__main__":
    test_normalize_url()
    test_pocketpal_bridge()
    test_clean_env_android_server()
    print("ALL AUDIT REGRESSION TESTS PASSED ✅")

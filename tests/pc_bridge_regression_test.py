#!/usr/bin/env python3
"""「连接电脑游玩」回归测试：PC 端 OpenAI 兼容代理 + 安卓侧令牌/槽位映射。

运行：python tests/pc_bridge_regression_test.py
"""
from __future__ import annotations

import copy
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

PASS = []


def ok(name: str, detail: str = ""):
    PASS.append(name)
    print(f"PASS {name}{(' : ' + detail) if detail else ''}")


def test_v1_models():
    from fastapi.testclient import TestClient
    import app.main as main

    c = TestClient(main.app)
    r = c.get("/v1/models")
    assert r.status_code == 200
    data = r.json()
    assert data["object"] == "list" and data["data"], "模型列表不能为空"
    ids = {d["id"] for d in data["data"]}
    assert "host" in ids, "应包含槽位名以便安卓按槽位映射"
    assert "qwen2.5:3b" in ids, "应包含已配置的模型名"
    assert all(d["owned_by"] == "rulebook-pc" for d in data["data"])
    ok("test_v1_models", f"返回 {len(data['data'])} 个条目，含槽位名与模型名")


def test_v1_chat_completions():
    from fastapi.testclient import TestClient
    import app.main as main

    captured = {}

    async def fake_chat_once(sc, messages, cfg):
        captured["sc"] = dict(sc)
        captured["messages"] = messages
        return "我怀疑老周不是人。", "fake/tag"

    orig = main.chat_once
    main.chat_once = fake_chat_once
    try:
        c = TestClient(main.app)
        body = {"model": "survivor_2", "messages": [
            {"role": "system", "content": "你是陈默"},
            {"role": "user", "content": "轮到你开口了"},
        ], "temperature": 0.55, "max_tokens": 321}
        r = c.post("/v1/chat/completions", json=body)
        assert r.status_code == 200, r.text
        obj = r.json()
        assert obj["object"] == "chat.completion"
        assert obj["choices"][0]["message"]["content"] == "我怀疑老周不是人。"
        assert obj["choices"][0]["message"]["role"] == "assistant"
        assert obj["model"] == "survivor_2"
        assert "usage" in obj and "id" in obj
        # 槽位映射精确命中
        assert captured["sc"]["model"] == "llama3.2:3b", f"槽位映射错误: {captured['sc']}"
        assert captured["sc"]["temperature"] == 0.55 and captured["sc"]["max_tokens"] == 321
        assert len(captured["messages"]) == 2
        # 采样参数只改副本，不污染全局 CONFIG
        assert main.CONFIG["slots"]["survivor_2"]["temperature"] == 0.7
        assert main.CONFIG["slots"]["survivor_2"]["max_tokens"] == 150
        ok("test_v1_chat_completions", "标准 OpenAI 响应；按槽位名精确映射；参数不污染全局配置")
    finally:
        main.chat_once = orig


def test_slot_resolution_and_self_guard():
    from fastapi.testclient import TestClient
    import app.main as main

    assert main._proxy_slot("host")["model"] == "qwen2.5:3b"
    assert main._proxy_slot("qwen2.5:1.5b")["model"] == "qwen2.5:1.5b"
    assert main._proxy_slot("pc-model") is not None  # 兜底到第一个真实槽位
    # 自引用：指向本服务 /v1 的 openai 槽位必须被识别并跳过
    sc = {"provider": "openai", "model": "loop", "base_url": f"http://127.0.0.1:{main.DEFAULT_PORT}/v1"}
    assert main._self_referential(sc) is True
    orig = copy.deepcopy(main.CONFIG["slots"])
    try:
        for v in main.CONFIG["slots"].values():
            v["provider"] = "openai"
            v["base_url"] = f"http://127.0.0.1:{main.DEFAULT_PORT}/v1"
        assert main._proxy_slot("host") is None, "全自引用时不应选中任何槽位"
        v1 = TestClient(main.app)
        assert v1.post("/v1/chat/completions", json={"messages": [{"role": "user", "content": "hi"}]}).status_code == 503
        ok("test_slot_resolution_and_self_guard", "槽位名/模型名/兜底解析正确；自引用防护生效，无递归")
    finally:
        main.CONFIG["slots"] = orig


def test_v1_token_guard():
    from fastapi.testclient import TestClient
    import app.main as main

    original = main.API_TOKEN
    main.API_TOKEN = "bridge-token"
    try:
        c = TestClient(main.app)
        assert c.get("/v1/models").status_code == 401, "/v1/models 也需鉴权"
        assert c.post("/v1/chat/completions", json={"messages": [{"role": "user", "content": "hi"}]}).status_code == 401
        # Bearer 通道正是安卓 apiKey 走的路径
        assert c.get("/v1/models", headers={"Authorization": "Bearer bridge-token"}).status_code == 200
        ok("test_v1_token_guard", "代理端点受令牌保护；Bearer（安卓 apiKey）通道可用")
    finally:
        main.API_TOKEN = original


def test_proxy_errors():
    from fastapi.testclient import TestClient
    import app.main as main

    c = TestClient(main.app)
    assert c.post("/v1/chat/completions", content=b"not json",
                  headers={"Content-Type": "application/json"}).status_code == 400
    assert c.post("/v1/chat/completions", json={"messages": []}).status_code == 400
    assert c.post("/v1/chat/completions", json={
        "messages": [{"role": "user", "content": "hi"}], "temperature": "abc"}).status_code == 400
    orig = main.chat_once

    async def boom(sc, messages, cfg):
        raise RuntimeError("ollama 未启动")

    main.chat_once = boom
    try:
        r = c.post("/v1/chat/completions", json={"messages": [{"role": "user", "content": "hi"}]})
        assert r.status_code == 503 and "error" in r.json(), "推理失败应返回可降级的 503"
        ok("test_proxy_errors", "非法请求 400；推理异常 503 供安卓落回离线人格")
    finally:
        main.chat_once = orig


def test_android_connect_pc_static():
    s = (ROOT / "android/app/src/main/java/com/rulebook/game/MainActivity.kt").read_text(encoding="utf-8")
    assert 'getQueryParameter("token")' in s, "未解析 ?token="
    assert "substringBefore(\"?\")" in s, "未从 baseUrl 去掉查询串"
    assert "model = k," in s, "未按槽位名映射 PC 模型槽位"
    assert "apiKey = token" in s, "令牌未透传到 apiKey（Bearer）"
    assert 'provider = "openai"' in s and '"/v1"' in s
    ls = (ROOT / "android/app/src/main/java/com/rulebook/game/ui/LaunchScreen.kt").read_text(encoding="utf-8")
    assert "?token=" in ls and "--lan" in ls, "界面未提示带令牌地址与电脑端开关"
    ok("test_android_connect_pc_static", "Kotlin 侧令牌解析、槽位映射与界面提示均在位（仅静态检查）")


if __name__ == "__main__":
    test_v1_models()
    test_v1_chat_completions()
    test_slot_resolution_and_self_guard()
    test_v1_token_guard()
    test_proxy_errors()
    test_android_connect_pc_static()
    print(f"\nALL {len(PASS)} PC BRIDGE REGRESSION TESTS PASSED ✅")

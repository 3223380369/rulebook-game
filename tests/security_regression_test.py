#!/usr/bin/env python3
"""安全加固回归测试：默认本机绑定、局域网令牌、CORS 收敛、签名密钥外置。

运行：python tests/security_regression_test.py
"""
from __future__ import annotations

import os
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

PASS = []


def ok(name: str, detail: str = ""):
    PASS.append(name)
    print(f"PASS {name}{(' : ' + detail) if detail else ''}")


def test_default_local_only():
    from app import config
    from fastapi.testclient import TestClient
    from app.main import app

    assert config.DEFAULT_HOST == "127.0.0.1", f"默认绑定地址为 {config.DEFAULT_HOST}"
    assert config.LAN_MODE is False
    assert config.API_TOKEN == "", "本机模式不应自动生成令牌"
    assert config.CORS_ORIGINS == [], "CORS 白名单默认应为空"
    c = TestClient(app)
    r = c.get("/api/templates")
    assert r.status_code == 200, "本机模式应免令牌直接可玩"
    h = c.get("/api/health").json()
    assert h.get("auth_required") is False and h.get("lan_mode") is False
    ok("test_default_local_only", "默认 127.0.0.1、免令牌可玩、health 标注无鉴权")


def test_token_guard():
    from fastapi.testclient import TestClient
    import app.main as main

    original = main.API_TOKEN
    main.API_TOKEN = "test-token-123"  # 模拟局域网模式生成的令牌
    try:
        c = TestClient(app := main.app)
        assert c.get("/api/templates").status_code == 401, "无令牌的 API 应被拒绝"
        assert c.get("/api/templates", headers={"X-Rulebook-Token": "wrong"}).status_code == 401
        assert c.put("/api/models", json={"slots": {}}).status_code == 401, "写接口也必须校验"
        assert c.get("/api/templates", headers={"X-Rulebook-Token": "test-token-123"}).status_code == 200
        assert c.get("/api/templates", headers={"Authorization": "Bearer test-token-123"}).status_code == 200
        assert c.get("/api/health").status_code == 200, "health 探针应放行供 APK 探测"
        assert c.get("/").status_code == 200, "前端页面应能打开以提示令牌"
        body = c.get("/api/templates").json()
        assert "访问令牌" in body.get("error", ""), "401 应给出可操作的中文提示"
        ok("test_token_guard", "无/错令牌 401；Header 与 Bearer 均可用；health 与首页放行")
    finally:
        main.API_TOKEN = original


def test_cors_restricted():
    from fastapi.testclient import TestClient
    from app.main import app

    c = TestClient(app)
    r = c.get("/api/health", headers={"Origin": "http://evil.example"})
    acao = r.headers.get("access-control-allow-origin")
    assert acao != "*", f"CORS 仍全开: {acao}"
    assert acao is None or acao == "", f"非白名单来源不应获准跨域: {acao}"
    src = (ROOT / "app/main.py").read_text(encoding="utf-8")
    assert 'allow_origins=["*"]' not in src, "源码里仍存在 CORS 全开"
    assert "CORS_ORIGINS" in src
    ok("test_cors_restricted", "非白名单 Origin 无跨域头，源码无 allow_origins=*")


def test_lan_mode_token_generation():
    code = "from app import config; print(config.LAN_MODE, config.API_TOKEN, config.DEFAULT_HOST)"
    env = dict(os.environ)
    env.pop("RULEBOOK_TOKEN", None)
    env["RULEBOOK_HOST"] = "0.0.0.0"
    r = subprocess.run([sys.executable, "-c", code], cwd=str(ROOT), env=env,
                       capture_output=True, text=True, timeout=30)
    assert r.returncode == 0, r.stderr
    lan, token, host = r.stdout.strip().split()
    assert lan == "True" and host == "0.0.0.0" and len(token) >= 12, f"异常: {r.stdout}"
    env["RULEBOOK_TOKEN"] = "my-fixed-token"
    r2 = subprocess.run([sys.executable, "-c", code], cwd=str(ROOT), env=env,
                        capture_output=True, text=True, timeout=30)
    assert r2.stdout.strip().split()[1] == "my-fixed-token"
    ok("test_lan_mode_token_generation", "局域网模式自动生成令牌；环境变量可固定令牌")


def test_no_hardcoded_bind():
    for rel in ("run_dev.py", "packaging/launcher.py"):
        s = (ROOT / rel).read_text(encoding="utf-8")
        assert 'host="0.0.0.0"' not in s, f"{rel} 仍硬编码 0.0.0.0"
        assert "DEFAULT_HOST" in s, f"{rel} 未使用配置中的绑定地址"
        assert "API_TOKEN" in s and "?token=" in s, f"{rel} 未打印带令牌地址"
    assert "--lan" in (ROOT / "run_dev.py").read_text(encoding="utf-8")
    ok("test_no_hardcoded_bind", "两个启动入口均改用 DEFAULT_HOST 且打印令牌地址")


def test_frontend_token_header():
    a = (ROOT / "app/static/game.js").read_text(encoding="utf-8")
    b = (ROOT / "android/app/src/main/assets/web/game.js").read_text(encoding="utf-8")
    for name, s in (("PC", a), ("安卓内置", b)):
        assert "X-Rulebook-Token" in s, f"{name} 前端未携带令牌头"
        assert "rulebook_token" in s and "401" in s, f"{name} 前端未处理令牌持久化/401 提示"
    assert a == b, "双份前端 game.js 漂移"
    ok("test_frontend_token_header", "双份前端均携带令牌头且与 ?token= / localStorage 联动")


def test_signing_secrets_removed():
    assert not (ROOT / "android/rulebook.keystore").exists(), "keystore 仍在仓库中"
    gradle = (ROOT / "android/app/build.gradle.kts").read_text(encoding="utf-8")
    assert "rulebook2026" not in gradle, "build.gradle 仍有明文密码"
    assert "keystore.properties" in gradle and "hasCustomKeystore" in gradle
    gi = (ROOT / ".gitignore").read_text(encoding="utf-8")
    assert "*.keystore" in gi and "android/keystore.properties" in gi
    assert (ROOT / "android/keystore.properties.example").exists()
    wf = (ROOT / ".github/workflows/build-clients.yml").read_text(encoding="utf-8")
    assert "RELEASE_KEYSTORE_BASE64" in wf and "base64 -d" in wf
    import yaml
    d = yaml.safe_load(wf)
    steps = d["jobs"]["build-android-apk"]["steps"]
    assert any(s.get("name") == "Configure release signing (optional)" for s in steps)
    ok("test_signing_secrets_removed", "密钥文件/明文密码已移除；外置配置、示例与 CI Secrets 就位")


def test_python_engine_sync():
    import filecmp
    a, b = ROOT / "app", ROOT / "android/app/src/main/python/app"
    fa = {p.relative_to(a) for p in a.rglob("*") if p.is_file() and "__pycache__" not in p.parts and "static" not in p.parts}
    fb = {p.relative_to(b) for p in b.rglob("*") if p.is_file() and "__pycache__" not in p.parts}
    assert fa == fb, "双份 Python 文件集合不一致"
    diff = [str(r) for r in (fa & fb) if not filecmp.cmp(a / r, b / r, shallow=False)]
    assert not diff, f"双份代码漂移: {diff}"
    ok("test_python_engine_sync", "PC 与安卓内置 Python 引擎逐文件一致")


if __name__ == "__main__":
    test_default_local_only()
    test_token_guard()
    test_cors_restricted()
    test_lan_mode_token_generation()
    test_no_hardcoded_bind()
    test_frontend_token_header()
    test_signing_secrets_removed()
    test_python_engine_sync()
    print(f"\nALL {len(PASS)} SECURITY REGRESSION TESTS PASSED ✅")

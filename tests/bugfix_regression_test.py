#!/usr/bin/env python3
"""P0/P1 修复回归测试：逐条验证代码级隐患清单里的可复现 bug 已被修掉。

运行：python tests/bugfix_regression_test.py
"""
from __future__ import annotations

import asyncio
import inspect
import random
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

PASS = []


def ok(name: str, detail: str = ""):
    PASS.append(name)
    print(f"PASS {name}{(' : ' + detail) if detail else ''}")


def mock_cfg() -> dict:
    slots = {k: {"provider": "mock", "model": "离线人格"} for k in
             ("host", "survivor_1", "survivor_2", "survivor_3", "survivor_4", "survivor_5")}
    return {"slots": slots, "timeout_seconds": 1}


# ---------- B1 投票候选编号与解析一致 ----------
def test_b1_vote_numbering():
    from app.ai import director as D
    from app.ai.director import Director

    candidates = [{"id": f"P{i}", "name": n, "is_anomaly_secret": False} for i, n in
                  enumerate(["林晚", "陈默", "老周", "苏叶", "阿凯"], 1)]
    p = {"id": "P2", "name": "陈默", "slot": "survivor_2", "beliefs": [],
         "suspicion": {}, "is_anomaly": False}
    captured = {}

    async def fake_chat_once(sc, messages, cfg):
        captured["user"] = messages[1]["content"]
        return '{"vote": 3, "reason": "编号对齐测试"}', "fake/model"

    orig = D.chat_once
    D.chat_once = fake_chat_once
    try:
        # provider 非 mock 才会走 chat_once（此处由 fake 接管）
        d = Director({"slots": {"survivor_2": {"provider": "openai", "model": "fake"}},
                      "timeout_seconds": 1})
        rules = [{"id": "R1", "num": 1, "text": "不要回头"}]
        target, _ = asyncio.run(d.vote(p, candidates, {"turn": 1, "recent_logs": []}, rules))
        # 从提示词里读出"编号 3"显示给模型的名字
        shown = [ln for ln in captured["user"].splitlines() if ln.strip().startswith("3. ")][0].split(". ", 1)[1]
        name_of = {c["id"]: c["name"] for c in candidates}
        assert name_of[target] == shown, f"模型看到 3.={shown}，实际解析成 {name_of.get(target)}（编号错位）"
        ok("test_b1_vote_numbering", f"vote=3 -> {shown} 一致")
    finally:
        D.chat_once = orig


# ---------- B2 局清理按创建序 ----------
def test_b2_game_lru():
    from fastapi.testclient import TestClient
    from app.main import app

    c = TestClient(app)
    gids = [c.post("/api/game/new", json={"seed": 1000 + i}).json()["id"] for i in range(21)]
    newest = c.get(f"/api/game/{gids[-1]}")
    oldest = c.get(f"/api/game/{gids[0]}")
    assert newest.status_code == 200, "最新创建的局被误删"
    assert oldest.status_code == 404, "最旧的局没有被清理"
    ok("test_b2_game_lru", "21 局后最新局可访问、最旧局已清理")


# ---------- B3 空规则不崩溃 ----------
def test_b3_empty_rules():
    from app.engine.game import Game
    from app.ai.director import Director

    cfg = mock_cfg()
    g = Game({"custom_rules": ["a", "b"], "custom_rules_mode": "replace", "seed": 7},
             cfg, Director(cfg))
    assert len(g.rules) > 0, "空规则未回退模板"
    asyncio.run(g._end_explore())
    assert g.phase == "judge", f"未进入审判阶段: {g.phase}"
    ok("test_b3_empty_rules", f"回退 {len(g.rules)} 条模板规则，夜间结算无异常")


# ---------- B4 离线人格 seed 生效 ----------
def test_b4_offline_seed():
    from app.engine.game import Game
    from app.ai.director import Director
    from app.ai.mock_brain import mock_vote, MockBrain

    cfg = mock_cfg()
    votes, speeches = set(), set()
    for seed in (11, 22, 33, 44, 55, 66):
        g = Game({"seed": seed}, cfg, Director(cfg))
        ctx = g._context()
        assert ctx.get("seed") == seed, "_context 未透传 seed"
        ctx["turn"] = 1
        cands = [{"id": x["id"], "name": x["name"]} for x in g.ai_players]
        votes.add(mock_vote(g.ai_players[0], cands, ctx))
        speeches.add(MockBrain().speak(g.ai_players[0], ctx))
    assert len(votes) > 1, "不同 seed 离线投票完全相同"
    assert len(speeches) > 1, "不同 seed 离线发言完全相同"
    ok("test_b4_offline_seed", f"6 个 seed 产生 {len(votes)} 种投票 / {len(speeches)} 种发言")


# ---------- G1 hint_true 不再是确定性答案 ----------
def test_g1_hint_noise():
    from app.engine.rules import parse_rules, resolve_option

    rules = parse_rules(["不要在午夜照镜子", "听到三声敲门才能开门", "穿蓝色制服的可以相信",
                         "千万别回头", "午夜后必须关灯", "不要喝递来的水"], 7, "mixed")
    hit = total = 0
    for r in rules:
        for s in range(60):
            res = resolve_option(r, "leave", random.Random(r["id"] + str(s)))
            hit += int(res["hint_true"] == r["is_true"])
            total += 1
    ratio = hit / total
    assert 0.60 < ratio < 0.85, f"hint_true 准确率 {ratio:.3f}，应为带噪声软线索（约 0.72）"
    assert "未必靠谱" in resolve_option(rules[0], "leave", random.Random(1))["text"]
    ok("test_g1_hint_noise", f"leave 提示准确率 {ratio:.1%}（原为 100%）")


# ---------- 静态：G3 / 双端一致 / 安卓修复 ----------
def test_static_guards():
    src = (ROOT / "app/engine/game.py").read_text(encoding="utf-8")
    assert 'not (leaders[0] == "me" and top_n < 2)' in src, "G3 玩家放逐票数门槛缺失"

    # 双份 Python 引擎保持一致（排除缓存）
    import filecmp
    a, b = ROOT / "app", ROOT / "android/app/src/main/python/app"
    skip = {"__pycache__", "static", "*.pyc"}
    fa = {p.relative_to(a) for p in a.rglob("*.py") if "__pycache__" not in p.parts}
    fb = {p.relative_to(b) for p in b.rglob("*.py") if "__pycache__" not in p.parts}
    assert fa == fb, "双份 Python 文件集合不一致"
    for rel in fa:
        assert filecmp.cmp(a / rel, b / rel, shallow=False), f"双份代码漂移: {rel}"
    ok("test_static_guards", "G3 门槛存在；双份 Python 引擎逐文件一致")

    kt = (ROOT / "android/app/src/main/java/com/rulebook/game/engine/GameEngine.kt").read_text(encoding="utf-8")
    assert "collectAiVotes(aliveAis()" in kt, "安卓未接上并行投票入口"
    assert "!(leaders[0] == \"me\" && topN < 2)" in kt, "安卓 G3 门槛缺失"
    dr = (ROOT / "android/app/src/main/java/com/rulebook/game/ai/Director.kt").read_text(encoding="utf-8")
    assert "): List<Pair<String, String>> = coroutineScope {" in dr and ".awaitAll()" in dr, "collectAiVotes 未并行化"
    rt = (ROOT / "android/app/src/main/java/com/rulebook/game/native/LocalModelRuntime.kt").read_text(encoding="utf-8")
    assert "nativeCancel" in rt and "future.get(100" in rt and "executor.execute {" in rt, "JNI 生命周期/超时修复缺失"
    cpp = (ROOT / "android/app/src/main/cpp/llama_bridge.cpp").read_text(encoding="utf-8")
    assert "prefill aborted" in cpp, "C++ prefill deadline 缺失"
    ok("test_static_guards_android", "Kotlin/C++ 修复点均在位（仅静态检查，未实机编译）")


if __name__ == "__main__":
    test_b1_vote_numbering()
    test_b2_game_lru()
    test_b3_empty_rules()
    test_b4_offline_seed()
    test_g1_hint_noise()
    test_static_guards()
    print(f"\nALL {len(PASS)} BUGFIX REGRESSION TESTS PASSED ✅")

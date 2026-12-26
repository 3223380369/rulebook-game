#!/usr/bin/env python3
"""全流程冒烟测试：模拟玩家完整打多局直到结局，验证游戏闭环、规则注入与模型降级兜底。"""
from __future__ import annotations

import os
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from fastapi.testclient import TestClient
from app.main import app, CONFIG


def run():
    # 槽位一半 mock 一半 ollama（沙箱无 ollama 服务，测试离线自动降级且不中断）
    for i, sc in enumerate(CONFIG["slots"].values()):
        sc["provider"] = "mock" if i % 2 == 0 else "ollama"

    client = TestClient(app)
    assert client.get("/api/health").json()["ok"]
    tpls = client.get("/api/templates").json()["templates"]
    assert len(tpls) == 4

    custom = [
        "晚上十一点后听到敲门声，请在心里默数七下再去开门",
        "穿黄色雨衣的人不会害你，把门给他打开",
        "听到有人喊你的名字时，绝对不能回头也不能答应",
        "如果灯光变成血红色，立刻捂住左眼",
        "镜子里的人比你先笑的话，马上砸碎镜子",
        "这条规则被篡改过，请不要相信第七条",
        "楼梯间数台阶数到十三级时，倒退回原位",
        "不要相信自称主持人以外的人告诉你哪条规则是假的",
    ]
    r = client.post("/api/game/new", json={
        "scenario_id": "hospital", "custom_rules": custom,
        "custom_rules_mode": "replace", "corruption_mode": "mixed", "nights_to_survive": 3,
        "seed": 2026,
    })
    assert r.status_code == 200, r.text
    st = r.json()
    gid = st["id"]
    # 验证用户规则全部保留进入守则
    rule_texts = [x["text"] for x in st["rules"]]
    for c in custom:
        assert c in rule_texts, f"用户规则未进入游戏: {c}"
    assert st["phase"] == "explore"

    guard = 0
    explored_rooms = set()
    while st["phase"] != "ended" and guard < 120:
        guard += 1
        can = st["can"]
        if st["phase"] == "explore":
            if st["pending_event"]:
                st = client.post(f"/api/game/{gid}/action", json={"type": "choose", "option": "obey"}).json()
            elif can.get("explore") and st["current_room"] not in explored_rooms:
                st = client.post(f"/api/game/{gid}/action", json={"type": "explore"}).json()
            elif can.get("search"):
                st = client.post(f"/api/game/{gid}/action", json={"type": "search"}).json()
            elif can.get("move"):
                other = next((rm for rm in st["rooms"] if rm["id"] not in explored_rooms), None)
                if other and st["current_room"] not in explored_rooms:
                    explored_rooms.add(st["current_room"])
                    st = client.post(f"/api/game/{gid}/action", json={"type": "move", "room": other["id"]}).json()
                else:
                    explored_rooms.add(st["current_room"])
                    st = client.post(f"/api/game/{gid}/action", json={"type": "end_explore"}).json()
            elif can.get("end_explore"):
                st = client.post(f"/api/game/{gid}/action", json={"type": "end_explore"}).json()
            else:
                st = client.post(f"/api/game/{gid}/action", json={"type": "end_explore"}).json()
        elif st["phase"] == "judge":
            if can.get("vote"):
                alive = [p for p in st["ai_players"] if p["alive"]]
                target = alive[0]["id"] if guard % 2 == 0 else "skip"
                st = client.post(f"/api/game/{gid}/action", json={"type": "vote", "target": target}).json()
            else:
                # 试一次发言触发 AI 讨论（降级兜底）
                if guard % 2 == 1 and st.get("_chatted") != st["turn"]:
                    st["_chatted"] = st["turn"]
                    st = client.post(f"/api/game/{gid}/action", json={"type": "speak", "text": "我觉得第1条是真的，大家别信那个让我们开门的！"}).json()
                    continue
                break

    print(f"Game 1 finished in {guard} steps, phase={st['phase']}, turn={st['turn']}, san={st['san']}")
    if st["result"]:
        print("结局：", st["result"]["title"], "| 胜负:", st["result"]["win"])
        print("真相条数：", len(st["result"]["truths"]), "异常：", st["result"]["anomalies"])
    # 断言游戏日志中出现了玩家自定义规则原文与 AI 对话
    texts = "\n".join(l["text"] for l in st["logs"])
    assert any(k in texts for k in ["规则", "守则"]), "缺少规则文本"
    assert any(l["kind"] == "chat" for l in st["logs"]), "缺少 AI 群像发言"
    assert st["phase"] == "ended", f"测试结束但未达结局 phase={st['phase']}"

    # 再快速模拟 5 局不同种子，确保没有未捕获异常、均能正常流转结束
    for seed in (11, 22, 33, 44, 55):
        g2 = client.post("/api/game/new", json={"scenario_id": "apartment", "seed": seed}).json()
        gid2 = g2["id"]
        for step in range(90):
            if g2["phase"] == "ended":
                break
            if g2["phase"] == "explore":
                if g2["pending_event"]:
                    opt = g2["pending_event"]["options"][seed % 3]["id"]
                    g2 = client.post(f"/api/game/{gid2}/action", json={"type": "choose", "option": opt}).json()
                elif g2["can"]["end_explore"]:
                    g2 = client.post(f"/api/game/{gid2}/action", json={"type": "end_explore"}).json()
                else:
                    g2 = client.post(f"/api/game/{gid2}/action", json={"type": "explore"}).json()
            else:
                if g2["can"]["vote"]:
                    g2 = client.post(f"/api/game/{gid2}/action", json={"type": "vote", "target": "skip"}).json()
                else:
                    break
        assert g2["phase"] == "ended", f"seed={seed} 未能在预算步数内结束: {g2['phase']} turn={g2['turn']}"
        print(f"Seed {seed}: 正常结束 -> {g2['result']['title']}")

    # 前端静态资源可达
    assert "守则" in client.get("/").text
    assert client.get("/static/game.js").status_code == 200
    print("ALL SMOKE TESTS PASSED ✅")


if __name__ == "__main__":
    run()

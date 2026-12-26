"""多角色 AI 调度：并行调用不同本地模型、主持人播报、投票 JSON 解析与超时降级。"""
from __future__ import annotations

import asyncio
import json
import re
import time
from typing import Any

from .provider import chat_once, probe_provider, LLMError
from .mock_brain import MockBrain, mock_vote
from .prompts import HOST_PROMPT, SURVIVOR_PERSONAS, NORMAL_TASK, VOTE_TASK

mock = MockBrain()


def belief_text(rules: list[dict], bel_ids: list[str]) -> str:
    lines = []
    for r in rules:
        if r["id"] in bel_ids:
            lines.append(f"- 第{r['num']}条：{r['text']}")
    return "\n".join(lines) or "（你只记得大家都很危险，没记住具体条目）"


class Director:
    def __init__(self, cfg: dict):
        self.cfg = cfg
        self.slot_status: dict[str, dict] = {}
        self._mock_on_error = True  # 任何模型离线自动兜底，保证游戏不中断

    def get_slot(self, slot: str) -> dict:
        return self.cfg["slots"].get(slot, {})

    async def probe_all(self) -> dict[str, dict]:
        async def one(s, sc):
            st = await probe_provider(sc, self.cfg)
            if s in self.slot_status and self.slot_status[s].get("last_call"):
                st["last_call"] = self.slot_status[s]["last_call"]
            return s, st
        res = await asyncio.gather(*(one(s, sc) for s, sc in self.cfg["slots"].items()))
        return dict(res)

    async def _gen(self, slot: str, messages: list[dict]) -> str:
        sc = self.get_slot(slot)
        if sc.get("provider") == "mock":
            return ""
        t0 = time.time()
        try:
            txt, model_tag = await chat_once(sc, messages, self.cfg)
            self.slot_status[slot] = {
                "last_call": f"{model_tag} · {time.time() - t0:.1f}s · 真实模型",
                "healthy": True,
            }
            if txt:
                return txt
            raise LLMError("模型返回了空内容")
        except Exception as e:  # noqa: BLE001
            self.slot_status[slot] = {
                "last_call": f"离线兜底（{type(e).__name__}）",
                "healthy": False,
            }
            return ""

    async def speak_batch(self, players: list[dict], context: dict, cfg_lookup_rules: list[dict]) -> dict[str, str]:
        async def one(p: dict) -> tuple[str, str]:
            slot = p["slot"]
            sys_prompt = SURVIVOR_PERSONAS[slot]
            task = NORMAL_TASK.format(
                belief_rules=belief_text(cfg_lookup_rules, p["beliefs"]),
                recent_logs="\n".join(context.get("recent_logs", [])[-8:]),
            )
            extra = ""
            if p["is_anomaly"]:
                # 明确告知异常身份，要求暗中带节奏
                extra = "\n【隐藏身份确认】你体内有东西在清醒——你【就是异常】，严格执行规则 3 的误导策略，但伪装好自己。\n"
            if context.get("player_speech"):
                extra += f"\n【刚刚人类玩家对大家说】：{context['player_speech']}\n请优先回应玩家的话。"
            msgs = [
                {"role": "system", "content": sys_prompt + "\n" + task + extra},
                {"role": "user", "content": "轮到你开口了，按格式直接说话："},
            ]
            txt = await self._gen(slot, msgs)
            if not txt:
                txt = mock.speak(p, context)
            return p["id"], txt[:220]

        pairs = await asyncio.gather(*(one(p) for p in players))
        return dict(pairs)

    async def narrate(self, summary_prompt: str, fallback: str) -> str:
        msgs = [
            {"role": "system", "content": HOST_PROMPT},
            {"role": "user", "content": summary_prompt},
        ]
        txt = await self._gen("host", msgs)
        return txt[:240] if txt else fallback

    async def vote(self, p: dict, candidates: list[dict], context: dict, rules: list[dict]) -> tuple[str, str]:
        cand_str = "\n".join(f"{i + 1}. {c['name']}" for i, c in enumerate(candidates) if c["id"] != p["id"])
        alive_cands = [c for c in candidates if c["id"] != p["id"]]
        task = VOTE_TASK.format(
            persona=SURVIVOR_PERSONAS[p["slot"]].split("，")[0],
            belief_rules=belief_text(rules, p["beliefs"]),
            recent_logs="\n".join(context.get("recent_logs", [])[-8:]),
            candidates=cand_str,
        )
        sys_p = "你在投票环节。严格只输出 JSON，不要多余文字。" + ("\n记住你是异常，请投给一个看起来最清醒、最有威胁的正常人，理由要像普通人怀疑对方。" if p["is_anomaly"] else "")
        txt = await self._gen(p["slot"], [{"role": "system", "content": sys_p}, {"role": "user", "content": task}])
        if txt:
            m = re.search(r"\{.*?\}", txt, re.S)
            if m:
                try:
                    obj = json.loads(m.group(0))
                    idx = int(obj.get("vote", 0)) - 1
                    if 0 <= idx < len(alive_cands):
                        return alive_cands[idx]["id"], str(obj.get("reason", "直觉"))[:50]
                    if str(obj.get("vote")).lower() in ("0", "skip", "跳过"):
                        return "skip", str(obj.get("reason", "再观察"))[:50]
                except Exception:  # noqa: BLE001
                    pass
        return mock_vote(p, candidates, {**context, "turn": context.get("turn", 1)})

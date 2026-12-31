"""《守则》核心游戏状态机：规则怪谈解谜探索 + AI 幸存者群像 + 夜间规则审判（投票放逐）融合。"""
from __future__ import annotations

import asyncio
import random
import threading
import time
import uuid
from typing import Any

from app.engine.scenarios import SCENARIOS
from app.engine.rules import parse_rules, build_events_for_room, resolve_option
from app.ai.director import Director
from app.ai.prompts import SURVIVOR_PERSONAS

ROOM_RULE_TAGS = list(SURVIVOR_PERSONAS.keys())


class Game:
    def __init__(self, req: dict, cfg: dict, director: Director):
        self.id = uuid.uuid4().hex[:10]
        self.lock = threading.RLock()
        self.cfg = cfg
        self.director = director
        seed = int(req.get("seed") or random.randint(1, 999999))
        self.seed = seed
        self.rng = random.Random(seed)

        sc_id = req.get("scenario_id", "hospital")
        base = next((s for s in SCENARIOS if s["id"] == sc_id), SCENARIOS[0])
        self.scenario = base
        self.title = req.get("title") or f"{base['name']}·怪谈副本"
        self.mode_label = {"explore": "解谜探索", "judge": "规则审判", "group": "幸存者群像"}

        # 规则：用户自定义规则 与 模板规则融合
        custom = [r for r in (req.get("custom_rules") or []) if str(r).strip()]
        mode = req.get("custom_rules_mode", "append")
        raw_rules = (custom if mode == "replace" and custom else (base["rules"] + custom))
        if not raw_rules:
            raw_rules = base["rules"]
        corruption_mode = req.get("corruption_mode", "mixed")
        self.rules = parse_rules(raw_rules, seed, corruption_mode)
        if not self.rules:
            # 自定义规则清洗后可能全被丢弃（如 replace 模式只给 "a"/"b"），回退模板保证后续可玩
            self.rules = parse_rules(base["rules"], seed, corruption_mode)

        self.max_turns = max(2, min(7, int(req.get("nights_to_survive", 4))))
        self.turn = 1
        self.phase = "explore"
        self.busy = False
        self.busy_label = ""
        self.san = 90
        self.max_san = 100
        self.clues = 0
        self.inventory = list(base.get("items", []))[:2]
        self.rooms = [dict(r) for r in base["rooms"]]
        self.current_room = self.rooms[0]["id"]
        self.searched: dict[str, int] = {}  # room_id -> turn
        self.room_explores: dict[str, int] = {}  # "turn:room_id" -> count
        self.used_rule_events: list[str] = []
        self.pending_event: dict | None = None
        self.logs: list[dict] = []
        self.votes: dict[str, str] = {}
        self.vote_reasons: dict[str, str] = {}
        self.result: dict | None = None
        self.beat = 0
        self.difficulty = req.get("difficulty", "normal")

        n_anomaly = 2 if (self.difficulty == "hard" or (self.max_turns >= 5 and len(self.rules) >= 6)) else 1
        n_anomaly = min(n_anomaly, 3)
        names = ["林晚", "陈默", "老周", "苏叶", "阿凯"]
        slots = ["survivor_1", "survivor_2", "survivor_3", "survivor_4", "survivor_5"]
        ano_idx = set(self.rng.sample(range(5), n_anomaly))
        all_rule_ids = [r["id"] for r in self.rules]
        self.ai_players = []
        for i in range(5):
            is_ano = i in ano_idx
            # 信念片段：异常拿到的记忆偏向假规则，正常人拿到大部分真规则夹杂个别假规则
            falses = [r["id"] for r in self.rules if not r["is_true"]]
            trues = [r["id"] for r in self.rules if r["is_true"]]
            if is_ano:
                bel = list(set(falses[:3]) | set(self.rng.sample(all_rule_ids, min(2, len(all_rule_ids)))))
            else:
                pool = trues if trues else all_rule_ids
                bel = self.rng.sample(pool, min(3, len(pool)))
                if falses and self.rng.random() < 0.5:
                    bel.append(self.rng.choice(falses))
            self.ai_players.append({
                "id": f"P{i + 1}", "name": names[i], "slot": slots[i],
                "persona": SURVIVOR_PERSONAS[slots[i]],
                "is_anomaly": is_ano, "alive": True, "status": "在场",
                "revealed_role": None,
                "beliefs": list(dict.fromkeys(bel)),
                "suspicion": {f"P{j + 1}": self.rng.randint(0, 2) for j in range(5) if j != i},
                "marked": False,
            })

        self._log("system", f"【{self.title}】\n{base['background']}")
        self._log("rule", f"第 1 夜开始。墙上的守则共有 {len(self.rules)} 条（其中混有被人篡改或凭空多出来的假规则）。"
                         f"你们之中混进了 {n_anomaly} 个「它」。活过 {self.max_turns} 夜迎来黎明，或在夜间审判中放逐全部异常。"
                         f"在「探索」中验证规则真伪，在「讨论/投票」中找出异常。你的言行会影响大家对你的判断。")
        self._log("narration", self.rng.choice([
            "头顶的灯管轻轻嗡鸣了一声，墙上的守则纸角无风自动。",
            "远处传来一声很轻的关门声。你数了数在场的人，好像哪里不对。",
            "空气里浮起铁锈味，有人在低声念着墙上的某一条规则。",
        ]))

    # ---------- 日志与状态序列化 ----------
    def _log(self, kind: str, text: str, speaker: str | None = None, model_tag: str | None = None, extra: dict | None = None):
        item = {"id": len(self.logs) + 1, "turn": self.turn, "phase": self.phase,
                "kind": kind, "text": text, "speaker": speaker, "model_tag": model_tag,
                "time": time.strftime("%H:%M:%S")}
        if extra:
            item.update(extra)
        self.logs.append(item)

    def room_name(self, rid: str) -> str:
        return next((r["name"] for r in self.rooms if r["id"] == rid), rid)

    def alive_ais(self) -> list[dict]:
        return [p for p in self.ai_players if p["alive"]]

    def public_rules(self) -> list[dict]:
        return [{
            "id": r["id"], "num": r["num"], "text": r["text"],
            "public_status": r["public_status"], "polarity": r["polarity"],
            "hint_true": r.get("hint_true"),
        } for r in self.rules]

    def to_public(self) -> dict[str, Any]:
        sc = self.cfg["slots"]
        ais = []
        for p in self.ai_players:
            slot_cfg = sc.get(p["slot"], {})
            st = self.director.slot_status.get(p["slot"], {})
            ais.append({
                "id": p["id"], "name": p["name"], "slot": p["slot"], "alive": p["alive"],
                "status": p["status"], "revealed_role": p["revealed_role"],
                "model": slot_cfg.get("model", "-"), "provider": slot_cfg.get("provider", "ollama"),
                "health": ("离线人格" if slot_cfg.get("provider") == "mock" else ("离线人格兜底" if st.get("healthy") is False else "真实模型就绪/待命")),
                "persona_short": p["persona"].split("。")[0],
            })
        pe = None
        if self.pending_event:
            pe = {"title": self.pending_event["title"], "desc": self.pending_event["desc"],
                  "options": [{"id": o["id"], "label": o["label"]} for o in self.pending_event["options"]]}
        can = {"move": False, "explore": False, "choose": False, "search": False, "speak": self.phase in ("explore", "judge"),
               "end_explore": False, "vote": False, "use_item": bool(self.inventory)}
        cur_explored_cnt = self.room_explores.get(f"{self.turn}:{self.current_room}", 0)
        if self.phase == "explore" and not self.busy:
            can.update({"move": True, "explore": (not self.pending_event and cur_explored_cnt < 2),
                        "choose": bool(self.pending_event),
                        "search": self.searched.get(self.current_room) != self.turn and not self.pending_event,
                        "end_explore": not self.pending_event})
        elif self.phase == "judge" and not self.busy:
            can["vote"] = not self.votes.get("player_done", False)
        return {
            "id": self.id, "title": self.title, "scenario_name": self.scenario["name"],
            "tagline": self.scenario["tagline"], "turn": self.turn, "max_turns": self.max_turns,
            "phase": self.phase, "busy": self.busy, "busy_label": self.busy_label,
            "san": self.san, "max_san": self.max_san, "clues": self.clues,
            "inventory": self.inventory, "current_room": self.current_room,
            "current_room_name": self.room_name(self.current_room),
            "rooms": [{**r, "searched": self.searched.get(r["id"]) == self.turn,
                       "explored": self.room_explores.get(f"{self.turn}:{r['id']}", 0) >= 1,
                       "explore_full": self.room_explores.get(f"{self.turn}:{r['id']}", 0) >= 2} for r in self.rooms],
            "rules": self.public_rules(), "ai_players": ais, "pending_event": pe,
            "votes": {k: v for k, v in self.votes.items()},
            "vote_reasons": self.vote_reasons,
            "logs": self.logs[-160:], "can": can, "result": self.result,
            "n_anomaly_total": sum(1 for p in self.ai_players if p["is_anomaly"]),
            "n_anomaly_alive": sum(1 for p in self.ai_players if p["is_anomaly"] and p["alive"]),
            "model_summary": ", ".join(sorted(set(v["model"] for v in ais))),
        }

    # ---------- 内部工具 ----------
    def _context(self) -> dict:
        logs_txt = [f"[{l['kind']}] {l['speaker'] + ':' if l['speaker'] else ''}{l['text'][:120]}" for l in self.logs[-18:]]
        last_pe = ""
        for l in reversed(self.logs):
            if l.get("kind") == "event":
                last_pe = l["text"]
                break
        return {
            "beat": self.beat, "turn": self.turn, "seed": self.seed,
            "rules": self.rules, "recent_logs": logs_txt,
            "last_player_event": last_pe,
            "suspects": [p["name"] for p in self.alive_ais() if p["marked"]],
        }

    def _append_ai_speeches(self, speeches: dict[str, str]):
        for p in self.ai_players:
            if p["id"] in speeches:
                st = self.director.slot_status.get(p["slot"], {})
                model_tag = self.cfg["slots"][p["slot"]]["model"] if st.get("healthy") else "离线人格"
                self._log("chat", speeches[p["id"]], speaker=f"{p['name']}", model_tag=model_tag)

    def _check_death(self) -> bool:
        if self.san <= 0 and not self.result:
            self.san = 0
            self._finish(False, "你成为了规则的一部分",
                         "你最后听见的是自己的声音在替那条规则念出下一句。第二天，人们在新贴的守则末尾发现了一行熟悉的笔迹——那是你留给后来者的忠告。")
            return True
        return False

    def _finish(self, win: bool, title: str, text: str):
        self.phase = "ended"
        self.busy = False
        self.result = {
            "win": win, "title": title, "text": text,
            "truths": [{"num": r["num"], "text": r["text"], "is_true": r["is_true"]} for r in self.rules],
            "anomalies": [p["name"] for p in self.ai_players if p["is_anomaly"]],
        }
        self._log("system", f"【结局·{title}】{text}")

    # ---------- 主入口 ----------
    async def handle(self, act: dict) -> dict:
        if self.busy:
            return {"error": "AI 正在思考或事件结算中，请稍候（前端会短暂禁用按钮）"}
        t = act.get("type")
        if self.phase == "ended" and t != "restart":
            return {"error": "本局已结束，可开启新的怪谈副本"}

        try:
            self.busy = True
            if t == "move":
                self.busy = False
                self._move(act.get("room"))
            elif t == "explore":
                self.busy = False
                self._explore()
            elif t == "choose":
                await self._choose(act.get("option"))
            elif t == "search":
                self.busy = False
                self._search()
            elif t == "use_item":
                self.busy = False
                self._use_item(act.get("item"))
            elif t == "speak":
                await self._speak(str(act.get("text", "")).strip())
            elif t == "end_explore":
                await self._end_explore()
            elif t == "vote":
                await self._vote(str(act.get("target", "skip")))
            else:
                self.busy = False
                return {"error": f"未知操作: {t}"}
        finally:
            self.busy = False
            self.busy_label = ""
        return self.to_public()

    # ---------- 探索阶段动作 ----------
    def _move(self, room: str):
        if self.phase != "explore":
            return
        if any(r["id"] == room for r in self.rooms):
            self.current_room = room
            rdesc = next(r["desc"] for r in self.rooms if r["id"] == room)
            self._log("story", f"你来到【{self.room_name(room)}】。{rdesc}")

    def _explore(self):
        if self.phase != "explore" or self.pending_event:
            return
        k = f"{self.turn}:{self.current_room}"
        if self.room_explores.get(k, 0) >= 2:
            self._log("story", f"【{self.room_name(self.current_room)}】这一夜能查的地方都查过了，再去其他房间看看吧，或者结束探索进入夜间审判。")
            return
        self.room_explores[k] = self.room_explores.get(k, 0) + 1
        events = build_events_for_room(self.current_room, self.room_name(self.current_room), self.rules, self.rng)
        fresh = [e for e in events if e["rule_id"] not in self.used_rule_events]
        ev = self.rng.choice(fresh or events)
        self.pending_event = ev
        self._log("story", f"【遭遇 · {ev['title']}】\n{ev['desc']}")

    async def _choose(self, option_id: str):
        if self.phase != "explore" or not self.pending_event:
            return
        ev = self.pending_event
        rule = next((r for r in self.rules if r["id"] == ev["rule_id"]), None)
        opt = next((o for o in ev["options"] if o["id"] == option_id), ev["options"][0])
        res = resolve_option(rule, opt["id"], self.rng)
        self.san = min(self.max_san, self.san + res["san_delta"])
        if res.get("reveal") and rule:
            rule["public_status"] = res["reveal"]
        if res.get("hint_true") is not None and rule:
            rule["hint_true"] = res["hint_true"]
        if res.get("got_clue"):
            self.clues += 1
            if self.rng.random() < 0.4 and self.scenario.get("items"):
                it = self.rng.choice(self.scenario["items"])
                if it not in self.inventory:
                    self.inventory.append(it)
        if opt["id"] == "defy" and rule and rule["is_true"]:
            # 当众违背真规则，会引来正常 AI 的怀疑
            for p in self.alive_ais():
                p["suspicion"]["me"] = p["suspicion"].get("me", 0) + 1
        if rule:
            self.used_rule_events.append(rule["id"])
        self.pending_event = None
        self._log("event", f"你的选择：{opt['label']}\n{res['text']}")
        self.beat += 1
        self.busy_label = "幸存者正在议论你的举动…"
        # 抽 2~3 名存活 AI 对玩家刚才的行为即时反应
        pool = list(self.alive_ais())
        self.rng.shuffle(pool)
        chosen = pool[:min(3, len(pool))]
        speeches = await self.director.speak_batch(chosen, {**self._context(), "last_player_event": res["text"]}, self.rules)
        self._append_ai_speeches(speeches)
        self._check_death()

    def _search(self):
        if self.phase != "explore" or self.searched.get(self.current_room) == self.turn:
            return
        self.searched[self.current_room] = self.turn
        lines = []
        # 1) 规则真伪线索（直接验证一条未确认规则）
        unknown = [r for r in self.rules if r["public_status"] == "unknown"]
        if unknown and self.rng.random() < 0.65:
            r = self.rng.choice(unknown)
            r["public_status"] = "true" if r["is_true"] else "false"
            self.clues += 1
            lines.append(f"你找到一份被撕掉一半的交接记录，上面清楚佐证了第 {r['num']} 条是【{'真规则' if r['is_true'] else '假规则'}】！")
        else:
            # 污染读数：给出某个存活 AI 的嫌疑线索
            alive = self.alive_ais()
            if alive:
                t = self.rng.choice(alive)
                truthful = self.rng.random() < 0.65
                looks_sus = (t["is_anomaly"] and truthful) or (not t["is_anomaly"] and not truthful)
                if looks_sus:
                    lines.append(f"你用房间的金属小镜照了照众人离开的方向——镜子里一闪而过的倒影让【{t['name']}】显得很不对劲（污染读数异常，仅供参考）。")
                    for p in alive:
                        if p["id"] != t["id"]:
                            p["suspicion"][t["id"]] = p["suspicion"].get(t["id"], 0) + 1.5
                else:
                    lines.append(f"温度计量下来，【{t['name']}】刚才坐过的位置体温余温是正常的——TA 大概率是活人。")
        if self.rng.random() < 0.45 and self.scenario.get("items"):
            pool = [x for x in self.scenario["items"] if x not in self.inventory]
            if pool:
                item = self.rng.choice(pool)
                self.inventory.append(item)
                lines.append(f"搜到道具【{item}】，已放入随身物品。")
        if not lines:
            lines.append("你只找到了一些潮湿的纸屑，纸屑上用指甲划着：'别全信墙上的字。'（SAN -2）")
            self.san -= 2
        self._log("event", "\n".join(lines))
        self._check_death()

    def _use_item(self, item_name: str):
        if item_name not in self.inventory:
            return
        self.inventory.remove(item_name)
        eff = self.rng.choice(["heal", "verify", "cleanse"])
        if eff == "heal":
            self.san = min(self.max_san, self.san + 16)
            self._log("event", f"你使用了【{item_name}】稳住心神。远处的杂音似乎远了一些。（SAN +16）")
        elif eff == "verify":
            unk = [r for r in self.rules if r["public_status"] == "unknown"]
            if unk:
                r = self.rng.choice(unk)
                r["public_status"] = "true" if r["is_true"] else "false"
                self._log("event", f"你借助【{item_name}】映出了字迹被涂改的痕迹——第 {r['num']} 条被确认为【{'真规则' if r['is_true'] else '假规则'}】！")
            else:
                self.san = min(self.max_san, self.san + 12)
                self._log("event", f"所有规则已有定论，【{item_name}】化作了让你安心的微光。（SAN +12）")
        else:
            self.san = min(self.max_san, self.san + 8)
            self._log("event", f"【{item_name}】在你掌心发烫，替你挡下一次阴冷的窥视。（SAN +8）")

    async def _speak(self, text: str):
        if not text or self.phase not in ("explore", "judge"):
            return
        self._log("chat", text[:300], speaker="你（玩家）", model_tag="human")
        self.busy_label = "幸存者们正在回应你…"
        pool = list(self.alive_ais())
        if self.phase == "explore":
            # 探索时自由讨论：挑 3 个 AI 回应，省时省资源
            self.rng.shuffle(pool)
            pool = pool[:3]
        # 玩家刚经历或质疑某人会影响正常 AI 的怀疑值（关键词简单感知）
        for p in pool:
            if p["is_anomaly"] and ("你不是人" in text or "你是异常" in text or f"{p['name']}" in text and "投" in text):
                p["suspicion"]["me"] = p["suspicion"].get("me", 0) + 0.5
        speeches = await self.director.speak_batch(pool, {**self._context(), "player_speech": text[:200]}, self.rules)
        self._append_ai_speeches(speeches)
        self.beat += 1

    # ---------- 夜间结算 + 审判阶段 ----------
    async def _end_explore(self):
        if self.phase != "explore" or self.pending_event:
            return
        self.busy_label = "夜幕降临，异常正在行动…"
        # 1) AI 夜间私下行动简报（确定性引擎模拟）
        room_pool = list(self.rooms)
        briefs = []
        for p in self.alive_ais():
            rm = self.rng.choice(room_pool)
            if p["is_anomaly"]:
                # 异常夜间作祟
                if self.rng.random() < 0.45:
                    dmg = self.rng.randint(4, 8)
                    self.san -= dmg
                    rule_ref = self.rng.choice(self.rules)["num"] if self.rules else 1
                    briefs.append(f"后半夜，你听见有人贴着门缝念第 {rule_ref} 条，声音像极了【{p['name']}】的嗓音，醒来时后颈全是冷汗。（SAN -{dmg}）")
                else:
                    briefs.append(f"守夜人瞥见【{p['name']}】独自去了【{rm['name']}】，脚步很轻，回来时鞋底沾着暗红色的灰。")
            else:
                briefs.append(f"【{p['name']}】夜里摸去了【{rm['name']}】，天亮前带回一句嘟囔：「那边有地方的规矩跟咱们听到的不一样。」")
        # 若本夜玩家从未探索过新事件，给一点处境压力提示
        if len(self.used_rule_events) == 0 or self.san > 70:
            pass
        for b in briefs:
            self._log("story", b)
        self.beat += 1
        self.busy_label = "审判开始，幸存者们各执一词…"

        # 2) 全体存活 AI 进行夜间审判讨论
        speeches = await self.director.speak_batch(self.alive_ais(), self._context(), self.rules)
        self._append_ai_speeches(speeches)

        # 3) 主持人（独立模型）播报本夜小结
        summary = "；".join(b[:36] for b in briefs[:2])
        fallback = self.rng.choice([
            f"第 {self.turn} 夜还没过完。广播里响起沙沙的电流声：『活到现在的人，未必都是人。请在天亮前投出你们怀疑的名字。』",
            f"走廊尽头的钟敲了十三下。今晚有人验证了一条活路，也有人把命押在了假规则上。该投票了。",
            f"夜风从门缝里灌进来。墙上的某条守则字迹似乎又淡了一点——留给你们犹豫的时间不多了。",
        ])
        nar = await self.director.narrate(f"本夜事件摘要：{summary}。当前进入规则审判投票阶段，请播报。", fallback)
        self._log("narration", nar, speaker="夜间广播", model_tag="host")

        self.phase = "judge"
        self.votes = {}
        self.vote_reasons = {}
        self._check_death()

    async def _vote(self, target: str):
        if self.phase != "judge":
            return
        alive_ids = [p["id"] for p in self.alive_ais()]
        if target not in alive_ids + ["skip"]:
            target = "skip"
        self.votes["player_done"] = True
        self.votes["player"] = target
        tname = next((p["name"] for p in self.ai_players if p["id"] == target), "跳过投票（不指认任何人）")
        self._log("vote", f"你投给了：{tname}", speaker="投票")

        self.busy_label = "其他幸存者正在投票…"
        ctx = self._context()
        ctx["turn"] = self.turn
        # AI 投票（并行）
        cands = [p for p in self.ai_players if p["alive"]]  # 候选含其他 AI（玩家不进入 AI 候选减少挫败？允许 AI 在异常煽动下投玩家）
        cand_opts = [{"id": p["id"], "name": p["name"], "is_anomaly_secret": p["is_anomaly"]} for p in cands] + [{"id": "me", "name": "你（玩家）"}]

        from app.ai.mock_brain import mock_vote
        tasks = []
        for p in self.alive_ais():
            # 异常或怀疑玩家很深的 AI 有一定概率投玩家
            sus_me = p["suspicion"].get("me", 0)
            if (p["is_anomaly"] and self.rng.random() < 0.28) or (sus_me >= 3 and self.rng.random() < 0.6):
                tasks.append(self._ai_vote_player(p, ctx))
            else:
                # director.vote 候选只给 AI 们，避免模型乱投
                tasks.append(self.director.vote(p, cand_opts[:-1], ctx, self.rules))
        results = await asyncio.gather(*tasks)

        counts: dict[str, list[str]] = {}
        for p, (tid, reason) in zip(self.alive_ais(), results):
            self.votes[p["id"]] = tid
            self.vote_reasons[p["id"]] = reason
            counts.setdefault(tid, []).append(p["name"])
            self._log("vote", f"投给【{self._name_of(tid)}】 —— “{reason}”", speaker=p["name"])
        # 玩家自己的票计入
        counts.setdefault(target, []).append("你")

        # 计算被放逐者（玩家被放逐需要 >=2 票且唯一最高）
        ranked = sorted(counts.items(), key=lambda kv: len(kv[1]), reverse=True)
        top_n = len(ranked[0][1]) if ranked else 0
        leaders = [k for k, v in ranked if len(v) == top_n]
        summary_lines = [f"{self._name_of(k)} 得 {len(v)} 票（{ '、'.join(v) }）" for k, v in ranked if k != "skip"]
        if not summary_lines:
            summary_lines = ["今晚众人选择了沉默，没有人被投票出局。"]

        # 玩家被放逐需 >=2 票且唯一最高；仅 1 票不足以放逐，落入"无人出局"分支
        if len(leaders) == 1 and leaders[0] != "skip" and not (leaders[0] == "me" and top_n < 2):
            out_id = leaders[0]
            if out_id == "me":
                self._log("vote", "\n".join(summary_lines) + "\n\n最高票指向了你。他们害怕地把你推进了黑暗的里间，锁上了门……")
                self._finish(False, "多数人的善意", "你成了今夜被公投出来的「异常」。门外有人哭着道歉，也有人长舒一口气。而在真正漆黑的走廊尽头，某个东西笑出了声。")
                return
            out = next(p for p in self.ai_players if p["id"] == out_id)
            out["alive"] = False
            self._log("vote", "\n".join(summary_lines))
            if out["is_anomaly"]:
                out["status"] = "已净化"
                out["revealed_role"] = "anomaly"
                self._log("event", f"【审判结果】{out['name']} 被留在亮着灯的房间里。午夜钟声响起时，TA 的影子开始像墨一样化开——【{out['name']} 就是「它」伪装的异常！】成功净化一个污染源。", extra={"reveal": True})
                self.beat += 1
                # 主持人短评
                fb = f"{out['name']}的身体在黑雾里散成灰，但剩下的呼吸声里，也许还混着别的东西。"
                nar = await self.director.narrate(f"被投票出局的是{out['name']}，经审判确认它正是异常，已被净化。请播报。", fb)
                self._log("narration", nar, speaker="夜间广播", model_tag="host")
                if all(not p["alive"] for p in self.ai_players if p["is_anomaly"]):
                    self.san = min(self.max_san, self.san + 10)
                    self._finish(True, "黎明之前，雾散了", "最后一个异常在你眼前崩解。第一缕真正的晨光穿过窗户照在守则上，那些假规则的字迹一条条褪去。你活下来了，并且亲手把真相从谎言里剔了出来。")
                    return
            else:
                out["status"] = "被放逐（无辜）"
                out["revealed_role"] = "human"
                self.san -= 12
                # 遗言揭示一条规则真相
                unk = [r for r in self.rules if r["public_status"] == "unknown"]
                relic = ""
                if unk:
                    r = self.rng.choice(unk)
                    r["public_status"] = "true" if r["is_true"] else "false"
                    tw = "真的" if r["is_true"] else "假的"
                    relic = f"被拖走前，TA 死死攥着你的袖子喊出最后一句话：『第 {r['num']} 条……我亲眼看过的，第 {r['num']} 条是{tw}！』"
                self._log("event", f"【审判结果】{out['name']} 被众人放逐。黑雾散去后，地上只留着 TA 的一只鞋——TA 只是个普通人！{relic}（误杀无辜，SAN -12）")
                if self._check_death():
                    return
        else:
            self._log("vote", "\n".join(summary_lines) + "\n\n【审判结果】出现了平票、全员弃票，或指认你的票数不足。灯忽然全灭了十秒，再亮起时，桌上的守则少了一角——谁也说不清算不算好事。")
            self.san -= 4
            if self._check_death():
                return

        # 进入下一夜或黎明天亮结算
        if self.turn >= self.max_turns:
            alive_ano = [p["name"] for p in self.ai_players if p["is_anomaly"] and p["alive"]]
            if alive_ano:
                self._finish(True, "惨胜：把怪物留在昨夜", f"天亮了，出口终于出现。你活了下来，但回头望去，{ '、'.join(alive_ano) }站在人群里对你笑了笑——TA 跟着你一起走出了那扇门。（你撑到了黎明，但未能揪出全部异常）")
            else:
                self._finish(True, "真正的黎明", "阳光照进走廊，所有影子都在正确的位置。你靠自己的判断活到了天亮，也拆穿了这里的谎言。")
            return

        self.turn += 1
        self.phase = "explore"
        self.votes = {}
        self.vote_reasons = {}
        self.used_rule_events = []
        self.pending_event = None
        self.san = min(self.max_san, self.san + 6)
        self._log("rule", f"第 {self.turn} 夜开始了。昨晚死掉的人没有回来，墙上的字却好像又多了一行……（进入新一夜，SAN 略回升 +6；可继续探索验证规则）")

    def _name_of(self, tid: str) -> str:
        if tid == "skip":
            return "跳过投票"
        if tid in ("me", "player"):
            return "你（玩家）"
        return next((p["name"] for p in self.ai_players if p["id"] == tid), tid)

    async def _ai_vote_player(self, p: dict, ctx: dict) -> tuple[str, str]:
        return "me", self.rng.choice([
            "刚才那个试探反应太奇怪了，我怀疑你被污染了。",
            "大家都在守规矩，只有他一直在赌，我觉得不对劲。",
            "对不起，但我真觉得他从刚才起就不太像正常人了。",
        ])

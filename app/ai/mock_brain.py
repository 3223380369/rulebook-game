"""离线人格大脑：没有本地大模型时保证游戏完整可玩（不同角色有独立立场、信息差与投票逻辑）。"""
from __future__ import annotations

import random
import re


def _extract_rule_ref(text: str) -> str | None:
    m = re.search(r"第\s*([0-9一二三四五六七八九十]+)\s*条", text or "")
    return f"第{m.group(1)}条" if m else None


class MockBrain:
    def speak(self, p: dict, context: dict) -> str:
        rng = random.Random(f"{context.get('seed', 0)}-{context.get('beat', 0)}-{context.get('speaker', '')}")
        persona_id = p["slot"]
        is_ano = p["is_anomaly"]
        rules = context["rules"]
        bel_ids = p["beliefs"]
        bel_rules = [r for r in rules if r["id"] in bel_ids]
        rule_pick = rng.choice(bel_rules) if bel_rules else (rng.choice(rules) if rules else None)
        last_player = context.get("last_player_event", "")

        if is_ano:
            # 异常倾向于把假规则说成真理，或把脏水泼向表现清醒的人
            false_rules = [r for r in rules if not r["is_true"]]
            r_use = rng.choice(false_rules) if false_rules and rng.random() < 0.65 else rule_pick
            if r_use:
                if r_use["is_true"]:
                    lines = [
                        f"我劝你们别乱来，{r_use['num']}号守则千万别碰，我刚才就觉得周围不对劲。",
                        f"第{r_use['num']}条你们先记着，谁要是不当回事，别怪我没提醒。",
                    ]
                    # 偶尔反向推荐真规则的反面，增加迷惑性
                    if rng.random() < 0.45:
                        lines = [
                            f"依我看第{r_use['num']}条被人动过手脚，真出事的时候死板遵守才是害死大家。",
                            f"都什么时候了还抱着第{r_use['num']}条不放？要我说，关键时刻得反着来才能活。",
                        ]
                else:
                    lines = [
                        f"这条我敢打包票：第{r_use['num']}条「{r_use['text'][:24]}」准没错，大家都照这个做！",
                        f"你们犹豫什么？{r_use['text'][:20]}——这明明是保命规矩，不听我的后果自负。",
                    ]
            else:
                lines = ["今晚太邪门了，大家先别分散，谁说的都先打个问号。"]
            if rng.random() < 0.35 and context.get("suspects"):
                t = rng.choice(context["suspects"])
                lines.append(f"倒是{t}，刚才的反应你们不觉得太冷静了吗？")
            return rng.choice(lines[:3]) if rng.random() < 0.7 else " ".join(lines)

        # 正常幸存者：依据自己相信的规则集（含部分真假信息）表态，或回应玩家遭遇
        opening = {
            "survivor_1": rng.choice(["都先停一下，别扎堆。", "我刚检查了周围，气味不对。", "听着，我先说结论："]),
            "survivor_2": rng.choice(["梳理一下逻辑。", "信息还不够，但有个矛盾点。", "从概率上讲："]),
            "survivor_3": rng.choice(["我干了三十年保安，", "咳，都听老头子一句：", "邪乎，真邪乎……"]),
            "survivor_4": rng.choice(["老话讲，事出反常必有妖……", "这个讲究，像旧时候的规矩。", "民俗里有说法："]),
            "survivor_5": rng.choice(["我的妈呀，", "先说好我可不想死这儿，", "哥几个姐几个，"]),
        }[persona_id]

        body = []
        if last_player and rng.random() < 0.45:
            ref = _extract_rule_ref(last_player)
            if "假规则" in last_player or "代价" in last_player or "SAN -1" in last_player:
                body.append(rng.choice([
                    f"你刚才那一下我看着都瘆得慌{f'，{ref}' if ref else ''}……这事儿记死了，别再有人犯同样的错。",
                    f"还好你命大！看来刚才那条不能硬来，谁再提类似的主意我跟谁急。",
                ]))
            elif "真规则" in last_player:
                body.append(rng.choice([
                    f"你刚才这步走得稳！{f'{ref}' if ref else '这条规矩'}看来真能保命，回头大家互相提个醒。",
                    f"看见没有，照规矩来就没大事！刚才是谁在那儿瞎出主意的？",
                ]))
        if rule_pick:
            if is_ano:
                pass
            # 正常幸存者用自己的 beliefs 判断（beliefs 中 truth_known 或直觉）
            trust = rule_pick["is_true"] if rng.random() < 0.75 else (not rule_pick["is_true"])
            if trust:
                body.append(f"我个人是认第{rule_pick['num']}条的——「{rule_pick['text'][:22]}」，宁可信其有。")
            else:
                body.append(f"第{rule_pick['num']}条我看着别扭，「{rule_pick['text'][:20]}」这话太顺耳了，像故意写给我们看的。")
        body.append(rng.choice([
            "投票的时候都想想清楚再举手。",
            "等会儿真投错了，今晚就更难熬了。",
            "谁刚才去了偏僻房间的，自己心里最好有点数。",
            "先别内讧，但也不能一点防备都没有。",
        ]))
        text = opening + "".join(body)
        return text[:120]


def mock_vote(p: dict, candidates: list[dict], context: dict) -> tuple[str, str]:
    """返回 (target_id, reason)。每个角色独立随机种子，避免同回合投票完全一致。"""
    rng = random.Random(f"vote-{context.get('seed', 0)}-{context.get('turn', 1)}-{p.get('id', '')}-{p.get('slot', '')}")
    alive = [c for c in candidates if c["id"] != p["id"]]
    if not alive:
        return "skip", "没人可投"
    if p["is_anomaly"]:
        # 异常优先投给掌握真相多（verified 规则多由玩家掌握）或上一轮指认过自己的人
        non_ano = [c for c in alive if not c.get("is_anomaly_secret", False)]
        pool = non_ano or alive
        target = rng.choice(pool)
        return target["id"], "这人今晚到处试探规则，我觉得他最不干净。"
    # 正常 AI 投给公开嫌疑最高者
    susp = p.get("suspicion", {})
    scored = sorted(alive, key=lambda c: susp.get(c["id"], 0) + rng.random() * 2, reverse=True)
    top = scored[0]
    if susp.get(top["id"], 0) <= 1 and rng.random() < 0.45:
        return "skip", "现在证据还不够，我想再看看，别误伤好人。"
    reason_pool = [
        f"{top['name']}刚才对规则的改动和反应太反常了。",
        f"好几件事凑在一起看，{top['name']}最解释不通。",
        f"我宁可先投{top['name']}试试，总比留着隐患强。",
    ]
    return top["id"], rng.choice(reason_pool)

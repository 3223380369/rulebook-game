"""规则解析、真伪分配与遭遇事件生成。

核心原则：游戏生死与真伪由确定性引擎判定（大模型只负责扮演、发言与线索润色）。
玩家自定义的自然语言规则会被保留原文，并通过语义标签映射到遭遇事件上。
"""
from __future__ import annotations

import random
import re
from typing import Any

# 语义标签 -> 关键词，用于把用户的规则与遭遇事件关联起来
TAG_KEYWORDS = {
    "light": ["灯", "光亮", "顶灯", "手电", "蜡烛", "暗", "照明", "照明灯"],
    "mirror": ["镜", "倒影", "玻璃", "车窗", "玻璃门", "水面"],
    "name": ["名字", "全名", "叫你", "喊你", "答应", "回应", "应声"],
    "knock": ["敲门", "拍门", "拍球", "三声", "敲", "门铃", "铃声", "铃响"],
    "uniform": ["制服", "护士", "保安", "乘务员", "帽子", "颜色", "蓝色", "红色", "黑色", "灰色", "雨衣"],
    "door": ["开门", "关门", "门", "房门", "柜门", "车门", "进屋"],
    "floor": ["地下", "楼层", "三楼", "四楼", "楼梯", "电梯", "天台", "台阶"],
    "broadcast": ["广播", "电视", "播报", "对讲机", "喇叭", "天气预报", "声音"],
    "mirror_face": ["脸", "一模一样", "影子", "另一个你", "本人"],
    "food": ["吃", "喝", "食物", "饭", "水", "药", "糖", "零食"],
    "run": ["跑", "奔跑", "快走", "回头", "转身", "停下", "站着", "站定"],
    "camera": ["监控", "摄像", "拍照", "手机", "屏幕", "录像"],
    "rule_paper": ["纸条", "告示", "守则", "小票", "纸", "标语", "红字", "蓝字", "字迹"]
}

# 预置通用遭遇事件：当用户规则无法直接挂到房间主题时，也能作为规则进入遭遇
FALLBACK_EVENTS = [
    ("走廊里的呼唤", "空走廊里忽然有人用很熟稔的语气喊你，像是怕你听不见，又喊了一遍。", "name"),
    ("半明半灭的灯管", "头顶的灯管开始以固定的频率闪烁，周围所有人的影子都慢了半拍。", "light"),
    ("玻璃上的哈气", "身边的玻璃表面慢慢浮起一层白雾，雾里像是有人在另一边写字。", "mirror"),
    ("门口的停顿声", "门外传来拖沓的脚步声，停在了你所在的门口，接着是敲门声。", "knock"),
    ("不该打开的门", "面前那扇门的门缝里透出本不该有的光，门把手正缓慢地自己往下压。", "door"),
    ("擦肩而过的制服", "一个穿着制服的工作人员迎面走来，帽檐压得很低，目光直直落在你身上。", "uniform"),
    ("门缝下的纸条", "一张折得整整齐齐的纸条从门缝塞了进来，纸上只有几行字。", "rule_paper"),
    ("熟悉的广播声", "头顶的喇叭忽然响了，播报员念出了一段与平时完全不同的提示。", "broadcast"),
    ("多出来的台阶", "你低头数脚下的台阶，明明只有十二级，却数出了十三级。", "floor"),
    ("另一个人的影子", "你借着微光看见地上有两道影子重叠在一起，其中一道不是你的。", "mirror_face"),
    ("递过来的东西", "旁边的人递过来一份包装完好的东西，笑着说这是专门留给你的。", "food"),
    ("身后的脚步声", "你往前走，身后的脚步声也跟着往前走；你停下，它却还多走了一步。", "run"),
    ("亮起的屏幕", "桌上早已关机的屏幕忽然自己亮了，画面里正是此刻的这个房间。", "camera"),
]

# 规则完全没有可匹配标签时的中性过渡：不强行塞具体道具，避免与规则原文冲突
GENERIC_EVENT = ("守则浮上心头", "四周忽然安静下来，像有什么在等你做出判断。")

# 「它」篡改规则时偏好的诱导性/绝对化措辞；用于加权挑选假规则，让污染有语义规律可循
CORRUPTION_CUES = ["可以相信", "绝对安全", "很安全", "一定", "务必", "必须", "请相信", "放心",
                   "可以", "随便", "尽管", "大胆", "不用", "没关系", "欢迎", "主动", "握", "回答", "大声"]

# 保护性/禁忌措辞：这类规则更可能是真的，被篡改的权重更低
PROTECTIVE_CUES = ["不要", "不能", "禁止", "切勿", "千万别", "绝不", "不得", "别", "勿", "严禁",
                   "立刻远离", "关掉", "闭气", "远离"]


def _corruption_weights(texts: list[str]) -> list[float]:
    """按措辞给每条规则算被「它」篡改的相对权重：诱导性越高越容易被改成假规则。"""
    out = []
    for t in texts:
        w = 1.0
        if any(c in t for c in CORRUPTION_CUES):
            w += 1.8
        if any(c in t for c in PROTECTIVE_CUES):
            w *= 0.35
        out.append(w)
    return out

POSITIVE_CUES = ["可以", "必须", "务必", "一定", "请", "应该", "要", "才能", "可以相信"]
NEGATIVE_CUES = ["不要", "不能", "禁止", "切勿", "千万别", "绝不", "不得", "不要", "别", "勿", "严禁"]


def parse_rules(raw_rules: list[str], seed: int, corruption_mode: str = "mixed") -> list[dict[str, Any]]:
    """把用户输入的字符串规则转成结构化对象。"""
    rng = random.Random(seed)
    cleaned = []
    seen = set()
    for line in raw_rules:
        s = re.sub(r"^\s*(第\s*[0-9一二三四五六七八九十]+\s*条[：:、.．]?|规则\s*\d+[：:、.．]?|\d+[.、)）]\s*)", "", line.strip())
        s = s.strip(" 　\t\r\n-—*•")
        if len(s) >= 2 and s not in seen:
            seen.add(s)
            cleaned.append(s[:120])
    rng.shuffle(cleaned)
    total = len(cleaned)
    n_false = 0
    if corruption_mode == "mixed" and total >= 4:
        n_false = max(1, min(total - 2, round(total * 0.33)))
    # 语义感知的加权无放回抽样：假规则优先落在诱导性措辞上，但保留随机性，
    # 让玩家能通过「它」的篡改偏好推理，而不是纯靠穷举试错。
    false_indexes = _weighted_sample(rng, _corruption_weights(cleaned), n_false)

    rules = []
    for i, text in enumerate(cleaned):
        tags = [t for t, kws in TAG_KEYWORDS.items() if any(k in text for k in kws)] or ["rule_paper"]
        neg = any(c in text for c in NEGATIVE_CUES)
        rules.append({
            "id": f"R{i + 1}",
            "num": i + 1,
            "text": text,
            "tags": tags,
            "polarity": "taboo" if neg else ("mandatory" if any(c in text for c in POSITIVE_CUES) else "neutral"),
            "is_true": i not in false_indexes,
            "public_status": "unknown",  # unknown | true | false
            "origin": "user",
        })
    return rules


def _weighted_sample(rng: random.Random, weights: list[float], k: int) -> set[int]:
    """按权重做无放回抽样（Efraimidis-Spirakis 键：u^(1/w)），返回被选中的索引集合。"""
    if k <= 0:
        return set()
    keys = [(rng.random() ** (1.0 / w) if w > 0 else 0.0, i) for i, w in enumerate(weights)]
    keys.sort(reverse=True)
    return {i for _, i in keys[:k]}


def build_events_for_room(room_id: str, room_name: str, rules: list[dict], rng: random.Random) -> list[dict]:
    """为某房间构建候选遭遇事件：每条遭遇绑定一条具体规则（含用户规则）。"""
    pool = list(rules)
    rng.shuffle(pool)
    events = []
    for r in pool[:4]:
        # 一条规则可能有多个语义标签，取第一个能挂上事件模板的；否则用中性过渡，
        # 不再无条件回落到「走廊里的呼唤」造成场景与规则原文错配。
        tpl = next(((t, d, k) for k in r["tags"] for t, d, kk in FALLBACK_EVENTS if kk == k), None)
        if tpl is None:
            tpl_title, tpl_desc = GENERIC_EVENT
        else:
            tpl_title, tpl_desc, _ = tpl
        title = f"{room_name}·{tpl_title}"
        desc = f"{tpl_desc} 这时你脑中闪过了那条规则——「{r['text']}」。"
        options = make_options(r, rng)
        events.append({"room_id": room_id, "title": title, "desc": desc, "rule_id": r["id"], "options": options})
    if not events:
        title, desc, tag = FALLBACK_EVENTS[rng.randrange(len(FALLBACK_EVENTS))]
        r = {"id": None, "num": 0, "text": "（这里没有可对应的守则，只能凭直觉判断）", "is_true": True}
        events.append({"room_id": room_id, "title": title, "desc": desc, "rule_id": None,
                       "options": make_options(r, rng)})
    return events


def make_options(rule: dict, rng: random.Random) -> list[dict]:
    txt = rule["text"]
    obey_label = f"遵守规则：「{txt}」"
    defy_label = "反着试探：违背这条规则的做法"
    if rule["polarity"] == "taboo":
        obey_label = f"严格避开禁忌：「{txt}」"
        defy_label = "偏要触碰禁忌：看看会发生什么"
    opts = [
        {"id": "obey", "stance": "obey", "label": obey_label},
        {"id": "defy", "stance": "defy", "label": defy_label},
        {"id": "leave", "stance": "leave", "label": "暂不冒险：屏息退到一边静观其变（稳妥但收获少）"},
    ]
    rng.shuffle(opts)
    return opts


def resolve_option(rule: dict | None, option_id: str, rng: random.Random) -> dict:
    """按规则真伪与玩家选择结算后果。"""
    if rule is None:
        delta = rng.choice([-4, 0, 3])
        return {
            "san_delta": delta, "reveal": None, "got_clue": True, "marked": False,
            "text": "你凭着直觉小心应对，有惊无险地退了出来。虽然没验证任何规则，但在墙角发现了一小段被撕下来的记录。" + (f"（SAN {delta:+d}）" if delta else "")
        }

    rid = rule["id"]
    truth_word = "真" if rule["is_true"] else "假"
    if option_id == "obey":
        if rule["is_true"]:
            clue = rng.choice(["获得一条关键线索", "找到半截染血的值班记录", "摸到一枚刻着记号的铜片"])
            return {
                "san_delta": 4, "reveal": "true", "got_clue": True, "marked": False,
                "text": f"你严格遵守了第 {rule['num']} 条。异样在你眼前停顿了数秒，随后像潮水一样退开。事实证明第 {rule['num']} 条是【真规则】，你还获得了{clue}。（SAN +4）"
            }
        mark_text = "，而你后颈莫名一凉，像是被什么东西记住了" if rng.random() < 0.5 else ""
        return {
            "san_delta": -15, "reveal": "false", "got_clue": False, "marked": True,
            "text": f"你照做了……可那条规则根本是错的！冰冷的视线瞬间落在你身上，耳边响起细碎的笑声。第 {rule['num']} 条是【假规则】（污染规则）{mark_text}。（SAN -15）"
        }
    if option_id == "defy":
        if rule["is_true"]:
            return {
                "san_delta": -18, "reveal": "true", "got_clue": False, "marked": True,
                "text": f"你违背了第 {rule['num']} 条——灯管骤然爆裂般的声响中，有冰冷的东西擦过了你的肩膀。这条规则是真的【真规则】，违反它的代价极其惨重。（SAN -18）"
            }
        return {
            "san_delta": 2, "reveal": "false", "got_clue": True, "marked": False,
            "text": f"你偏不照做！下一秒，规则对应的陷阱扑了个空——第 {rule['num']} 条果然是【假规则】！你看穿了它的诱饵，还从陷阱余烬里捡起了一页线索。（SAN +2）"
        }
    # leave：稳妥离开，不给确定性答案，只给带噪声的模糊倾向（约 72% 方向正确）
    accurate = rng.random() < 0.72
    shown_true = rule["is_true"] if accurate else (not rule["is_true"])
    hint = ("你退开时，余光瞥见遵守这条规则的方向似乎干净许多——它更可能是真的" if shown_true
            else "你退开时，听见原本站立的位置传来指甲刮擦声——这条规则透着古怪，很可能是假的")
    return {
        "san_delta": -2, "reveal": None, "got_clue": False, "marked": False, "hint_true": shown_true,
        "text": f"你选择不拿性命做实验，安静退到一边。{hint}（只是预感，未必靠谱；SAN -2）"
    }

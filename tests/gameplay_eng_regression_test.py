#!/usr/bin/env python3
"""玩法一致性 + 工程加固回归测试：G2 污染语义/事件模板、G4 投票口径、
Zip Slip / GGUF 魔数 / 子进程回收，以及 Kotlin 侧能力补齐的静态守卫。

运行：python tests/gameplay_eng_regression_test.py
"""
from __future__ import annotations

import io
import random
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

PASS = []


def ok(name: str, detail: str = ""):
    PASS.append(name)
    print(f"PASS {name}{(' : ' + detail) if detail else ''}")


RULES = [
    "午夜十二点后，如果听到走廊里有小皮鞋的声音，请立刻关掉手电筒蹲下",
    "本区域绝对安全，你可以相信任何主动握你手的人",
    "千万不要在玻璃反光里数清楚一共有几个人",
    "凌晨三点整，广播念到谁的名字，谁就必须大声回答「我在」",
    "任何时候都不要独自走进没有贴门牌号的房间",
    "当你闻到大蒜味时说明周围安全，闻到香烛味请闭气",
]


def test_g2_corruption_semantics():
    from app.engine.rules import parse_rules

    bait = protect = 0
    n = 240
    for seed in range(n):
        for r in parse_rules(RULES, seed, "mixed"):
            if "绝对安全" in r["text"] and not r["is_true"]:
                bait += 1
            if "千万不要在玻璃" in r["text"] and not r["is_true"]:
                protect += 1
    assert bait > protect * 2, f"污染没有语义倾向：诱导性 {bait} vs 保护性 {protect}"
    assert protect > 0, "加权不应变成确定性（保护性规则仍可能被篡改）"
    # 确定性：同 seed 结果一致
    a = [r["is_true"] for r in parse_rules(RULES, 42, "mixed")]
    b = [r["is_true"] for r in parse_rules(RULES, 42, "mixed")]
    assert a == b
    ok("test_g2_corruption_semantics", f"诱导性 {bait}/{n} vs 保护性 {protect}/{n} 被标假；同 seed 可复现")


def test_g2_event_template_coverage():
    from app.engine.rules import (TAG_KEYWORDS, FALLBACK_EVENTS, GENERIC_EVENT,
                                 build_events_for_room, parse_rules)

    covered = {k for _, _, k in FALLBACK_EVENTS}
    assert not (set(TAG_KEYWORDS) - covered), f"标签无事件模板: {set(TAG_KEYWORDS) - covered}"
    assert "door" in covered, "door 标签缺模板（旧版会错配成「走廊里的呼唤」）"

    rules = parse_rules(RULES, 7, "mixed")
    evs = build_events_for_room("r1", "午夜医院", rules, random.Random(7))
    assert evs and all(e["options"] for e in evs)
    # 事件描述必须包含它所绑定规则的原文，且标题来自模板/通用过渡
    by_id = {r["id"]: r for r in rules}
    titles = {t for t, _, _ in FALLBACK_EVENTS} | {GENERIC_EVENT[0]}
    for e in evs:
        r = by_id.get(e["rule_id"])
        if r:
            assert r["text"] in e["desc"], "事件描述未绑定规则原文"
        assert any(e["title"].endswith(t) for t in titles), f"标题不是已知模板: {e['title']}"
    ok("test_g2_event_template_coverage", f"13 个标签全有模板；{len(evs)} 个遭遇均与规则原文一致")


def test_safe_extract_zip_slip(tmp: Path):
    from app.models.manager import _safe_extract

    dest = tmp / "out"
    dest.mkdir()

    def make_zip(entries: dict[str, bytes], symlink: str | None = None) -> Path:
        zp = tmp / "t.zip"
        with zipfile.ZipFile(zp, "w") as z:
            for name, data in entries.items():
                z.writestr(name, data)
            if symlink:
                info = zipfile.ZipInfo(symlink)
                info.create_system = 3
                info.external_attr = (0o120777 << 16)
                z.writestr(info, "evil-target")
        return zp

    good = make_zip({"bin/llama-server": b"ok", "README.md": b"hi"})
    with zipfile.ZipFile(good) as zf:
        _safe_extract(zf, dest)
        zf.extractall(dest)
    assert (dest / "bin/llama-server").read_bytes() == b"ok"

    for bad in ({"../escape.txt": b"x"}, {"/absolute.txt": b"x"},
                {"C:/windows.txt": b"x"}, {"a/../../escape.txt": b"x"}):
        zp = make_zip(bad)
        with zipfile.ZipFile(zp) as zf:
            try:
                _safe_extract(zf, dest)
            except RuntimeError:
                pass
            else:
                raise AssertionError(f"未拦截恶意条目: {list(bad)}")
    zp = make_zip({"ok.txt": b"x"}, symlink="link")
    with zipfile.ZipFile(zp) as zf:
        try:
            _safe_extract(zf, dest)
        except RuntimeError:
            pass
        else:
            raise AssertionError("未拦截符号链接条目")
    ok("test_safe_extract_zip_slip", "绝对路径 / .. 逃逸 / Windows 盘符 / 符号链接全部拦截；正常包可解压")


def test_gguf_magic_and_proc_cleanup(tmp: Path):
    from app.models import manager

    bad = tmp / "bad.gguf"
    bad.write_bytes(b"<html>404 Not Found</html>")
    try:
        manager.assert_gguf(bad)
    except RuntimeError as e:
        assert "GGUF" in str(e)
    else:
        raise AssertionError("未拒绝非 GGUF 文件")
    good = tmp / "good.gguf"
    good.write_bytes(b"GGUF" + b"\0" * 64)
    manager.assert_gguf(good)

    proc = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(60)"])
    manager._PROCS[19999] = proc
    assert manager.stop_all_servers() == 1
    assert proc.poll() is not None, "子进程未被回收"
    assert 19999 not in manager._PROCS
    ok("test_gguf_magic_and_proc_cleanup", "非 GGUF 被拒；atexit 可回收拉起的 llama-server")


def test_kotlin_static_guards():
    A = ROOT / "android/app/src/main/java/com/rulebook/game"
    checks = [
        ("engine/RulesEngine.kt", ["weightedSample", "corruptionWeights", "GENERIC_EVENT",
                                   '"不该打开的门"', "firstNotNullOfOrNull"], "G2 Kotlin"),
        ("ai/Director.kt", ['candidates.filter { it.first != "me" }'], "G4 投票口径"),
        ("native/LocalModelRuntime.kt", ["MemAvailable:", "MemTotal:", "maxResident()",
                                         "evictAllExcept", "level >= 10"], "内存阈值与预检"),
        ("MainActivity.kt", ["override fun onTrimMemory", "TRIM_MEMORY_RUNNING_LOW"], "系统内存回调"),
        ("llm/Providers.kt", ["enable_thinking", "HTTP 503", "HTTP 429", "doOpenAiRequest"], "外部 API 退避"),
        ("data/AppConfig.kt", ["Collections.synchronizedMap", "fun <T> withSlots", "fun snapshot()"], "槽位并发"),
        ("data/ModelDownloader.kt", ["modelscope.cn", "hf-mirror.com", "hasGgufMagic"], "下载源与魔数"),
    ]
    for rel, needles, label in checks:
        s = (A / rel).read_text(encoding="utf-8")
        missing = [n for n in needles if n not in s]
        assert not missing, f"{label} 缺守卫: {missing}"
    ok("test_kotlin_static_guards", f"{len(checks)} 个 Kotlin 文件的修复点均在位（仅静态检查，未实机编译）")


def test_readme_consistency():
    s = (ROOT / "README.md").read_text(encoding="utf-8")
    assert "⚠️" not in s.split("## 七、")[1].split("## 八、")[0], "第七节仍有未补齐的 ⚠️ 标注"
    assert "误标为未实现，已更正" in s, "未更正上一版 README 的 ModelScope 错误标注"
    assert "gameplay_eng_regression_test.py" in s, "运行测试章节未列出新测试"
    ok("test_readme_consistency", "能力表格无 ⚠️；ModelScope 误标已更正；新测试已登记")


def test_python_engine_sync():
    import filecmp
    a, b = ROOT / "app", ROOT / "android/app/src/main/python/app"
    fa = {p.relative_to(a) for p in a.rglob("*") if p.is_file() and "__pycache__" not in p.parts and "static" not in p.parts}
    fb = {p.relative_to(b) for p in b.rglob("*") if p.is_file() and "__pycache__" not in p.parts}
    assert fa == fb
    diff = [str(r) for r in (fa & fb) if not filecmp.cmp(a / r, b / r, shallow=False)]
    assert not diff, f"双份代码漂移: {diff}"
    ok("test_python_engine_sync", "PC 与安卓内置 Python 引擎逐文件一致")


if __name__ == "__main__":
    import tempfile
    with tempfile.TemporaryDirectory() as d:
        tmp = Path(d)
        test_g2_corruption_semantics()
        test_g2_event_template_coverage()
        test_safe_extract_zip_slip(tmp)
        test_gguf_magic_and_proc_cleanup(tmp)
        test_kotlin_static_guards()
        test_readme_consistency()
        test_python_engine_sync()
    print(f"\nALL {len(PASS)} GAMEPLAY/ENG REGRESSION TESTS PASSED ✅")

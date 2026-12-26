# sim1b_evidence.py —— 场景1 消息级取证（断言形态）：熔断文案 / D3 连败提示注入点 / G6 相似片段反馈。
# 与 sim1 同源但更细：直接断言模型每轮 messages 里看到的反馈全文关键词（不只看事件计数）。
# v2：熔断=同（指纹,结果签名）对第 3 次回填（文案/recoverable=false 保持）；恢复编辑成功不熔。
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from simlib import Expect, breaker_count, call, round_contents, round_text, round_tool, run_scenario

REAL_FILE = '''def calc_total(items):
    total = 0
    for it in items:
        total += it.price
    return total


def render_report(items):
    total = calc_total(items)
    print("合计: %s" % total)
'''


def setup(home, bridge):
    with open(os.path.join(home, "workspace", "app.py"), "w", encoding="utf-8") as f:
        f.write(REAL_FILE)


WRONG = {"path": "app.py", "old_string": "def compute_total(items):", "new_string": "def compute_total(items, tax=0):"}


def main():
    ex = Expect("sim1b")
    res = run_scenario("1a-ev", "把 app.py 的计算函数改成支持税率", [
        round_tool([call("ws_edit", WRONG)]),
        round_tool([call("ws_edit", WRONG)]),
        round_tool([call("ws_edit", WRONG)]),
        round_tool([call("think", {"thought": "被熔断了，先读文件"})]),
        round_tool([call("ws_read", {"path": "app.py"})]),
        round_tool([call("ws_edit", {"path": "app.py", "old_string": "def calc_total(items):",
                                     "new_string": "def calc_total(items, tax=0):"})]),
        round_text("改好了。"),
    ], setup=setup)
    ex.watch("1a-ev", res)

    r2_tools = [c for c in round_contents(res, 2, role="tool")]
    ex.check(any("未找到要替换的文本" in c and "最相似的片段" in c for c in r2_tools),
             "r2 首次失败反馈：锚点未找到 + G6 相似片段", (r2_tools or [""])[-1][:120])
    r3_sys = round_contents(res, 3, role="system")
    ex.check(any("连续多轮失败" in c for c in r3_sys), "r3 D3 连败提示已注入")
    r4_tools = [json.loads(c) for c in round_contents(res, 4, role="tool") if c.startswith("{")]
    brk = [c for c in r4_tools if "熔断" in str(c.get("error", ""))]
    ex.check(len(brk) == 1, "r4 熔断反馈恰好一条", "实际 %d" % len(brk))
    if brk:
        ex.check("同一工具+同一目标" in brk[0]["error"] and brk[0].get("recoverable") is False,
                 "r4 熔断文案语义 + recoverable=false", str(brk[0])[:140])
    ex.eq(breaker_count(res), 1, "全程熔断恰好 1 次（恢复编辑成功不熔）")
    r7_tools = [c for c in round_contents(res, 7, role="tool")]
    ex.check(any('"ok": true' in c for c in r7_tools),
             "r7 恢复编辑成功回喂（v2：结果签名不同不被误熔）", (r7_tools or [""])[-1][:120])
    ex.finish()


if __name__ == "__main__":
    main()

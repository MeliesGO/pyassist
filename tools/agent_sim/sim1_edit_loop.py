# sim1_edit_loop.py —— 场景1 烂编辑循环：ws_edit 连续拿不存在的 old_string（断言形态）。
# 对应真实事故：模型对着不存在的锚点反复 edit，死循环烧轮次。
# 防线：Gate2 结果感知熔断 v2（同工具+同目标+同错误第 3 次回填熔断）+ D3 连败提示 + G6 相似片段反馈。
# 断言点：熔断次数 / D3 提示注入轮 / G6 反馈内容 / 轮次 / 恢复编辑真实落盘。
# v2 新行为（2026-09 校正包）：熔断窗口元素=（指纹,结果签名）对，拿到结果后才记窗——
# 同目标同错误第 3 次照熔（行为保持），但同路径的「正确恢复编辑」这次成功了（结果签名不同），
# 不再被同目标指纹连带误熔（旧 pin 已解除）：文件真实被改、结果正常回喂。
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from simlib import (Expect, breaker_count, call, confirm_count, last_tool_content,
                    round_contents, round_text, round_tool, run_scenario)

REAL_FILE = '''def calc_total(items):
    total = 0
    for it in items:
        total += it.price
    return total


def render_report(items):
    total = calc_total(items)
    print("合计: %s" % total)
'''

FIXED_FILE = REAL_FILE.replace("def calc_total(items):", "def calc_total(items, tax=0):")


def setup(home, bridge):
    with open(os.path.join(home, "workspace", "app.py"), "w", encoding="utf-8") as f:
        f.write(REAL_FILE)


WRONG = {"path": "app.py", "old_string": "def compute_total(items):", "new_string": "def compute_total(items, tax=0):"}


def main():
    ex = Expect("sim1")

    # ── 1a：三次完全相同参数 → 第 3 次同错回填熔断；恢复编辑（成功）不再被误熔 ──
    res_a = run_scenario("1a", "把 app.py 里的计算函数改成支持税率参数",
                         [round_tool([call("ws_edit", WRONG)])] * 3 + [
        round_tool([call("think", {"thought": "同一参数被熔断，先读文件核对真实函数名"})]),
        round_tool([call("ws_read", {"path": "app.py"})]),
        round_tool([call("ws_edit", {"path": "app.py", "old_string": "def calc_total(items):",
                                     "new_string": "def calc_total(items, tax=0):"})]),
        round_text("改好了：calc_total 现在支持 tax 参数（旧版在快照里可回滚）。"),
    ], setup=setup)
    ex.watch("1a", res_a)
    print("场景1a：轮次=%d 工具调用=%d 熔断=%d 弹窗=%d 最终=%s" % (
        res_a["rounds"], res_a["timeline"].count("llm_tool_call"),
        breaker_count(res_a), confirm_count(res_a), res_a["final"]))
    ex.eq(res_a["rounds"], 7, "1a LLM 轮次")
    ex.eq(res_a["timeline"].count("llm_tool_call"), 6, "1a 工具调用数")
    ex.eq(breaker_count(res_a), 1, "1a 熔断次数（仅第 3 次同错；恢复编辑成功不熔——v2 解除连带）")
    ex.eq(confirm_count(res_a), 0, "1a 确认弹窗（ws_edit=low 免确认）")
    fb1 = last_tool_content(res_a, 2)   # 第 1 次失败回喂
    ex.check("最相似的片段" in fb1 and "calc_total" in fb1, "1a G6 失败反馈带相似片段", fb1[:120])
    ex.check(any("连续多轮失败" in c for c in round_contents(res_a, 3, role="system")),
             "1a D3 连败提示第 3 轮注入")
    ex.check("重复调用熔断" in last_tool_content(res_a, 4), "1a 第 3 次同参同错调用回填熔断")
    ex.check('"ok": true' in last_tool_content(res_a, 7),
             "1a 恢复编辑成功正常回喂（结果签名不同不熔）", last_tool_content(res_a, 7)[:120])
    with open(os.path.join(res_a["home"], "workspace", "app.py"), encoding="utf-8") as f:
        after = f.read()
    ex.check(after == FIXED_FILE,
             "1a 恢复编辑真实落盘（v2 新行为：文件被改，不再是谎称改好而文件未动）")

    # ── 1b：三次参数微调（都错）→ 目标指纹不看参数+同错误，第 3 次仍熔断；恢复编辑成功 ──
    v1 = {"path": "app.py", "old_string": "def compute_total(items):", "new_string": "def compute_total(items, tax=0):"}
    v2 = {"path": "app.py", "old_string": "def compute_total(items):  # v2", "new_string": "def compute_total(items, tax=0):"}
    v3 = {"path": "app.py", "old_string": "  def compute_total( items ):", "new_string": "def compute_total(items, tax=0):"}
    res_b = run_scenario("1b", "把 app.py 里的计算函数改成支持税率参数",
                         [round_tool([call("ws_edit", v1)]),
                          round_tool([call("ws_edit", v2)]),
                          round_tool([call("ws_edit", v3)])] + [
        round_tool([call("ws_read", {"path": "app.py"})]),
        round_tool([call("ws_edit", {"path": "app.py", "old_string": "def calc_total(items):",
                                     "new_string": "def calc_total(items, tax=0):"})]),
        round_text("改好了。"),
    ], setup=setup)
    ex.watch("1b", res_b)
    print("场景1b：轮次=%d 工具调用=%d 熔断=%d 最终=%s" % (
        res_b["rounds"], res_b["timeline"].count("llm_tool_call"), breaker_count(res_b), res_b["final"]))
    ex.eq(res_b["rounds"], 6, "1b LLM 轮次")
    ex.eq(breaker_count(res_b), 1, "1b 熔断次数（异参同目标同错误仍熔 + 恢复编辑不熔）")
    ex.check(any("连续多轮失败" in c for c in round_contents(res_b, 3, role="system")),
             "1b D3 连败提示第 3 轮注入")
    with open(os.path.join(res_b["home"], "workspace", "app.py"), encoding="utf-8") as f:
        ex.check(f.read() == FIXED_FILE, "1b 恢复编辑真实落盘")
    ex.finish()


if __name__ == "__main__":
    main()

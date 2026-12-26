# sim8_verify_gate.py —— 场景8 产物验证闸（G6 自我验收硬化，agent.py 主循环 + SYSTEM_PROMPT 改动回放）。
# 对应真实事故：模型 create_script/create_webapp 后跳过试跑直接报喜——「显示成功其实没做完」。
# 防线：产物工具成功登记「未验证产物」→ 收尾轮（无 tool_calls）非空即拦回注入纠偏
# （上限 2 次后放行打印警告）；run_script/verify_webapp/ws_run/mcp_test 等验证成功核销。
# 断言点：8a 拦回注入文案→试跑核销→放行；8b 耍赖拦满 2 次放行+警告；8c 零产物问答零干预。
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from simlib import Expect, call, round_contents, round_text, round_tool, run_scenario


def gate_injections(res, round_no):
    """第 round_no 轮上下文里的 G6 纠偏注入（提示：你创建/修改了…）。"""
    return [c for c in round_contents(res, round_no, role="system") if "你创建/修改了" in c]


def main():
    ex = Expect("sim8")

    # ── 8a：create_script 后直接收尾被拦 → run_script 试跑核销 → 收尾放行 ──
    res_a = run_scenario("8a", "帮我做个打印Hello的脚本", [
        round_tool([call("create_script", {"name": "打招呼", "code": "print('Hello')"})]),
        round_text("脚本做好了"),                              # r2 → 闸拦（第 1/2 次）
        round_tool([call("run_script", {"id": 100})]),
        round_text("做好了，已试跑验证输出正常"),               # r4 → 放行
    ])
    ex.watch("8a", res_a)
    print("场景8a：轮次=%d 最终=%s" % (res_a["rounds"], res_a["final"]))
    ex.eq(res_a["rounds"], 4, "8a LLM 轮次（拦 1 次 + 试跑 + 放行）")
    ex.check(any("脚本「打招呼」" in c for c in gate_injections(res_a, 3)),
             "8a 第 3 轮注入未验证产物纠偏", (gate_injections(res_a, 3) or [""])[0][:120])
    ex.check("[agent] 产物登记：脚本「打招呼」（待验证，共 1 个）" in res_a["stdout"], "8a 产物登记日志")
    ex.check("拦下收尾（第 1/2 次）" in res_a["stdout"], "8a 拦回日志")
    ex.check("[agent] 产物验收：run_script 核销 脚本「打招呼」" in res_a["stdout"], "8a 核销日志")
    ex.eq(res_a["final"], "做好了，已试跑验证输出正常", "8a 核销后放行")

    # ── 8b：耍赖连续文字收尾 → 拦满 2 次后放行 + 打印警告（防死循环） ──
    res_b = run_scenario("8b", "做个记录喝水的脚本", [
        round_tool([call("create_script", {"name": "喝水记录", "code": "print('drink')"})]),
        round_text("做好了不用验证"),                          # r2 → 拦 1
        round_text("真的好了"),                                # r3 → 拦 2
        round_text("如实说：脚本还没试跑过"),                   # r4 → 放行
    ])
    ex.watch("8b", res_b)
    print("场景8b：轮次=%d 最终=%s" % (res_b["rounds"], res_b["final"]))
    ex.eq(res_b["rounds"], 4, "8b LLM 轮次")
    ex.check("拦下收尾（第 1/2 次）" in res_b["stdout"] and "拦下收尾（第 2/2 次）" in res_b["stdout"],
             "8b 拦满 2 次日志")
    ex.check("纠偏满 2 次仍 1 个产物未验证，放行" in res_b["stdout"], "8b 上限放行警告")
    ex.eq(res_b["final"], "如实说：脚本还没试跑过", "8b 放行后最终回答=模型的话（现状 pin）")

    # ── 8c：零产物问答（没登记任何产物）→ 一轮直接收尾，零行为变化 ──
    res_c = run_scenario("8c", "今天星期几", [round_text("今天周三")])
    ex.watch("8c", res_c)
    print("场景8c：轮次=%d 最终=%s" % (res_c["rounds"], res_c["final"]))
    ex.eq(res_c["rounds"], 1, "8c LLM 轮次（零产物零干预）")
    ex.check("产物验证闸" not in res_c["stdout"] and "产物登记" not in res_c["stdout"],
             "8c 无闸门日志")
    ex.finish()


if __name__ == "__main__":
    main()

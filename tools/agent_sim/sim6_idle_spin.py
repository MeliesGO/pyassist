# sim6_idle_spin.py —— 场景6 空转轮询（断言形态）：反复查同一状态，结果一直不变。
# 对应真实事故：模型「盯着等变化」式空调用死循环——每次调用都「成功」但毫无进展，
# 旧执行前记窗按指纹第 3 次熔（不分青红皂白），也烧过轮询结果各异被误熔的冤案。
# 防线：Gate2 结果感知熔断 v2 ③（ok 但同（指纹,签名）对第 3 次=无进展空调用 → 回填熔断）
# + think nudge v2（连续 2 轮无写入+结果签名重复 → 停滞提醒一次）。
# 6a 空转熔断：3 次同结果 list → 第 3 次熔 + nudge 同轮注入；think 后 nudge 移除。
# 6b 顺畅轮询对照：结果每轮在变（有进展）→ 不熔不 nudge（v2 前的冤案不再发生）。
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from simlib import (Expect, breaker_count, call, last_tool_content, round_contents,
                    round_text, round_tool, run_scenario)

NUDGE = "连续多轮没有实质进展"


def main():
    ex = Expect("sim6")

    # ── 6a：无进展空转 → 第 3 次回填熔断；停滞 nudge 注入一次；think 后提醒移除 ──
    res_a = run_scenario("6a", "盯着脚本列表，有变化就告诉我", [
        round_tool([call("list_scripts", {})]),
        round_tool([call("list_scripts", {})]),
        round_tool([call("list_scripts", {})]),          # 同（指纹,签名）第 3 次 → 熔
        round_tool([call("think", {"thought": "列表一直没变化，空转被熔，如实告知用户"})]),
        round_text("脚本列表一直没有变化（连查 3 次结果相同），先不等了——有变化时再处理。"),
    ], run_kwargs={"openai_model": "gpt-4o"})   # 非推理族后端：think nudge 生效（缺省 mimo 属推理族自然失效）
    ex.watch("6a", res_a)
    print("场景6a：轮次=%d 工具调用=%d 熔断=%d 最终=%s" % (
        res_a["rounds"], res_a["timeline"].count("llm_tool_call"), breaker_count(res_a), res_a["final"]))
    ex.eq(res_a["rounds"], 5, "6a LLM 轮次")
    ex.eq(res_a["timeline"].count("llm_tool_call"), 4, "6a 工具调用数（3 次空轮询都执行 + think）")
    ex.eq(breaker_count(res_a), 1, "6a 空转熔断恰好 1 次（③ 新覆盖：ok 但无进展第 3 次熔）")
    ex.check("重复调用熔断" in last_tool_content(res_a, 4), "6a 第 3 次空轮询回填熔断错误")
    r4_sys = round_contents(res_a, 4, role="system")
    ex.check(any(NUDGE in c for c in r4_sys), "6a 停滞 nudge 第 4 轮注入（连续 2 轮无写入+结果重复）")
    r5_sys = round_contents(res_a, 5, role="system")
    ex.check(not any(NUDGE in c for c in r5_sys), "6a think 后过时 nudge 被移除（采纳语义保持）")

    # ── 6b：顺畅轮询（结果每轮在变）→ 不熔不 nudge（v2 前「轮询第 3 次被误熔」的冤案平反） ──
    stash = {}

    def seed(home, bridge):
        stash["bridge"] = bridge
        bridge.agent.logs[1] = {"output": "run1", "status": "success", "scriptId": 5, "startedAt": 1}

    def poll_round(i):
        def _f(_msgs):
            # 每轮播种一条新日志 → 本次 read_logs 列表结果与上轮不同（有进展）
            stash["bridge"].agent.logs[i + 1] = {"output": "run%d" % (i + 1), "status": "success",
                                                 "scriptId": 5, "startedAt": i + 1}
            return round_tool([call("read_logs", {})])
        return _f

    res_b = run_scenario("6b", "盯着运行日志，有新记录就汇报", [
        poll_round(1), poll_round(2), poll_round(3),
        round_text("连续 3 次都有新运行记录：run2、run3、run4 均成功。"),
    ], setup=seed, run_kwargs={"openai_model": "gpt-4o"})
    ex.watch("6b", res_b)
    print("场景6b：轮次=%d 熔断=%d 最终=%s" % (res_b["rounds"], breaker_count(res_b), res_b["final"]))
    ex.eq(res_b["rounds"], 4, "6b LLM 轮次")
    ex.eq(breaker_count(res_b), 0, "6b 轮询结果各异：永不熔断（② 行为达成）")
    r4_sys_b = round_contents(res_b, 4, role="system")
    ex.check(not any(NUDGE in c for c in r4_sys_b), "6b 有进展不注停滞 nudge（顺畅推进不打扰）")
    ex.finish()


if __name__ == "__main__":
    main()

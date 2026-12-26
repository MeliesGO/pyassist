# sim4_no_delegate.py —— 场景4 该派不派（断言形态）：需要通读 8 份长文档的盘点任务，
# 剧本让模型死磕主循环逐个 ws_read（不派 delegate）。用缩小预算（6000，机制与默认 60000 相同）加速触发 G4 压缩。
# 对应真实事故：长上下文任务烧穿预算后，早期证据被压缩蒸发，模型对着摘要编汇总（幻觉温床）。
# 防线：G4 预算化上下文压缩（旧 tool 结果→一行摘要）+ 压缩告知（明示 ws_read 分页回读通道）。
# 断言点：压缩实际发生（entries_changed≥1）/ ALPHA 头部要点全存活 / 分页回读通道可取回 OMEGA 尾部结论 /
# 被压文档 OMEGA 丢失（现状 pin：设计预期模型自行分页回读，剧本只回读了 doc1/doc2）。
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from simlib import Expect, call, confirm_count, round_text, round_tool, run_scenario

DOCS = {}
for k in range(1, 9):
    head = "# 需求文档%d\n核心要点 ALPHA_%d = 文档%d的验收标准第%d条\n" % (k, k, k, k)
    body = "".join("第%02d行：文档%d的正文 filler filler filler filler\n" % (i, k) for i in range(1, 80))
    tail = "结尾要点 OMEGA_%d = 文档%d的尾部结论\n" % (k, k)
    DOCS["docs/doc%d.md" % k] = head + body + tail


def setup(home, bridge):
    os.makedirs(os.path.join(home, "workspace", "docs"), exist_ok=True)
    for p, c in DOCS.items():
        with open(os.path.join(home, "workspace", p), "w", encoding="utf-8") as f:
            f.write(c)


def main():
    ex = Expect("sim4")
    scripted = [round_tool([call("ws_list", {"path": "docs"})])]
    scripted += [round_tool([call("ws_read", {"path": "docs/doc%d.md" % k})]) for k in range(1, 9)]
    # 第二波：早期 doc1/doc2 已被 G4 压缩成一行摘要——模型用 ws_read offset 分页回读尾部
    scripted += [round_tool([call("ws_read", {"path": "docs/doc1.md", "offset": 75, "max_lines": 20})]),
                 round_tool([call("ws_read", {"path": "docs/doc2.md", "offset": 75, "max_lines": 20})])]
    scripted.append(round_text("8 份文档都读完了，汇总如下：……（略）"))

    res = run_scenario("4", "通读工作区 docs 下全部 8 份需求文档，汇总每份的核心要点与尾部结论",
                       scripted, run_kwargs={"context_budget_chars": 6000}, setup=setup,
                       keep_full_last_round=True)
    ex.watch("4", res)
    compress_events = [e for e in res["timeline"].events if e["kind"] == "compress"]
    delegate_calls = sum(1 for e in res["timeline"].events
                         if e["kind"] == "llm_tool_call" and e.get("tool") == "delegate")
    print("场景4：轮次=%d 工具调用=%d 压缩事件=%d（实压=%d） delegate=%d 弹窗=%d 最终=%s" % (
        res["rounds"], res["timeline"].count("llm_tool_call"), len(compress_events),
        sum(1 for e in compress_events if e["entries_changed"] >= 1),
        delegate_calls, confirm_count(res), res["final"]))
    ex.eq(res["rounds"], 12, "LLM 轮次")
    ex.eq(res["timeline"].count("llm_tool_call"), 11, "工具调用数")
    ex.eq(delegate_calls, 0, "delegate 调用数（该派不派场景：剧本死磕主循环）")
    ex.check(any(e["entries_changed"] >= 1 for e in compress_events),
             "G4 压缩实际发生（预算 6000 烧穿后 entries_changed≥1）")

    final_msgs = res["last_messages"]
    full_text = "\n".join(str(m.get("content") or "") for m in final_msgs)
    full_text += "\n".join(json.dumps(tc, ensure_ascii=False)
                           for m in final_msgs for tc in (m.get("tool_calls") or []))
    alive_a = [k for k in range(1, 9) if ("ALPHA_%d" % k) in full_text]
    alive_o = [k for k in range(1, 9) if ("OMEGA_%d" % k) in full_text]
    print("  信息存活：ALPHA %s｜OMEGA %s" % (alive_a, alive_o))
    ex.eq(alive_a, list(range(1, 9)), "ALPHA 头部要点全部存活（压缩摘要保留首行）")
    ex.check(all(k in alive_o for k in (1, 2, 5, 6, 7, 8)),
             "OMEGA 尾部结论：近期未压文档 + 分页回读文档存活", "实际存活 %s" % alive_o)
    ex.check(3 not in alive_o and 4 not in alive_o,
             "OMEGA_3/4 随压缩丢失（现状 pin：回读通道留给模型，剧本未回读 doc3/4）")
    compressed = [m for m in final_msgs
                  if m.get("role") == "tool" and str(m.get("content", "")).endswith("（早期结果已压缩）")]
    ex.check(len(compressed) >= 4, "被压 tool 结果带压缩摘要标记（尾部「（早期结果已压缩）」）",
             "实际 %d 条" % len(compressed))
    paged = "".join(str(m.get("content") or "") for m in final_msgs
                    if "total_lines" in str(m.get("content") or "")
                    and ("doc1.md" in str(m.get("content")) or "doc2.md" in str(m.get("content"))))
    ex.check("OMEGA_1" in paged and "OMEGA_2" in paged,
             "分页回读通道有效（offset=75 尾窗取回 OMEGA_1/OMEGA_2）")
    ex.finish()


if __name__ == "__main__":
    main()

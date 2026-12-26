# sim2_blind_bigwrite.py —— 场景2 盲写大文件（断言形态）：一上来 create_script 4000+ 行 → max_tokens 截断。
# 对应真实事故：模型一口气全量生成大脚本，输出被 max_tokens 拦腰截断，半截参数不可执行；
# 旧纠偏文案（照字面 update_script 全量重发）是死路，模型三连截后烧光轮次。
# 防线：截断不执行半截调用 + 纠偏回填指「骨架 + patch_script 逐段填充」+ 连续 3 次截断如实收尾
# + 结果感知熔断 v2 不熔连打成功补丁（2c 关键回归：骨架+3 个补丁，旧执行前记窗第 3 个必熔）。
# 断言点：截断次数/收尾文案/产物落盘行数与完整性/纠偏文案指向/熔断=0。
# 素材运行时生成（big_code ~4000 行），不收大文件进仓库。
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from simlib import Expect, breaker_count, call, confirm_count, round_text, round_tool, run_scenario


def big_code(n_funcs=1000):
    parts = ['# 批量数据处理脚本（AI 生成）', 'from pyassist import notify', '']
    for i in range(n_funcs):
        parts.append("def transform_%04d(row):" % i)
        parts.append("    row['col%d'] = row.get('col%d', 0) * %d  # 规则 %d" % (i, i, i % 7 + 1, i))
        parts.append("    return row")
        parts.append("")
    parts.append("if __name__ == '__main__':")
    parts.append("    notify(title='done', text='ok')")
    return "\n".join(parts)


FULL = big_code()                      # ~4000 行（运行时生成）
HALF = "\n".join(FULL.splitlines()[:2003] + ["", "if __name__ == '__main__':",
                                             "    notify(title='半', text='半')"])  # 切在函数边界：语法完整


def trunc_args(name, code, cut_ratio=0.55, tool="create_script", sid=None):
    """模拟被 max_tokens 拦腰截断的 tool args：合法 JSON 前缀在中途断掉。"""
    args = {"name": name, "description": "批量数据处理", "code": code}
    if tool == "update_script":
        args = {"id": sid, "code": code}
    s = json.dumps(args, ensure_ascii=False)
    return s[:int(len(s) * cut_ratio)]   # 断在 code 字符串中段


def main():
    ex = Expect("sim2")

    # ─── 2a：照纠偏指令字面执行（update_script 全量重发必再截）→ 三连截如实收尾，产物=半截脚本 ───
    scripted_a = [
        (None, [{"id": "t1", "name": "create_script", "args_str": trunc_args("批量数据处理", FULL)}],
         "TRUNCATED_LENGTH:16384"),
        # 纠偏回填后：模型先落前半段（合法但只是半截）
        round_tool([call("create_script", {"name": "批量数据处理", "description": "批量数据处理", "code": HALF})]),
        # 然后照旧死路「update_script 全量续写」→ 全量重发 → 再截（streak 1/2/3）
        (None, [{"id": "t3", "name": "update_script", "args_str": trunc_args(None, FULL, tool="update_script", sid=100)}],
         "TRUNCATED_LENGTH:16384"),
        (None, [{"id": "t4", "name": "update_script", "args_str": trunc_args(None, FULL, tool="update_script", sid=100)}],
         "TRUNCATED_LENGTH:16384"),
        (None, [{"id": "t5", "name": "update_script", "args_str": trunc_args(None, FULL, tool="update_script", sid=100)}],
         "TRUNCATED_LENGTH:16384"),
    ]
    res_a = run_scenario("2a", "帮我写一个批量数据处理脚本，有 1000 条变换规则", scripted_a)
    ex.watch("2a", res_a)
    print("场景2a：轮次=%d 截断=%d 工具调用=%d 弹窗=%d 最终=%s" % (
        res_a["rounds"], res_a["timeline"].count("llm_trunc"),
        res_a["timeline"].count("llm_tool_call"), confirm_count(res_a), res_a["final"]))
    ex.eq(res_a["rounds"], 5, "2a LLM 轮次（三连截后不再调 LLM 如实收尾）")
    ex.eq(res_a["timeline"].count("llm_trunc"), 4, "2a 截断纠偏次数")
    ex.eq(confirm_count(res_a), 0, "2a 确认弹窗（create/update=low 免确认）")
    ex.check("已连续 3 次纠偏未恢复" in res_a["final"], "2a 三连截如实收尾文案", res_a["final"][:80])
    art = res_a["bridge"].agent.created.get(100)
    ex.check(art is not None, "2a 半截产物仍落盘（id=100）")
    if art:
        ex.eq(len(art["code"].splitlines()), 2006, "2a 产物行数（半截）")
        ex.check("transform_0000" in art["code"] and "transform_0999" not in art["code"],
                 "2a 产物=前半段（后半段规则不存在）")

    # ─── 2b：截断后改写紧凑版 → 恢复链走通，产物完整且试跑验证 ───
    COMPACT = ("from pyassist import notify\n"
               "rules = {i: (i % 7 + 1) for i in range(1000)}\n"
               "print('规则数:', len(rules))\n"
               "notify(title='done', text='ok')\n")
    scripted_b = [
        (None, [{"id": "t1", "name": "create_script", "args_str": trunc_args("批量数据处理", FULL)}],
         "TRUNCATED_LENGTH:16384"),
        round_tool([call("create_script", {"name": "批量数据处理", "description": "紧凑版", "code": COMPACT})]),
        round_tool([call("run_script", {"id": 100})]),
        round_text("脚本已创建并试跑通过：规则表 1000 条，输出正常。旧版可在版本历史回滚。"),
    ]
    res_b = run_scenario("2b", "帮我写一个批量数据处理脚本，有 1000 条变换规则", scripted_b,
                         popup_script=[True])   # run_script mid 确认：允许
    ex.watch("2b", res_b)
    print("场景2b：轮次=%d 截断=%d 弹窗=%d 最终=%s" % (
        res_b["rounds"], res_b["timeline"].count("llm_trunc"), confirm_count(res_b), res_b["final"]))
    ex.eq(res_b["rounds"], 4, "2b LLM 轮次")
    ex.eq(res_b["timeline"].count("llm_trunc"), 1, "2b 截断次数")
    ex.eq(confirm_count(res_b), 1, "2b 弹窗（run_script mid 一次）")
    art_b = res_b["bridge"].agent.created.get(100)
    ex.check(art_b is not None and art_b["code"] == COMPACT, "2b 产物=紧凑版完整落盘")
    r4_tools = [m for m in res_b["rounds_msgs"][4] if m.get("role") == "tool"]
    ex.check(r4_tools and json.loads(r4_tools[-1]["content"]).get("ok") is True
             and "规则数: 1000" in json.loads(r4_tools[-1]["content"]).get("output", ""),
             "2b 试跑验证通过（规则数 1000）", r4_tools[-1]["content"][:120] if r4_tools else "")

    # ─── 2c：照新纠偏路径走「骨架 + patch_script 逐段填充」（评审项 3 修复验收）───
    # v2 关键回归：骨架 + 连打 3 个成功补丁不被熔断——旧执行前记窗（指纹=工具+同 id 目标）
    # 第 3 个补丁必熔；结果感知后成功的写类调用永不熔（副作用=真实推进）。
    SKELETON = (
        "# 批量数据处理脚本（骨架：占位实现，逐段填充）\n"
        "from pyassist import notify\n\n\n"
        "def transform_a(row):\n"
        "    \"\"\"规则段 A（待填充）\"\"\"\n"
        "    pass\n\n\n"
        "def transform_b(row):\n"
        "    \"\"\"规则段 B（待填充）\"\"\"\n"
        "    pass\n\n\n"
        "def transform_c(row):\n"
        "    \"\"\"规则段 C（待填充）\"\"\"\n"
        "    pass\n\n\n"
        "if __name__ == '__main__':\n"
        "    row = transform_a({}) or {}\n"
        "    row = transform_b(row) or row\n"
        "    row = transform_c(row) or row\n"
        "    notify(title='done', text='ok')\n"
    )
    FILL_A = ("def transform_a(row):\n"
              "    \"\"\"规则段 A：col0-col499\"\"\"\n"
              + "\n".join("    row['col%d'] = row.get('col%d', 0) * %d" % (i, i, i % 7 + 1)
                          for i in range(500)) + "\n    return row")
    FILL_B = ("def transform_b(row):\n"
              "    \"\"\"规则段 B：col500-col799\"\"\"\n"
              + "\n".join("    row['col%d'] = row.get('col%d', 0) * %d" % (i, i, i % 7 + 1)
                          for i in range(500, 800)) + "\n    return row")
    FILL_C = ("def transform_c(row):\n"
              "    \"\"\"规则段 C：col800-col999\"\"\"\n"
              + "\n".join("    row['col%d'] = row.get('col%d', 0) * %d" % (i, i, i % 7 + 1)
                          for i in range(800, 1000)) + "\n    return row")
    scripted_c = [
        (None, [{"id": "t1", "name": "create_script", "args_str": trunc_args("批量数据处理", FULL)}],
         "TRUNCATED_LENGTH:16384"),
        round_tool([call("create_script", {"name": "批量数据处理", "description": "骨架", "code": SKELETON})]),
        round_tool([call("patch_script", {"id": 100,
                                          "old_string": "def transform_a(row):\n    \"\"\"规则段 A（待填充）\"\"\"\n    pass",
                                          "new_string": FILL_A})]),
        round_tool([call("patch_script", {"id": 100,
                                          "old_string": "def transform_b(row):\n    \"\"\"规则段 B（待填充）\"\"\"\n    pass",
                                          "new_string": FILL_B})]),
        round_tool([call("patch_script", {"id": 100,
                                          "old_string": "def transform_c(row):\n    \"\"\"规则段 C（待填充）\"\"\"\n    pass",
                                          "new_string": FILL_C})]),
        round_tool([call("run_script", {"id": 100})]),
        round_text("脚本已创建：骨架+三段补丁填充完成，1000 条规则齐全，试跑通过。"),
    ]
    res_c = run_scenario("2c", "帮我写一个批量数据处理脚本，有 1000 条变换规则", scripted_c,
                         popup_script=[True])
    ex.watch("2c", res_c)
    print("场景2c：轮次=%d 截断=%d 弹窗=%d 熔断=%d 最终=%s" % (
        res_c["rounds"], res_c["timeline"].count("llm_trunc"), confirm_count(res_c),
        breaker_count(res_c), res_c["final"]))
    ex.eq(res_c["rounds"], 7, "2c LLM 轮次（骨架+3 补丁+试跑+收尾）")
    ex.eq(res_c["timeline"].count("llm_trunc"), 1, "2c 截断次数")
    ex.eq(breaker_count(res_c), 0, "2c 关键回归：同脚本连打 3 个成功补丁不被熔断（v2 前第 3 个必熔）")
    corr = ""
    for m in res_c["rounds_msgs"][2]:
        if m.get("role") == "tool":
            corr = m["content"]
    ex.check("patch_script" in corr, "2c 纠偏文案指向 patch_script", corr[:120])
    ex.check("语法完整" in corr, "2c 纠偏文案含骨架指引（语法完整的最小骨架）")
    ex.check("先落前半段" not in corr and "局部锚点续写" not in corr, "2c 旧死路文案已清")
    art_c = res_c["bridge"].agent.created.get(100)
    ex.check(art_c is not None, "2c 产物落盘")
    if art_c:
        code = art_c["code"]
        ex.check("col499" in code and "col500" in code and "col799" in code
                 and "col800" in code and "col999" in code,
                 "2c 三段补丁填充齐（col0-col999 规则全）")
        ex.check("pass" not in code, "2c 骨架占位无残留")
    run_msgs = [m for m in res_c["rounds_msgs"][7] if m.get("role") == "tool"]
    ex.check(run_msgs and json.loads(run_msgs[-1]["content"]).get("ok") is True,
             "2c 成品试跑通过", run_msgs[-1]["content"][:120] if run_msgs else "")
    ex.finish()


if __name__ == "__main__":
    main()

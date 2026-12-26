# sim7_resume.py —— 场景7 agent 任务断点续跑（internal:assistant 通道，pyext/agentckpt.py）。
# 对应真实事故：无头 agent 长任务（定时技能/反思/目标/MCP run_task）跑过 30 分钟被强杀，
# 计划/进度只在内存（_PLAN_TLS），段死即丢——用户只能手动说「继续」。
# 防线：段运行期维护续跑包 checkpoints/agent_<链id>.json（begin 建档/update_plan 刷新/收尾删除）；
# 超时残留 → 主进程 ExecutionBus 换段重发（resume=1/resume_seg=N/resume_chain=链id）→
# 续跑段 run() 注入「从断点继续」系统消息并恢复计划锚。
# 断言点：7a 续跑段注入文案+计划锚恢复+包刷新 seg；7b 首段建档无注入；7c 包丢失降级提示。
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from simlib import Expect, call, round_contents, round_text, round_tool, run_scenario
from pyext import agentckpt

TASK = "抓两个数据源，清洗合并后出一份统计报告"
PREV_PLAN = [{"text": "抓数据源 A/B 落地 raw", "status": "done", "evidence": "已查询确认"},
             {"text": "清洗合并并生成报告", "status": "pending"}]


def _ckpt_dir(home):
    d = os.path.join(home, "checkpoints")
    os.makedirs(d, exist_ok=True)
    os.environ["PYASSIST_CHECKPOINT_DIR"] = d
    return d


def setup_7a(home, bridge):
    """上一段强杀残留：链 777（=首段 logId）续跑包，计划做了一半。"""
    d = _ckpt_dir(home)
    agentckpt.begin(TASK, {"trigger": "SCHEDULE"}, 0, "777")
    agentckpt.on_plan(PREV_PLAN)
    agentckpt._TLS.ctx = None   # 模拟上段线程消亡（文件残留；TLS 不跨段）


def main():
    ex = Expect("sim7")

    # ── 7a：续跑段（resume=1/resume_seg=1/resume_chain=777）——注入断点上下文+恢复计划锚 ──
    ctx_a = agentckpt.context_from_extras(
        TASK, {"trigger": "SCHEDULE", "resume": "1", "resume_seg": "1", "resume_chain": "777"}, 888)
    res_a = run_scenario("7a", TASK, [
        round_tool([call("update_plan", {"steps": [
            dict(PREV_PLAN[0]),
            {"text": "清洗合并并生成报告", "status": "done", "evidence": "已完成说明"}]})]),
        round_text("报告已生成，全部完成。"),
    ], setup=setup_7a, run_kwargs={"ckpt_ctx": ctx_a})
    ex.watch("7a", res_a)
    print("场景7a：轮次=%d 最终=%s" % (res_a["rounds"], res_a["final"]))
    ex.eq(res_a["rounds"], 2, "7a LLM 轮次（计划锚恢复后无 G5 拦截）")
    r1_sys = round_contents(res_a, 1, role="system")
    ex.check(any("断点续跑" in c and "第 2 段" in c for c in r1_sys), "7a 首轮注入续跑系统消息")
    ex.check(any("[x] 1. 抓数据源 A/B 落地 raw" in c and "别重做" in c for c in r1_sys),
             "7a 注入含上段计划进度与别重做纪律")
    ex.check(any(c.startswith("[当前计划]") and "清洗合并并生成报告" in c for c in r1_sys),
             "7a 计划锚恢复（首轮即带 [当前计划] 槽位）")
    ex.check("[agent] 断点续跑：第 2 段接续链 777（上一段包 已读）" in res_a["stdout"],
             "7a 续跑日志（链 id 对齐）")
    pkg = agentckpt.load("777")
    ex.check(pkg is not None and pkg.get("seg") == 1, "7a 续跑包刷新为本段 seg=1")
    ex.check(bool(pkg) and pkg["plan"][1]["status"] == "done", "7a 续跑包计划随 update_plan 刷新")
    ex.check(bool(pkg) and "已完成 2/2 步" in pkg["progress"], "7a 进度汇总派生")

    # ── 7b：首段（无 resume 键）——建档 agent_<logId>.json，无续跑注入 ──
    ctx_b = agentckpt.context_from_extras(TASK, {"trigger": "SCHEDULE"}, 888)
    res_b = run_scenario("7b", TASK, [
        round_tool([call("update_plan", {"steps": [
            {"text": "抓数据源 A/B 落地 raw", "status": "done", "evidence": "已查询确认"},
            {"text": "清洗合并并生成报告", "status": "done", "evidence": "已完成说明"}]})]),
        round_text("报告已生成。"),
    ], setup=lambda home, bridge: _ckpt_dir(home), run_kwargs={"ckpt_ctx": ctx_b})
    ex.watch("7b", res_b)
    print("场景7b：轮次=%d 最终=%s" % (res_b["rounds"], res_b["final"]))
    ex.eq(res_b["rounds"], 2, "7b LLM 轮次")
    r1_sys_b = round_contents(res_b, 1, role="system")
    ex.check(not any("断点续跑" in c for c in r1_sys_b), "7b 首段无续跑注入")
    pkg_b = agentckpt.load("888")
    ex.check(bool(pkg_b) and pkg_b.get("seg") == 0 and len(pkg_b.get("plan") or []) == 2,
             "7b 首段建档：链 id=本段 logId，计划落盘")

    # ── 7c：续跑段但包丢失（resume=1 无文件）——降级提示核对现状，不炸 ──
    ctx_c = agentckpt.context_from_extras(
        TASK, {"trigger": "mcp", "resume": "1", "resume_seg": "2", "resume_chain": "404"}, 999)
    res_c = run_scenario("7c", TASK, [round_text("核对现状后重新完成。")],
                         setup=lambda home, bridge: _ckpt_dir(home),
                         run_kwargs={"ckpt_ctx": ctx_c})
    ex.watch("7c", res_c)
    print("场景7c：轮次=%d 最终=%s" % (res_c["rounds"], res_c["final"]))
    r1_sys_c = round_contents(res_c, 1, role="system")
    ex.check(any("断点续跑" in c and "已丢失" in c for c in r1_sys_c), "7c 包丢失降级注入")
    ex.check("丢失降级" in res_c["stdout"], "7c 降级日志")
    ex.check(agentckpt.load("404") is not None, "7c 本段仍建自己的续跑包（再超时还能续）")
    ex.finish()


if __name__ == "__main__":
    main()

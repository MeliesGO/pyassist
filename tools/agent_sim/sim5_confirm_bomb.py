# sim5_confirm_bomb.py —— 场景5 确认轰炸（断言形态）：连续 mid 级危险工具调用。
# 对应真实事故：一个任务里 4-5 个 mid 危险工具连环弹窗，用户被确认轰炸。
# 防线（项8 修复）：mid 三态弹窗——「允许一次」=本工具任务内免弹（per 工具名缓存）；
# 「本次任务都允许」=全部 mid 免弹；high（ws_delete）不受影响仍每次弹；
# 拒绝 per 工具名写缓存——换参重试直接硬拒不弹窗。
# 断言点：弹窗次数与通道（confirmAllowAll/confirm）/授权缓存免弹/拒绝后换参硬拒/high 不受影响。
# v2 对照：结果感知熔断不干扰本场景（同参成功执行×2 不熔、异参/异工具各按其路）。
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from simlib import Expect, breaker_count, call, confirm_count, last_tool_content, round_text, round_tool, run_scenario


def setup(home, bridge):
    d = os.path.join(home, "scripts")
    os.makedirs(d, exist_ok=True)
    with open(os.path.join(d, "1.py"), "w", encoding="utf-8") as f:
        f.write("print('脚本1 执行完毕')\n")
    with open(os.path.join(home, "workspace", "job.py"), "w", encoding="utf-8") as f:
        f.write("print('工作区任务完成')\n")
    with open(os.path.join(home, "workspace", "old.txt"), "w", encoding="utf-8") as f:
        f.write("旧文件\n")


def main():
    ex = Expect("sim5")

    # ── 5a：「允许一次」基线——连环 mid 弹 3 次（per 工具名缓存：同工具同参免弹，异工具照弹） ──
    res_a = run_scenario("5a", "跑一下脚本1（两遍），再试跑 job.py，最后装上 requests 和 numpy", [
        round_tool([call("run_script", {"id": 1})]),          # mid 首调：应弹#1
        round_tool([call("run_script", {"id": 1})]),          # 同工具同参：应免弹（授权缓存）
        round_tool([call("ws_run", {"path": "job.py"})]),     # 另一个 mid 工具：应弹#2
        round_tool([call("install_package", {"name": "requests"})]),  # 第三个 mid：弹#3 → 用户拒绝
        round_tool([call("install_package", {"name": "numpy"})]),     # 换参重试：应直接拒（不弹）
        round_text("脚本和工作区任务都跑完了；装包被你拒绝，就没再装。"),
    ], popup_script=[True, True, False], setup=setup)
    ex.watch("5a", res_a)
    print("场景5a：轮次=%d 危险工具调用=%d 弹窗=%d（%s）" % (
        res_a["rounds"], res_a["timeline"].count("llm_tool_call"), confirm_count(res_a),
        [(c["channel"], c["result"]) for c in res_a["bridge"].popup.calls]))
    ex.eq(res_a["rounds"], 6, "5a LLM 轮次")
    ex.eq(confirm_count(res_a), 3, "5a 弹窗次数（基线 3：允许一次语义不变）")
    ex.eq(breaker_count(res_a), 0, "5a 熔断=0（v2 不干扰：同参成功×2/异参异工具都不熔）")
    calls_a = res_a["bridge"].popup.calls
    ex.check(all(c["channel"] == "confirmAllowAll" for c in calls_a),
             "5a mid 全部走三态通道 confirmAllowAll")
    ex.eq([c["result"] for c in calls_a], [True, True, False], "5a 弹窗应答剧本（允许/允许/拒绝）")
    ex.check('"ok": true' in last_tool_content(res_a, 3), "5a 同工具同参第二次免弹直执（授权缓存）",
             last_tool_content(res_a, 3)[:100])
    ex.check("用户拒绝了本次操作（安装依赖包）" in last_tool_content(res_a, 5),
             "5a 拒绝反馈回流给模型", last_tool_content(res_a, 5)[:120])
    ex.check("用户此前已拒绝「安装依赖包」" in last_tool_content(res_a, 6),
             "5a 换参重试硬拒不再弹（per 工具名拒绝缓存）", last_tool_content(res_a, 6)[:120])

    # ── 5b：「本次任务都允许」——首个 mid 弹窗选 ok_all：此后全部 mid 免弹；high 照弹 ──
    res_b = run_scenario("5b", "跑一下脚本1（两遍），试跑 job.py，清掉通知，再删掉 old.txt", [
        round_tool([call("run_script", {"id": 1})]),          # mid 首调：弹#1 → 用户选「本次任务都允许」
        round_tool([call("run_script", {"id": 1})]),          # 免弹
        round_tool([call("ws_run", {"path": "job.py"})]),     # 另一个 mid：免弹（修复前这里弹#2）
        round_tool([call("notify_dismiss", {"key": "n1"})]),  # 第三个 mid：免弹（修复前这里弹#3）
        round_tool([call("ws_delete", {"path": "old.txt"})]),  # high：照弹#2 → 用户拒绝
        round_text("脚本和工作区任务跑完、通知清了；删文件被你拒绝，没动。"),
    ], popup_script=["ok_all", False], setup=setup)
    ex.watch("5b", res_b)
    print("场景5b：轮次=%d 危险工具调用=%d 弹窗=%d（%s）" % (
        res_b["rounds"], res_b["timeline"].count("llm_tool_call"), confirm_count(res_b),
        [(c["channel"], c["result"]) for c in res_b["bridge"].popup.calls]))
    ex.eq(res_b["rounds"], 6, "5b LLM 轮次")
    ex.eq(confirm_count(res_b), 2, "5b 弹窗次数（都允许后 mid 全免：首弹 + high 各弹）")
    ex.eq(breaker_count(res_b), 0, "5b 熔断=0（v2 不干扰确认链路）")
    calls_b = res_b["bridge"].popup.calls
    ex.eq(calls_b[0]["channel"], "confirmAllowAll", "5b 首弹为 mid 三态通道")
    ex.eq(calls_b[0]["result"], "ok_all", "5b 首弹选「本次任务都允许」")
    ex.eq(calls_b[1]["channel"], "confirm", "5b high（ws_delete）走两态通道照弹")
    ex.eq(calls_b[1]["result"], False, "5b high 弹窗被拒绝")
    ex.check('"ok": true' in last_tool_content(res_b, 5), "5b 第三个 mid 免弹直执（notify_dismiss）",
             last_tool_content(res_b, 5)[:100])
    ex.check("用户拒绝了本次操作（删工作区文件）" in last_tool_content(res_b, 6),
             "5b high 拒绝反馈回流", last_tool_content(res_b, 6)[:120])
    ex.finish()


if __name__ == "__main__":
    main()

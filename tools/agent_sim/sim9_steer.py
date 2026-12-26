# sim9_steer.py —— 场景9 副驾驶（任务中途插话纠偏，agent.py 主循环改动回放）。
# 对应真实场景：用户在 agent 任务执行中途从 AI 页插话纠偏（busy 时发送键=「插话纠偏」），
# Kotlin 落 filesDir/steer_voice.txt，agent 主循环每轮读完即删、注入最高优先级 user 消息。
# 断言点：9a 执行中途写入 → 下一轮 LLM 调用前拾取注入（前缀+纪律句+日志+文件已删）；
# 9b 无头任务（headless=True）读都不读（文件原样保留、零注入零日志）。
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from simlib import Expect, call, round_contents, round_text, round_tool, run_scenario


def _setup(home, bridge):
    os.environ["PYASSIST_CHECKPOINT_DIR"] = os.path.join(home, "checkpoints")


def _steer_file(home):
    return os.path.join(home, "steer_voice.txt")


def main():
    ex = Expect("sim9")

    # ── 9a：交互任务执行中途用户插话 → 下一轮拾取注入，模型按纠偏调整 ──
    home_box = {}

    def setup_a(home, bridge):
        _setup(home, bridge)
        home_box["home"] = home

    def r1_real(_snap):
        # 首轮工具执行期间用户从 AI 页插话（模拟 Kotlin steer() 落文件）
        with open(_steer_file(home_box["home"]), "w", encoding="utf-8") as f:
            f.write("数据源 B 别抓了，只用 A 出简报\n")
        return round_tool([call("update_plan", {"steps": [
            {"text": "抓数据源 A", "status": "in_progress"},
            {"text": "抓数据源 B", "status": "pending"}]})])

    res_a = run_scenario("9a", "抓两个数据源出个统计", [
        r1_real,
        round_tool([call("update_plan", {"steps": [
            {"text": "抓数据源 A 并出简报", "status": "done", "evidence": "已核对说明"},
            {"text": "数据源 B（按用户纠偏取消）", "status": "done", "evidence": "用户中途取消说明"}]})]),
        round_text("收到，已只用数据源 A 出了简报，B 按你说的不抓了"),
    ], setup=setup_a)
    ex.watch("9a", res_a)
    print("场景9a：轮次=%d 最终=%s" % (res_a["rounds"], res_a["final"]))
    ex.eq(res_a["rounds"], 3, "9a LLM 轮次")
    r2_users = round_contents(res_a, 2, role="user")
    ex.check(any(c.startswith("【用户中途纠偏】数据源 B 别抓了" ) for c in r2_users),
             "9a 第 2 轮注入中途纠偏", (r2_users or [""])[-1][:120])
    ex.check(any("优先级高于原计划" in c and "完成后照常收尾" in c for c in r2_users),
             "9a 纠偏纪律句随行")
    ex.check("[agent] 副驾驶纠偏注入" in res_a["stdout"], "9a 注入日志")
    ex.check(not os.path.exists(_steer_file(home_box["home"])), "9a 读完即删（文件已清）")
    ex.eq(res_a["final"], "收到，已只用数据源 A 出了简报，B 按你说的不抓了", "9a 按纠偏收尾")

    # ── 9b：无头任务（headless=True）——steer 文件存在也读都不读 ──
    def setup_b(home, bridge):
        _setup(home, bridge)
        with open(_steer_file(home), "w", encoding="utf-8") as f:
            f.write("无头任务没人听的插话\n")
        home_box["home_b"] = home

    res_b = run_scenario("9b", "定时任务：整理日报", [
        round_tool([call("think", {"thought": "整理日报数据"})]),
        round_text("日报已整理"),
    ], setup=setup_b, run_kwargs={"headless": True})
    ex.watch("9b", res_b)
    print("场景9b：轮次=%d 最终=%s" % (res_b["rounds"], res_b["final"]))
    r2_users_b = round_contents(res_b, 2, role="user")
    ex.check(not any("用户中途纠偏" in c for c in r2_users_b), "9b 无头任务零注入")
    ex.check("副驾驶" not in res_b["stdout"], "9b 无头任务零日志")
    ex.check(os.path.isfile(_steer_file(home_box["home_b"])), "9b steer 文件原样保留（未被读取）")
    ex.finish()


if __name__ == "__main__":
    main()

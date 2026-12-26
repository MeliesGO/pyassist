# long-run
# lab_verify.py —— Lab 端到端 + 持续心智真机验证（一次性验证脚本，自清理不留残留）。
# ① Lab 全生命周期：create→activate→臂值生效→信号→analyze 判优胜→adopt（setattr 验证）→reset 回默认
# ② mind 真实数据批：daily_batch()（USB 连接=充电 → 可能临时拉起 llama-server 做 LLM 消化，约 3 分钟）
# ③ nightops 三阶段巡检：skillgrow（空池）/ experiment（无到期）/ mind（游标推进后空转）
# 结果落 lab_verify_result.json（工作区根）。
import json
import time

import pyassist
import pyext.agent as agent
from pyext import lab, mind, nightops

R = {"ts": time.time()}


def _save():
    with open("lab_verify_result.json", "w", encoding="utf-8") as f:
        json.dump(R, f, ensure_ascii=False, indent=1)


try:
    # 清理前次验证残留（同参数单实验闸会拒绝新的 running——先关旧实验）
    for e0 in lab.list_exps():
        if e0.get("param") == "recall_min" and e0.get("status") in ("proposed", "running", "analyzed"):
            lab.reject(e0["id"])
    r = lab.create("recall_min", 0.30, 0.40, duration_days=1, min_samples=3)
    eid = r["experiment"]["id"]
    R["create"] = r["ok"]
    R["activate"] = lab.activate(eid, now=time.time())["ok"]
    e = [x for x in lab.list_exps() if x["id"] == eid][0]
    arm = lab.arm_for(e)
    s, m = agent._recall_thresholds()
    R["thresholds_during"] = {"arm": arm, "min": m,
                              "matches_arm": (m == 0.40) if arm == "b" else (m == 0.30)}
    for _ in range(5):
        lab.record_signal(eid, "a", False)   # a 臂 5 条（min_samples 钳位下限 5）
    for _ in range(6):
        lab.record_signal(eid, "b", True)
    an = lab.analyze(now=time.time() + 2 * 86400)
    R["analyze_hit"] = eid in an["analyzed"]
    R["extended_hit"] = eid in an["extended"]
    e = [x for x in lab.list_exps() if x["id"] == eid][0]
    if e["result"]:
        R["winner"] = e["result"]["winner"]
        R["conclusion"] = e["result"]["conclusion"]
    ad = lab.adopt(eid, "b")
    R["adopt"] = {"ok": ad.get("ok"), "agent_attr": agent._RECALL_INJECT_MIN}
    rs = lab.reset_param("recall_min")
    R["reset"] = {"ok": rs.get("ok"), "agent_attr": agent._RECALL_INJECT_MIN}
except Exception as e:
    R["lab_error"] = str(e)
_save()

try:
    mr = mind.daily_batch()
    mn = mind.load_now() or {}
    R["mind"] = {"via": mr.get("via"), "empty": mr.get("empty"),
                 "attention": (mn.get("attention") or [])[:3],
                 "now": (mn.get("now") or "")[:60],
                 "stats": mn.get("stats")}
except Exception as e:
    R["mind_error"] = str(e)
_save()

try:
    rs = nightops.run_stages(["skillgrow", "experiment", "mind"])
    R["nightops"] = [{k: x[k] for k in ("stage", "ok", "note")} for x in rs]
except Exception as e:
    R["nightops_error"] = str(e)

R["done"] = True
_save()
print("[lab_verify] 完成：" + json.dumps({k: R[k] for k in R if k in ("create", "activate", "winner", "adopt", "reset", "mind", "done")}, ensure_ascii=False)[:300])

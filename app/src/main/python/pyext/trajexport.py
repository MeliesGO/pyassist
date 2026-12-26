# pyext/trajexport.py —— 轨迹导出（agent 上下文进化 P0）：run_logs+run_steps → 工作区 JSONL。
# 调用方向：Python → Kotlin AgentApi.exportTrajectories（Room 查询/写文件都在 Kotlin 侧）。
# 产物：<工作区>/distill/trajectories_<yyyymmdd>.jsonl——SFT/偏好语料的原料（离线蒸馏管线在 PC 侧消费）。
# 这是「数据飞轮」的起点：轨迹每天都该攒，训练与否以后再说——时间不可回补的只有数据。
import json

from pyassist import _bridge


def export(days=30, limit=500):
    """导出近 days 天的 agent 轨迹 → {"ok","path","count","days","limit","steps_runs"}；
    桥不可用/参数非法 → {"ok": False, "error": ...}（不抛异常）。days 1-365、limit 1-2000（Kotlin 侧再钳）。"""
    try:
        d = max(1, min(int(days), 365))
        cap = max(1, min(int(limit), 2000))
    except (TypeError, ValueError):
        return {"ok": False, "error": "days/limit 须为整数"}
    try:
        raw = _bridge.get_bridge().agent.exportTrajectories(d, cap)
    except Exception as e:
        return {"ok": False, "error": "桥调用失败: %s" % e}
    try:
        r = json.loads(raw or "")
    except ValueError:
        return {"ok": False, "error": "桥返回不可解析: %s" % (raw or "")[:200]}
    if not isinstance(r, dict):
        return {"ok": False, "error": "桥返回形态异常"}
    return r

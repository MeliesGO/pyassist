# pyext/skillgrow.py —— 技能自生长（质变候选⑧，docs/质变缺口研究 第三轮）：能力上限每天自己抬高。
# 采集方向：agent.py 主循环成功收尾点（completed=True，与 _capture_experience 同点，agent_sim 覆盖）
#   → harvest() → state.db state_kv[skill_candidates] 候选池（纯落盘零 LLM；旧
#   $HOME/skill_candidates.json 仅首次迁移只读读取）。
# 编译方向：SkillGrowScheduler（夜循环，internal:skillgrow action=compile）→ compile_pending()
#   → 风险闸 + 验证门 → 桥 createSkill 入库，可被 AI 页「我的技能」/能力注册表发现复用。
#
# 三道纪律（设计钉死，测试钉住）：
#   1. 质量门：只收「真用了工具且全部成功」的完成态任务；收尾未闭环（unclosed）的假成功
#      在 agent 侧已被 completed=False 拦住不进池；子代理任务由顶层统一不单收。
#   2. 安全面：编译产物一律**无触发词、无定时**（createSkill 传空 triggerPhrase/scheduleCron）
#      ——技能自生长不得劫持触发路由、不得自繁殖定时任务；名称统一「自动·」前缀；
#      撞名且非本通道产物（描述无标记）→ 跳过不覆盖。触发词/定时由机主在技能页手动加。
#   3. 稀释闸：池 cap + 同任务归一化去重（重演只加 hits 不堆条目）+ 每日采集上限。
import json
import os
import re
import time

from pyext import statestore

POOL = "skill_candidates.json"
POOL_CAP = 50                 # 候选池硬上限（最旧的挤出；编译过的条目同样占位供审计）
DAILY_HARVEST_CAP = 10        # 每日采集上限（防某天批量任务把池灌满）
NAME_PREFIX = "自动·"         # 编译技能统一前缀（与手建技能区分；同任务重编译=同名更新=刷新）
MARKER = "技能自生长"          # description 标记：撞名判定「是不是本通道产物」的唯一依据
_TEMPLATE_STEPS_CAP = 8       # 模板步骤上限

# 高危意图词：命中即不采不编（技能自生长 v1 不碰高危面；高危动作技能只能人教）
_RISK_WORDS = ("删除", "卸载", "转账", "支付", "付款", "密码", "验证码", "恢复出厂", "格式化", "清除数据")

# 归一化时剔除的称呼差异（「帮我/请/麻烦」不影响配方本质）
_NORM_STRIP = re.compile(r"(帮我|帮忙|请|麻烦|一下|谢谢)")


def norm_task(t):
    """任务文本归一化（纯函数）：去空白/客套词/小写，截 80——同任务去重键。"""
    s = _NORM_STRIP.sub("", (t or "").strip().lower())
    return re.sub(r"\s+", "", s)[:80]


def _path():
    return os.path.join(os.environ.get("HOME") or ".", POOL)


def load_pool():
    """读候选池（损坏/缺失返回 []）。条目字段：
    {id, ts, task, task_key, final, tools, rounds, source, hits, status, skill, reason}
    status ∈ pending | compiled | rejected"""
    data = statestore.get_json("skill_candidates", _path(), [])
    if not isinstance(data, list):
        return []
    return [c for c in data if isinstance(c, dict) and c.get("id")]


def _save_pool(pool):
    statestore.put_json("skill_candidates", pool)


def _harvested_today(pool, now=None):
    today = time.strftime("%Y%m%d", time.localtime(now if now is not None else time.time()))
    return sum(1 for c in pool if time.strftime("%Y%m%d", time.localtime(c.get("ts") or 0)) == today)


def harvest(task, final, tools_used, rounds, source=""):
    """采集一条成功任务进候选池（agent.py 成功收尾点调用；全部 best-effort 不炸主流程）。

    闸门：高危意图词不采；无工具/含失败工具不采（纯聊天与假成功都不是配方）；
    同任务（归一化键）已在池 → hits+1 刷新（重演=更有资格编译）而非堆条目；
    当日采集达 DAILY_HARVEST_CAP 静默跳过。返回 {"ok", "saved", "candidate"?}。"""
    try:
        task = (task or "").strip()
        if not task:
            return {"ok": True, "saved": False}
        if any(w in task for w in _RISK_WORDS):
            return {"ok": True, "saved": False}
        tools = []
        for t in tools_used or []:
            name = str(t.get("tool") or "").strip()
            if name and t.get("ok") and name not in tools:
                tools.append(name)
        if not tools:
            return {"ok": True, "saved": False}  # 纯对话式成功：没有可沉淀的配方
        pool = load_pool()
        if _harvested_today(pool) >= DAILY_HARVEST_CAP:
            return {"ok": True, "saved": False}
        key = norm_task(task)
        for c in pool:
            if c.get("task_key") == key:
                c["hits"] = int(c.get("hits") or 1) + 1
                c["ts"] = int(time.time())
                _save_pool(pool)
                print("[skillgrow] 候选重演 +%d：%s" % (c["hits"], task[:24]))
                return {"ok": True, "saved": True, "candidate": c}
        cand = {
            "id": "sg_%d" % int(time.time() * 1000),
            "ts": int(time.time()),
            "task": task[:120],
            "task_key": key,
            "final": (final or "").strip()[:200],
            "tools": tools,
            "rounds": int(rounds or 0),
            "source": (source or "").strip()[:40],
            "hits": 1,
            "status": "pending",
            "skill": "",
            "reason": "",
        }
        pool.append(cand)
        pool = pool[-POOL_CAP:]
        _save_pool(pool)
        print("[skillgrow] 已采集候选：%s（工具 %d 个）" % (task[:24], len(tools)))
        return {"ok": True, "saved": True, "candidate": cand}
    except Exception as e:
        print("[skillgrow] 采集异常（忽略）: %s" % e)
        return {"ok": False, "saved": False}


def _own_skill(skills, name):
    """撞名判定（纯函数）：同名技能存在且描述带本通道标记 → 可安全更新；否则 None。"""
    for s in skills or []:
        if str(s.get("name") or "").strip() == name:
            desc = str(s.get("description") or "")
            return s if desc.startswith(MARKER) else None
    return {}


def compile_one(c, skills=None, create_skill=None, now=None):
    """编译一条候选（验证门 + 入库）。返回 {"ok", "skill", "reason"}。

    验证门（确定性，零 LLM）：
      a. 有工具序列（配方本体）；b. 高危词复检；c. 撞名安全：同名技能存在且描述
      无本通道标记 → 拒绝（绝不覆盖机主手建技能）。
    安全面：createSkill 恒传空触发词与空 cron——技能自生长产物不劫持路由不挂定时。
    create_skill：桥函数注入点（默认 agent._bridge_tool("createSkill", ...)），测试可桩。"""
    now = now if now is not None else time.time()
    task = str(c.get("task") or "").strip()
    tools = [str(t) for t in (c.get("tools") or []) if str(t).strip()]
    if not task or not tools:
        return {"ok": False, "reason": "缺任务或工具序列"}
    if any(w in task for w in _RISK_WORDS):
        return {"ok": False, "reason": "高危意图词，不编译"}
    name = NAME_PREFIX + norm_task(task)[:10]
    date = time.strftime("%m-%d", time.localtime(now))
    steps = []
    for t in tools:
        label = t
        try:
            from pyext import agent
            label = agent._tool_label(t) or t
        except Exception:
            pass
        if not steps or steps[-1][1] != t:
            steps.append((label, t))
    steps = steps[:_TEMPLATE_STEPS_CAP]
    step_lines = "\n".join("%d. %s（%s）" % (i + 1, lb, tl) for i, (lb, tl) in enumerate(steps))
    final = str(c.get("final") or "").strip()[:120]
    template = (
        "%s\n\n"
        "（本配方由技能自生长从 %s 的一次成功执行中沉淀，可参考套用，按当下情况灵活调整；"
        "与当时不符就停下说明，不要硬套）\n"
        "建议步骤：\n%s\n"
        % (task, date, step_lines)
    )
    if final:
        template += "上次结果摘要：%s\n" % final
    template += "收尾：结果如实汇报（有数字给数字）。"

    if create_skill is None:
        def create_skill(n, desc, trigger, tpl, cron):
            from pyassist import _bridge
            return _bridge.get_bridge().agent.createSkill(n, desc, trigger, tpl, cron)

    skills = skills if skills is not None else _load_skills_safe()
    own = _own_skill(skills, name)
    if own is None:
        return {"ok": False, "reason": "名称「%s」被机主技能占用，不覆盖" % name}
    desc = "%s · %s 成功任务沉淀" % (MARKER, date)
    try:
        res = create_skill(name, desc, "", template, "")  # 触发词/cron 恒空：安全面
        obj = json.loads(res) if isinstance(res, str) else (res or {})
        if not obj.get("ok"):
            return {"ok": False, "reason": str(obj.get("error") or "createSkill 失败")}
    except Exception as e:
        return {"ok": False, "reason": "入库异常：%s" % e}
    return {"ok": True, "skill": name, "updated": bool(obj.get("updated"))}


def _load_skills_safe():
    try:
        from pyext import agent
        return agent._load_skills() or []
    except Exception:
        return []


def compile_pending(now=None):
    """编译全部 pending 候选（夜循环入口）。返回 {"compiled", "failed", "pool"}。"""
    pool = load_pool()
    compiled = failed = 0
    for c in pool:
        if c.get("status") != "pending":
            continue
        r = compile_one(c, now=now)
        if r.get("ok"):
            c["status"] = "compiled"
            c["skill"] = r.get("skill") or ""
            c["reason"] = ""
            compiled += 1
        else:
            # 失败保持 pending（次日重试）；结构性拒绝（高危/撞名）标 rejected 不再试
            reason = r.get("reason") or ""
            if "占用" in reason or "高危" in reason:
                c["status"] = "rejected"
                c["reason"] = reason
                failed += 1
            else:
                c["reason"] = reason
        _save_pool(pool)
    print("[skillgrow] 编译完成：成功 %d / 拒绝 %d（池 %d 条）" % (compiled, failed, len(pool)))
    return {"compiled": compiled, "failed": failed, "pool": len(pool)}


def stats():
    """候选池统计（纯读）：按 status 计数。"""
    pool = load_pool()
    out = {"pending": 0, "compiled": 0, "rejected": 0, "total": len(pool)}
    for c in pool:
        st = c.get("status") if c.get("status") in ("pending", "compiled", "rejected") else "pending"
        out[st] += 1
    return out


def main():
    """internal:skillgrow 入口（SkillGrowScheduler 夜循环调起）：extras 契约
    {"action": "compile"}（默认）= 编译全部 pending；{"action": "stats"} = 打印统计。"""
    try:
        from pyassist import _bridge
        extras = _bridge.extras() or {}
    except Exception:
        extras = {}
    action = (extras.get("action") or "compile").strip()
    if action == "stats":
        print("[skillgrow] 统计：%s" % json.dumps(stats(), ensure_ascii=False))
    else:
        compile_pending()

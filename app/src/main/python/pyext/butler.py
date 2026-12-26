# pyext/butler.py —— 管家张罗（感官 S3）：触发器健康巡检 + 小事先斩后奏 + 低风险自主执行单（N2）。
# 调用方向：ProactiveScheduler/反思/模式挖掘/pursuit 经 internal:butler 通道 → main() →
#   check_trigger_health() / report_action() / act() → chat_post 主动汇报。
#
# 设计（方案§四④）：管家不是只报告，要「张罗」——
#   ① 巡检：闲置/从未触发的触发器 → 建议清理或修复（submit_proposal，大事请示）
#   ② 汇报：小事先斩后奏（修好脚本/建好触发器）→ chat_post 主动说一声
#   ③ 分寸：巡检结论宁缺毋滥（没异常不说话），汇报简洁。
#   ④ 动手（N2 主动做事，docs/质变缺口研究v2）：pursuit 等机会方经 B3 队列排「执行单」
#      （idem 幂等 + 窗口限白天）→ act() 用 ACT_TOOLS 自主区白名单跑 agent 干实事 →
#      report_action 先斩后奏。纪律：执行单必须走 B3（窗口/幂等/留痕），不能绕过直跑。
import json
import time

# 闲置判定：超此时长从未触发 = 可疑
NEVER_FIRED_DAYS = 7
# 闲置判定：超此时长没触发过 = 可能不需要了
IDLE_DAYS = 30

# ─── N2 低风险自主区白名单（先斩后奏的「动手」面）───
# 分寸（主动智能施工方案 P3）：修脚本/试跑/整理/记进展可「做」；以下一律不做——
# create_script（造新东西走反思/交互通道）、create_trigger（P2-11 自繁殖闸，走 submit_proposal）、
# job_*（执行单不得再排队，链长=1）、notify（打扰面；汇报统一走收尾 report_action）。
# 白名单命中 = 预授权免确认（agent._confirm_dangerous allowed 分支），headless=True 下
# 未入单的需确认工具直接短路报错不弹窗——白名单即执行单的全部权限。
ACT_TOOLS = [
    "goal_list", "goal_update",
    "list_data_spaces", "query_data", "data_stats",
    "memory_search", "memory_save", "vdb_list_spaces", "vdb_search", "vdb_scan",
    "list_scripts", "get_script", "run_script", "ensure_imports", "update_script",
    "list_webapps", "read_webapp_file", "run_webapp_script",
    "list_triggers",
    "submit_proposal", "think", "update_plan", "get_time",
]


def _days_ago_ms(days):
    return (time.time() - days * 86400) * 1000


def check_trigger_health(now=None):
    """触发器健康巡检（纯逻辑 + 桥查询）：返回 {"ok", "issues": [...], "summary"}。

    issues 类型：
    - never_fired：创建超 7 天从未触发（可能配置有问题/不需要）
    - idle：超 30 天没触发过（可能已过时）
    - disabled：长期停用（让用户知道）
    """
    now = now if now is not None else time.time()
    try:
        from pyassist import _bridge
        raw = _bridge.get_bridge().agent.listTriggers()
    except Exception:
        raw = ""
    triggers = []
    try:
        arr = json.loads(raw) if raw else []
        if isinstance(arr, list):
            triggers = arr
    except Exception:
        triggers = []

    issues = []
    for t in triggers:
        if not isinstance(t, dict):
            continue
        tid = t.get("id")
        name = t.get("name") or t.get("scriptName") or ("触发器#%s" % tid)
        typ = t.get("type") or t.get("triggerType") or "?"
        enabled = bool(t.get("enabled", True))
        last_fired = float(t.get("lastFiredAt") or 0)
        created = float(t.get("createdAt") or 0) or now * 1000

        if not enabled:
            issues.append({"type": "disabled", "id": tid, "name": name,
                           "detail": "已停用（%s）" % typ})
            continue
        if last_fired <= 0:
            # 从未触发：创建超 7 天才算可疑
            if created < _days_ago_ms(NEVER_FIRED_DAYS):
                issues.append({"type": "never_fired", "id": tid, "name": name,
                               "detail": "创建超 %d 天从未触发（%s）" % (NEVER_FIRED_DAYS, typ)})
        elif last_fired < _days_ago_ms(IDLE_DAYS):
            issues.append({"type": "idle", "id": tid, "name": name,
                           "detail": "超 %d 天没触发过（%s）" % (IDLE_DAYS, typ)})

    # 摘要（给主动消息用）
    if not issues:
        summary = "触发器都健康，无需操心。"
    else:
        never = sum(1 for i in issues if i["type"] == "never_fired")
        idle = sum(1 for i in issues if i["type"] == "idle")
        dis = sum(1 for i in issues if i["type"] == "disabled")
        parts = []
        if never:
            parts.append("%d 个从未触发" % never)
        if idle:
            parts.append("%d 个闲置" % idle)
        if dis:
            parts.append("%d 个已停用" % dis)
        summary = "触发器巡检：" + "、".join(parts)

    return {"ok": True, "issues": issues, "summary": summary}


def report_action(what, silent=False, scene="report"):
    """小事先斩后奏汇报（管家张罗）：chat_post 主动说一声做了什么。

    what：一句话说明（「修好了 XX 脚本」「挂了个 8 点的定时」）
    silent=True 静默入库（日报类）；False 高优通知
    """
    what = (what or "").strip()
    if not what:
        return {"ok": False, "error": "空汇报"}
    try:
        from pyext import persona_voice as pv
        text = pv.render(what, scene=scene, style="warm")
    except Exception:
        text = what
    try:
        from pyassist import _bridge
        result = _bridge.get_bridge().chat.post(text, "管家·张罗", silent)
        import json as _json
        try:
            res = _json.loads(result) if isinstance(result, str) else {}
        except Exception:
            res = {}
        if res.get("ok"):
            print("[butler] 张罗汇报成功：%s" % text[:60])
            return {"ok": True, "text": text}
        else:
            print("[butler] chat_post 返回失败：%s | 文本=%s" % (res, text[:40]))
            return {"ok": False, "error": res.get("error") or "post failed"}
    except Exception as e:
        import traceback
        print("[butler] 汇报异常：%s\n%s" % (e, traceback.format_exc()))
        return {"ok": False, "error": str(e)}


def propose_cleanup(issues, now=None):
    """巡检发现异常 → submit_proposal 建议清理/修复（大事请示，不擅自删）。

    issues：check_trigger_health() 的 issues 列表
    返回提交的提案数。
    """
    if not issues:
        return 0
    submitted = 0
    # 只提「从未触发」和「闲置」，停用的不动（用户自己停的）
    for it in issues:
        if it["type"] not in ("never_fired", "idle"):
            continue
        try:
            from pyassist import _bridge
            title = "触发器「%s」%s" % (it["name"], "从未触发" if it["type"] == "never_fired" else "长期闲置")
            detail = it["detail"] + "。要清理吗？或者调整配置让它真正有用。"
            task = "清理触发器 %s（如果确认不需要）" % it["name"]
            _bridge.get_bridge().agent.submitProposal(title, detail, task)
            submitted += 1
        except Exception as e:
            print("[butler] 提案失败（忽略）: %s" % e)
    return submitted


def act(task, scene="act", config=None):
    """低风险自主执行单（N2 主动做事）：ACT_TOOLS 自主区白名单跑 agent 干实事 →
    先斩后奏把结果说一声（办成了/没办成+卡点）。返回 {"ok", "final"}。

    config：LLM 引擎配置（voice_config dict，B3 派发侧由 JobOpsService 对 internal:*
    任务统一注入 assistantConfigJson，裸传/漏传在桥上被覆盖——本函数只消费）。
    headless=True：未入白名单的需确认工具不弹窗直接短路（执行单无人看窗）。
    """
    task = (task or "").strip()
    if not task:
        return {"ok": False, "error": "空执行单"}
    config = config if isinstance(config, dict) else {}
    try:
        from pyext import agent
        # LLM 配置映射与 assistant 同源复用（私有 helper，防双份漂移——映射错=回落失效端点）
        from pyext.assistant import _llm_kwargs
        final = agent.run(
            task, allowed_tools=set(ACT_TOOLS), source="管家·动手",
            headless=True, **_llm_kwargs(config),
        )
    except Exception as e:
        import traceback
        print("[butler] 执行单异常：%s\n%s" % (e, traceback.format_exc()))
        final = "执行出错：%s" % e
    final = (final or "").strip()
    ok = bool(final) and not final.startswith("任务执行出错了") and not final.startswith("执行出错")
    what = "%s：%s" % ("办完了" if ok else "没办成", task[:24])
    report_action("%s（%s）" % (what, final[:80]),
                  silent=not ok, scene=scene or "act")
    return {"ok": ok, "final": final}


# ─── main：internal:butler 通道 ─────────────────────────
# extras 契约：
#   {"action": "health"}           → 巡检 + 有异常才汇报
#   {"action": "report", "what": "…"}  → 直接汇报一句
#   {"action": "health_silent"}    → 巡检 + 异常静默提建议（不弹通知）
#   {"action": "act", "task": "…", "scene": "…"} → 低风险自主执行单（N2，走 B3 的 extras 透传）
def main():
    try:
        from pyassist import _bridge
        extras = _bridge.extras() or {}
    except Exception:
        extras = {}
    action = (extras.get("action") or "health").strip()

    if action in ("health", "health_silent"):
        r = check_trigger_health()
        issues = r.get("issues") or []
        if issues:
            # 有异常：提建议 + 汇报一句（silent 看参数）
            n = propose_cleanup(issues)
            silent = (action == "health_silent")
            report_action(
                "%s。已提 %d 条清理建议到收件箱，等你确认。" % (r["summary"], n),
                silent=silent, scene="report"
            )
        else:
            # 无异常：安静（管家不啰嗦），只记一行日志
            print("[butler] 巡检无异常")
    elif action == "report":
        report_action(
            extras.get("what") or "做了些整理。",
            silent=(extras.get("silent") or "").strip() in ("1", "true"),
            scene=(extras.get("scene") or "report")
        )
    elif action == "act":
        # 执行单：voice_config 由派发侧注入（JSON 串），解析失败按空配置兜底
        cfg = {}
        try:
            cfg = json.loads(extras.get("voice_config") or "") or {}
        except Exception:
            cfg = {}
        act(extras.get("task") or "", scene=(extras.get("scene") or "act"), config=cfg)
    else:
        print("[butler] 未知 action=%s，忽略" % action)

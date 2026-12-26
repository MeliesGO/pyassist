# pyext/memhook.py —— 通知择优入记忆（飞轮 P3「感知→记忆」，docs/飞轮闭环施工方案.md）。
# 调用方向：NotifyListenerService（主进程，高价值通知预筛）→ internal:memhook 通道
#   （runner.run_internal 调起，:py 进程内执行）→ main() → memworthy() 纯规则择优 →
#   memdb.remember(kind="notify")。agent 问答时经 assistant D4 召回通道注入（问取件码能答）。
#
# 设计纪律：
#   - 纯规则零 LLM（通知通道高频，不能烧 token）；memdb 内容一致自去重，防膨胀
#   - 只记事实要素（取件码/金额/日期时间），不记闲聊
#   - 验证码一律不记（敏感 + 短时效，记住反而添乱）
#   - Kotlin 侧 prefilter（NotifyListenerService.highValueScene）只管「要不要叫醒 :py」，
#     本模块 memworthy 才是记忆权威（宁可多看一条拒绝掉，不漏）
import re

# 验证码哨兵：命中即放弃（敏感信息不入记忆）
_OTP_WORDS = ("验证码", "校验码")

# 取件/快递
_PKG_WORDS = ("取件码", "取件", "快递", "驿站", "丰巢", "菜鸟", "派件", "包裹")
_CODE_RE = re.compile(r"\d{1,4}[-—]\d{1,4}[-—]\d{1,4}|\d{4,8}")

# 账单/金额
_BILL_WORDS = ("账单", "还款", "扣款", "支出", "收入", "到账", "工资")
_MONEY_RE = re.compile(r"[¥￥]\s*\d[\d,\.]*|\d[\d,\.]*\s*元")

# 日程/约定
_SCHED_WORDS = ("会议", "日程", "预约", "面试", "开会", "航班", "车次", "值机")
_TIME_ABS_RE = re.compile(r"\d{1,2}[点:：]\d{2}分?|\d{4}[-/年]\d{1,2}[-/月]\d{1,2}日?")
_TIME_REL_RE = re.compile(r"(?:明天|后天|下周?|周[一二三四五六日天])")


def memworthy(title, text):
    """通知择优判定（纯函数，可测）：返回记忆内容串（事实要素），不值得记返回 None。

    内容形态：「取件码 7-3-5021｜菜鸟驿站」/「账单 ¥399.00｜招商银行」/「日程 14:30｜日历」
    ——正文只留事实 + 来源，不复制通知原文（500 字上限内且便于召回）。"""
    title = (title or "").strip()
    text = (text or "").strip()
    combined = title + " " + text
    if not combined.strip():
        return None
    if any(w in combined for w in _OTP_WORDS):
        return None  # 验证码：敏感不记
    src = title[:24] or "通知"
    if any(w in combined for w in _PKG_WORDS):
        m = _CODE_RE.search(text) or _CODE_RE.search(title)
        if m:
            return "取件码 %s｜%s" % (m.group(0), src)
        return "有取件/快递通知｜%s" % src  # 无码也留个头（用户问「快递到哪了」有线索）
    if any(w in combined for w in _BILL_WORDS) and _MONEY_RE.search(combined):
        return "账单 %s｜%s" % (_MONEY_RE.search(combined).group(0), src)
    if any(w in combined for w in _SCHED_WORDS):
        # 事实优先级：绝对时间（14:30/10月1日）> 相对词（明天/周五）
        m = _TIME_ABS_RE.search(combined) or _TIME_REL_RE.search(combined)
        if m:
            return "日程 %s｜%s" % (m.group(0), src)
    return None


def _scorer_fact(title, text):
    """Forge 打分器扩展（微模型工厂 F2）：规则未命中时的高置信兜底——
    模型缺位/低分 → None（回落原行为）；维度/加载异常 → None。阈值 0.65 见 forge.SCORE_THRESHOLD。"""
    try:
        from pyext import routing as _routing
        if _routing.resolve("notify_score")["tier"] == "rule":
            return None   # 路由裁决：打分器关闭（设置页可调）
        from pyext import forge
        r = forge.score("notify_importance", (title + " " + text).strip())
        if r and float(r.get("score") or 0) >= forge.SCORE_THRESHOLD:
            return "重要通知 %s｜%s" % (text.strip()[:30], (title or "通知")[:20])
    except Exception:
        pass
    return None


def hook(title, text, package=""):
    """写入记忆（幂等：内容一致由 memdb 去重）。返回 {"ok", "saved", "fact"}。"""
    fact = memworthy(title, text)
    if not fact:
        fact = _scorer_fact(title, text)   # Forge：模型高置信 → 规则未覆盖的变体也能入记忆
    if not fact:
        print("[memhook] 择优未命中，不记：%.40s" % ((title or "") + " " + (text or "")))
        return {"ok": True, "saved": False}
    try:
        from pyext import memdb
        r = memdb.db().remember(
            "notify", fact,
            meta={"package": (package or "")[:40], "via": "memhook"},
        )
        ok = bool(r.get("ok"))
        print("[memhook] %s：%s" % ("已记" if ok else "写入失败", fact[:40]))
        return {"ok": ok, "saved": ok, "fact": fact}
    except Exception as e:
        print("[memhook] 记忆写入异常（忽略）: %s" % e)
        return {"ok": False, "saved": False, "error": str(e)}


def main():
    """internal:memhook 入口（runner.run_internal 调用）：extras 契约
    {"title": "...", "text": "...", "package": "..."}（NotifyListenerService 注入）。"""
    try:
        from pyassist import _bridge
        extras = _bridge.extras() or {}
    except Exception:
        extras = {}
    hook(extras.get("title") or "", extras.get("text") or "",
         package=extras.get("package") or "")

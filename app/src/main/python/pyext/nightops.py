# pyext/nightops.py —— NightOps 夜循环总线（心智进化三件套共享底座，docs/心智进化三件套施工方案.md §〇）。
# 调用方向：NightOpsWorker（主进程）→ internal:nightops → main() → 在 :py 进程内**串行**派发阶段。
#
# extras 契约（Kotlin 侧组装）：
#   {"action": "main",  "stages": "experiment,skillgrow,mind,dream,world,memcheck"} → 主批（按清单串行）
#   {"action": "forge"}                                          → 训练批（仅 forge 阶段）
#
# 纪律：
#   - 阶段串行 try 降级：一段失败不影响后续（同 memdistill 先例）；
#   - 每阶段留痕 dspace「nightops」空间（stage/ok/sec/note）——AutonomyLedger 可见；
#   - 未就绪模块自动跳过并留痕——总线先行，阶段逐个点亮；
#   - 全程零 LLM 直接调用（各阶段自管自己的模型/引擎选择）。
import json
import time


def _handler(stage):
    """阶段名 → 可调用（懒加载；模块未就绪/未知阶段返回 None）。新增阶段在此登记。"""
    try:
        if stage == "skillgrow":
            from pyext import skillgrow
            return skillgrow.compile_pending
        if stage == "experiment":
            from pyext import lab          # P3 自我实验（未施工，占位点亮）
            return lab.analyze
        if stage == "mind":
            from pyext import mind         # P2 持续心智（规则/LLM 消化日批）
            return mind.daily_batch
        if stage == "dream":
            from pyext import dream        # 睡眠式记忆巩固（过期/合并/冲突/次日提示）
            return dream.consolidate
        if stage == "forge":
            from pyext import forge        # P4 微模型工厂（未施工，占位点亮）
            return forge.train_nightly
        if stage == "world":
            from pyext import world        # E1 世界模型 Entity 层（dspace→实体/状态/提及）
            return world.backfill
        if stage == "memcheck":
            from pyext import memcheck      # P1 记忆完整性巡检（真相源对账 + 抽样召回 + 告警）
            return memcheck.check
    except ImportError:
        return None
    return None


def _trace(stage, ok, sec, note=""):
    """阶段留痕（best-effort）：dspace nightops 空间，AutonomyLedger/反思可查。"""
    try:
        from pyext import dspace
        dspace.append("nightops", {
            "stage": stage,
            "ok": ok if ok is not None else "skip",
            "sec": round(sec, 1),
            "note": str(note)[:120],
        })
    except Exception:
        pass


def run_stages(stages):
    """串行执行阶段清单（纯编排，可测）：返回 [{"stage","ok","sec","note"}]。
    ok 三态：True=成功 / False=失败（异常）/ None=跳过（未就绪或未知）。"""
    results = []
    for st in stages:
        st = str(st).strip()
        if not st:
            continue
        t0 = time.time()
        fn = _handler(st)
        if fn is None:
            results.append({"stage": st, "ok": None, "sec": 0.0, "note": "not ready"})
            _trace(st, None, 0.0, "模块未就绪或未知阶段")
            print("[nightops] %s：模块未就绪，跳过" % st)
            continue
        try:
            fn()
            sec = time.time() - t0
            results.append({"stage": st, "ok": True, "sec": round(sec, 1), "note": ""})
            _trace(st, True, sec)
            print("[nightops] %s：完成（%.1fs）" % (st, sec))
        except Exception as e:
            sec = time.time() - t0
            results.append({"stage": st, "ok": False, "sec": round(sec, 1), "note": str(e)})
            _trace(st, False, sec, e)
            print("[nightops] %s：失败（%.1fs）%s" % (st, sec, e))
    return results


def main():
    """internal:nightops 入口。action=main 按 extras stages 串行主批；action=forge 只跑训练批。"""
    try:
        from pyassist import _bridge
        extras = _bridge.extras() or {}
    except Exception:
        extras = {}
    action = (extras.get("action") or "main").strip()
    if action == "forge":
        stages = ["forge"]
    else:
        stages = [s for s in str(extras.get("stages") or "skillgrow").split(",") if s.strip()]
    results = run_stages(stages)
    ok = sum(1 for r in results if r["ok"] is True)
    skip = sum(1 for r in results if r["ok"] is None)
    fail = sum(1 for r in results if r["ok"] is False)
    print("[nightops] 夜循环收工：成功 %d / 跳过 %d / 失败 %d" % (ok, skip, fail))

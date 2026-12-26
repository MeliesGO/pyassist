# test_skillgrow.py —— 技能自生长（质变候选⑧）契约测试：候选池采集 / 编译验证门 / 安全面。
# 覆盖：harvest 闸门（高危词/无工具/失败工具/去重重演/每日上限）/ compile_one 验证门
# （撞名不覆盖机主技能、模板结构、createSkill 空触发词空 cron 安全面）/ compile_pending
# 状态机（pending→compiled/rejected，瞬态失败保持 pending）/ main 接线 / agent.py 挂钩
# 与 NightOpsScheduler 源码契约（仿 test_headless_agent_config.py，宿主跑不了 Android）。
import json
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
AGENT_PY = os.path.join(ROOT, "app", "src", "main", "python", "pyext", "agent.py")
SCHED_KT = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                        "trigger", "reflect", "NightOpsScheduler.kt")


def _read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


def _create_stub(result=None, exc=None):
    """createSkill 注入桩：记录调用参数（安全面断言用），可注入返回/异常。"""
    calls = []

    def stub(name, desc, trigger, tpl, cron):
        calls.append({"name": name, "desc": desc, "trigger": trigger,
                      "tpl": tpl, "cron": cron})
        if exc:
            raise exc
        return json.dumps(result or {"ok": True, "id": 9, "name": name})
    return stub, calls


class SkillGrowTestBase(unittest.TestCase):
    """HOME 存取对称（discover 污染守卫，见 test_butler.py 同款注释）。"""

    def setUp(self):
        self._old_home = os.environ.get("HOME")
        self.tmp = tempfile.mkdtemp(prefix="skillgrow_")
        os.environ["HOME"] = self.tmp
        for m in list(sys.modules):
            if m.endswith(("skillgrow", "memdb")):
                del sys.modules[m]
        from pyext import skillgrow
        self.sg = skillgrow

    def tearDown(self):
        if self._old_home is not None:
            os.environ["HOME"] = self._old_home


class TestHarvest(SkillGrowTestBase):
    """候选池采集闸门。"""

    def _tools(self, *names, ok=True):
        return [{"tool": n, "ok": ok} for n in names]

    def test_success_saved_with_tools(self):
        r = self.sg.harvest("整理下载目录的 pdf 按日期归档", "已归档 12 个文件",
                            self._tools("list_scripts", "run_script"), 3)
        self.assertTrue(r["saved"])
        pool = self.sg.load_pool()
        self.assertEqual(1, len(pool))
        c = pool[0]
        self.assertEqual("pending", c["status"])
        self.assertEqual(["list_scripts", "run_script"], c["tools"])
        self.assertEqual(1, c["hits"])

    def test_risk_words_not_harvested(self):
        for task in ("帮我把这个文件删除", "转账 500 给张三", "告诉我 wifi 密码"):
            r = self.sg.harvest(task, "好的", self._tools("run_script"), 1)
            self.assertFalse(r["saved"], "高危任务不得进池：%s" % task)

    def test_no_tools_not_harvested(self):
        r = self.sg.harvest("今天天气不错", "是呢", [], 1)
        self.assertFalse(r["saved"], "纯对话成功没有配方可沉淀")
        r = self.sg.harvest("干活", "完成", self._tools("run_script", ok=False), 1)
        self.assertFalse(r["saved"], "含失败工具的成功不算已验证")

    def test_duplicate_task_bumps_hits(self):
        self.sg.harvest("整理错题本并统计正确率", "完成", self._tools("run_script"), 2)
        self.sg.harvest("帮我 整理错题本并统计正确率", "完成", self._tools("run_script"), 2)
        pool = self.sg.load_pool()
        self.assertEqual(1, len(pool), "同任务归一化去重：重演只加 hits 不堆条目")
        self.assertEqual(2, pool[0]["hits"])

    def test_daily_cap(self):
        for i in range(self.sg.DAILY_HARVEST_CAP + 3):
            self.sg.harvest("完全不同的任务编号%d，把数据整理成表格" % i, "完成",
                            self._tools("run_script"), 1)
        pool = self.sg.load_pool()
        self.assertEqual(self.sg.DAILY_HARVEST_CAP, len(pool), "每日采集上限")

    def test_pool_cap_evicts_oldest(self):
        self.sg.harvest("最老的一条任务，把清单排好序", "完成", self._tools("run_script"), 1)
        with mock.patch.object(self.sg, "_harvested_today", return_value=0):  # 绕过日闸直达池上限
            for i in range(self.sg.POOL_CAP):  # 50 存量 + 50 新增 → 裁到 50，最旧出池
                self.sg.harvest("批量任务%03d，把报表数据整理归档" % i, "完成",
                                self._tools("run_script"), 1)
        pool = self.sg.load_pool()
        self.assertEqual(self.sg.POOL_CAP, len(pool))
        self.assertNotIn("最老的一条任务，把清单排好序", [c["task"] for c in pool],
                         "池满挤掉最旧（毫秒 id 可能撞号，按任务内容断言）")


class TestCompileOne(SkillGrowTestBase):
    """编译验证门 + 安全面。"""

    def _cand(self, task="把下载目录的 pdf 按日期归档", tools=None, **kw):
        c = {"id": "sg_1", "ts": 1800000000, "task": task,
             "task_key": self.sg.norm_task(task),
             "final": "已归档 12 个文件", "tools": tools or ["list_scripts", "run_script"],
             "rounds": 3, "source": "", "hits": 1, "status": "pending",
             "skill": "", "reason": ""}
        c.update(kw)
        return c

    def test_compiles_with_empty_trigger_and_cron(self):
        stub, calls = _create_stub()
        r = self.sg.compile_one(self._cand(), skills=[], create_skill=stub)
        self.assertTrue(r["ok"])
        self.assertTrue(r["skill"].startswith(self.sg.NAME_PREFIX))
        self.assertEqual("", calls[0]["trigger"], "安全面：编译产物不得带触发词")
        self.assertEqual("", calls[0]["cron"], "安全面：编译产物不得带定时（自繁殖闸）")
        self.assertTrue(calls[0]["desc"].startswith(self.sg.MARKER), "描述必须带通道标记（撞名判定依据）")

    def test_template_contains_recipe_and_disclaimer(self):
        stub, calls = _create_stub()
        r = self.sg.compile_one(self._cand(), skills=[], create_skill=stub)
        tpl = calls[0]["tpl"]
        self.assertIn("把下载目录的 pdf", tpl)
        self.assertIn("建议步骤", tpl)
        self.assertIn("run_script", tpl)
        self.assertIn("不要硬套", tpl, "必须声明可参考不可盲从")
        self.assertIn("已归档 12 个文件", tpl, "上次结果摘要入模板")

    def test_owner_skill_name_not_overwritten(self):
        stub, calls = _create_stub()
        name = self.sg.NAME_PREFIX + self.sg.norm_task("把下载目录的 pdf 按日期归档")[:10]
        mine = [{"name": name, "description": "我亲手建的技能"}]
        r = self.sg.compile_one(self._cand(), skills=mine, create_skill=stub)
        self.assertFalse(r["ok"])
        self.assertIn("占用", r["reason"])
        self.assertEqual(0, len(calls), "撞机主技能不得调用 createSkill")

    def test_own_marker_allows_refresh(self):
        stub, calls = _create_stub()
        name = self.sg.NAME_PREFIX + self.sg.norm_task("把下载目录的 pdf 按日期归档")[:10]
        own = [{"name": name, "description": self.sg.MARKER + " · 09-01 成功任务沉淀"}]
        r = self.sg.compile_one(self._cand(), skills=own, create_skill=stub)
        self.assertTrue(r["ok"], "本通道旧产物同名 = 刷新更新")

    def test_risk_word_rejected(self):
        stub, calls = _create_stub()
        r = self.sg.compile_one(self._cand(task="把没用的文件删除"), skills=[], create_skill=stub)
        self.assertFalse(r["ok"])
        self.assertIn("高危", r["reason"])

    def test_bridge_error_stays_transient(self):
        stub, _ = _create_stub(exc=RuntimeError("桥超时"))
        r = self.sg.compile_one(self._cand(), skills=[], create_skill=stub)
        self.assertFalse(r["ok"])
        self.assertIn("入库异常", r["reason"], "桥异常=瞬态失败（compile_pending 应保持 pending 重试）")


class TestCompilePending(SkillGrowTestBase):
    """夜循环状态机。"""

    def _make(self, task, status="pending", tools=None):
        return {"id": "sg_%d" % (abs(hash(task)) % 10**9), "ts": 1800000000, "task": task,
                "task_key": self.sg.norm_task(task), "final": "完成", "rounds": 2,
                "tools": tools if tools is not None else ["run_script"],
                "source": "", "hits": 1, "status": status, "skill": "", "reason": ""}

    def test_state_machine(self):
        good = self._make("整理相册重复照片并出报告")
        risky = self._make("把过期文件全部删除")
        bad = self._make("没有工具的纯任务", tools=[])
        pool = [good, risky, bad, self._make("已编译过的任务", status="compiled")]
        self.sg._save_pool(pool)
        def _fake_compile(c, **kw):
            if c.get("task") == "整理相册重复照片并出报告":
                return {"ok": True, "skill": "自动·x"}
            if c.get("task") == "把过期文件全部删除":
                return {"ok": False, "reason": "高危意图词，不编译"}
            return {"ok": False, "reason": "缺任务或工具序列"}
        with mock.patch.object(self.sg, "compile_one", side_effect=_fake_compile):
            out = self.sg.compile_pending()
        pool2 = self.sg.load_pool()
        by_task = {c["task"]: c for c in pool2}
        self.assertEqual("compiled", by_task["整理相册重复照片并出报告"]["status"])
        self.assertEqual("rejected", by_task["把过期文件全部删除"]["status"], "结构性拒绝不再重试")
        self.assertEqual("pending", by_task["没有工具的纯任务"]["status"], "缺工具序列保持 pending")
        self.assertEqual(1, out["compiled"])

    def test_transient_failure_stays_pending(self):
        c = self._make("需要桥的任务，把数据表整理好")
        self.sg._save_pool([c])
        with mock.patch.object(self.sg, "_load_skills_safe", return_value=[]), \
             mock.patch("pyassist._bridge") as br:
            br.get_bridge.return_value.agent.createSkill.side_effect = RuntimeError("超时")
            out = self.sg.compile_pending()
        self.assertEqual(0, out["compiled"])
        self.assertEqual("pending", self.sg.load_pool()[0]["status"], "瞬态失败次日重试")


class TestStatsAndMain(SkillGrowTestBase):

    def test_stats_counts(self):
        self.sg._save_pool([
            {"id": "a", "status": "pending"}, {"id": "b", "status": "compiled"},
            {"id": "c", "status": "bogus"}])
        s = self.sg.stats()
        self.assertEqual({"pending": 2, "compiled": 1, "rejected": 0, "total": 3}, s)

    def test_main_compile_runs(self):
        with mock.patch.object(self.sg, "compile_pending", return_value={"compiled": 1}) as cp, \
             mock.patch("pyassist._bridge") as br:
            br.extras.return_value = {}
            self.sg.main()
        cp.assert_called_once()

    def test_main_stats(self):
        import io
        from contextlib import redirect_stdout
        buf = io.StringIO()
        with mock.patch("pyassist._bridge") as br, redirect_stdout(buf):
            br.extras.return_value = {"action": "stats"}
            self.sg.main()
        self.assertIn("统计", buf.getvalue())


class TestSourceContract(unittest.TestCase):
    """源码契约（Kotlin/挂钩宿主跑不了）：漂移即红。"""

    def test_agent_harvest_hook_gated(self):
        src = _read(AGENT_PY)
        self.assertIn("skillgrow.harvest", src, "agent.py 成功收尾点缺技能候选采集钩子")
        self.assertIn("not _forced_skill and not active_skill", src,
                      "钩子必须排除技能模板/内部通道运行（防重复沉淀）")
        self.assertIn("completed and tools_used", src, "钩子必须只收完成态且真用了工具的任务")

    def test_scheduler_fires_channel(self):
        src = _read(SCHED_KT)
        self.assertIn('"internal:nightops"', src, "夜循环总线必须走 internal:nightops 通道")
        self.assertIn('"skillgrow"', src, "主批阶段必须含技能编译")
        self.assertIn("setRequiresCharging", src, "训练批必须带充电约束（WorkManager）")
        # 编译零 LLM：不要求 voice_config（与 MemDistillWorker 不同，缺省即正确）
        self.assertIn("KEY_TRIGGER", src, "extras 必须带 trigger（无头判定）")

    def test_module_registered(self):
        sys.path.insert(0, os.path.join(ROOT, "app", "src", "main", "python"))
        os.environ.setdefault("HOME", tempfile.mkdtemp(prefix="skillgrow-manifest-"))
        from pyext import apiinfo
        host = {f[:-3] for f in os.listdir(os.path.dirname(apiinfo.__file__))
                if f.endswith(".py") and not f.startswith("_")}
        missing = host - set(apiinfo.PYEXT_MODULES)
        self.assertEqual(set(), missing, "PYEXT_MODULES 与目录漂移（skillgrow 未登记？）：%s" % missing)


if __name__ == "__main__":
    unittest.main()

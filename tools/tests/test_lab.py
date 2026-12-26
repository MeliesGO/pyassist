# test_lab.py —— 自我实验运行时（心智三件套 §二）契约测试。
# 覆盖：安全模型（注册表白名单/数值域钳位/危险面结构性不可实验）/ 生命周期
# （proposed→running→analyzed→adopted/rejected、同参数单实验、自动延期一次）/
# 信号聚合与优胜判定 / adopt 持久覆盖 + setattr 立即生效 + 回滚恢复默认 /
# agent.py 覆盖重放钩子契约。
import json
import os
import sys
import tempfile
import time
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
AGENT_PY = os.path.join(ROOT, "app", "src", "main", "python", "pyext", "agent.py")

NOW = 1_800_000_000.0
DAY = 86400


def _read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


class LabTestBase(unittest.TestCase):
    """HOME 存取对称（discover 污染守卫）。"""

    def setUp(self):
        self._old_home = os.environ.get("HOME")
        self.tmp = tempfile.mkdtemp(prefix="lab_")
        os.environ["HOME"] = self.tmp
        for m in list(sys.modules):
            if m.endswith(("lab", "store", "agent", "proactive")):
                del sys.modules[m]
        from pyext import lab
        self.lab = lab
        # 干净的 agent 全局（防其他测试副作用）
        import pyext.agent as _agent
        _agent._RECALL_INJECT_STRONG = self.lab.PARAMS["recall_strong"]["default"]
        _agent._RECALL_INJECT_MIN = self.lab.PARAMS["recall_min"]["default"]

    def tearDown(self):
        if self._old_home is not None:
            os.environ["HOME"] = self._old_home

    def _proposed(self, param="recall_min"):
        return self.lab.create(param, 0.30, 0.40, duration_days=1, min_samples=5)


class TestSafetyModel(LabTestBase):
    """安全面：注册表 = 白名单；危险面结构性不可实验。"""

    def test_registry_is_whitelist(self):
        # 危险面确认不在注册表（结构性排除，不是运行时拦截）
        for dangerous in ("confirm", "whitelist", "allowed_tools", "gate", "danger"):
            self.assertNotIn(dangerous, json.dumps({k: {kk: str(vv) for kk, vv in v.items()} for k, v in self.lab.PARAMS.items()}),
                             "危险面不得进入可实验注册表：%s" % dangerous)
        self.assertEqual({"recall_strong", "recall_min", "proactive_quota"}, set(self.lab.PARAMS))

    def test_create_rejects_unregistered_param(self):
        r = self.lab.create("confirm_levels", 1, 2)
        self.assertFalse(r["ok"])
        self.assertIn("注册表", r["error"])

    def test_value_clamped_by_range(self):
        r = self.lab.adopt_value("recall_min", 0.99)   # 越界
        self.assertFalse(r["ok"])
        r = self.lab.adopt_value("recall_min", "abc")
        self.assertFalse(r["ok"])
        r = self.lab.adopt_value("proactive_quota", 99)
        self.assertFalse(r["ok"])

    def test_adopt_value_rejects_unregistered(self):
        r = self.lab.adopt_value("danger_flag", True)
        self.assertFalse(r["ok"])


class TestLifecycle(LabTestBase):

    def test_create_and_activate(self):
        r = self._proposed()
        self.assertTrue(r["ok"])
        exp_id = r["experiment"]["id"]
        a = self.lab.activate(exp_id, now=NOW)
        self.assertTrue(a["ok"])
        self.assertEqual("running", a["experiment"]["status"])
        # 同参数第二个实验不得激活
        r2 = self.lab.create("recall_min", 0.30, 0.35)
        self.assertFalse(self.lab.activate(r2["experiment"]["id"], now=NOW)["ok"],
                         "同参数同时只允许一个 running")

    def test_activate_requires_proposed(self):
        r = self._proposed()
        eid = r["experiment"]["id"]
        self.lab.reject(eid)
        self.assertFalse(self.lab.activate(eid, now=NOW)["ok"], "rejected 不得激活")

    def test_analyze_extends_once_when_undersampled(self):
        r = self._proposed()
        eid = r["experiment"]["id"]
        self.lab.activate(eid, now=NOW)
        self.lab.record_signal(eid, "a", True)      # 样本远不足
        out = self.lab.analyze(now=NOW + 2 * DAY)
        self.assertIn(eid, out["extended"], "样本不足自动延期一次")
        exps = {e["id"]: e for e in self.lab.list_exps()}
        self.assertEqual("running", exps[eid]["status"])
        self.assertTrue(exps[eid]["extended"])
        out2 = self.lab.analyze(now=NOW + 4 * DAY)   # 二次到期：不再延期，强制判定
        self.assertIn(eid, out2["analyzed"], "extended=True 后到期必须判定")

    def test_analyze_picks_winner_by_edge(self):
        r = self.lab.create("recall_min", 0.30, 0.40, duration_days=1, min_samples=5)
        eid = r["experiment"]["id"]
        self.lab.activate(eid, now=NOW)
        for _ in range(8):
            self.lab.record_signal(eid, "a", True)   # a 臂全好
            self.lab.record_signal(eid, "b", False)  # b 臂全差
        out = self.lab.analyze(now=NOW + 2 * DAY)
        self.assertIn(eid, out["analyzed"])
        exps = {e["id"]: e for e in self.lab.list_exps()}
        self.assertEqual("a", exps[eid]["result"]["winner"], "率差 ≥0.05 判优胜")

    def test_analyze_no_edge_no_winner(self):
        r = self.lab.create("recall_min", 0.30, 0.40, duration_days=1, min_samples=5)
        eid = r["experiment"]["id"]
        self.lab.activate(eid, now=NOW)
        for _ in range(6):
            self.lab.record_signal(eid, "a", True)
            self.lab.record_signal(eid, "b", True)
        self.lab.analyze(now=NOW + 2 * DAY)
        exps = {e["id"]: e for e in self.lab.list_exps()}
        self.assertIsNone(exps[eid]["result"]["winner"], "无显著差异不得建议采纳")


class TestAdopt(LabTestBase):
    """采纳 = store 持久覆盖 + setattr 立即生效；回滚恢复默认。"""

    def _analyzed(self, param="recall_min", arms=(0.30, 0.40)):
        r = self.lab.create(param, *arms, duration_days=1, min_samples=5)
        eid = r["experiment"]["id"]
        self.lab.activate(eid, now=NOW)
        for _ in range(6):
            self.lab.record_signal(eid, "b", True)
            self.lab.record_signal(eid, "a", False)
        self.lab.analyze(now=NOW + 2 * DAY)
        return eid

    def test_adopt_applies_and_persists(self):
        eid = self._analyzed()
        r = self.lab.adopt(eid, "b")
        self.assertTrue(r["ok"])
        import pyext.agent as _agent
        self.assertEqual(0.40, _agent._RECALL_INJECT_MIN, "setattr 立即生效")
        from pyext import store
        self.assertEqual(0.40, (store.get(self.lab.OVERRIDES_KEY) or {})["recall_min"],
                         "store 持久覆盖（进程重启可重放）")

    def test_adopt_default_value_removes_override(self):
        eid = self._analyzed(arms=(0.40, 0.30))   # 获胜臂 b 恰为默认值
        self.lab.adopt(eid, "b")
        from pyext import store
        self.assertNotIn("recall_min", store.get(self.lab.OVERRIDES_KEY) or {},
                         "采纳=默认值 → 摘除覆盖（不留无意义键）")

    def test_reset_param_restores_default(self):
        self.lab.adopt_value("recall_min", 0.40)
        self.lab.reset_param("recall_min")
        import pyext.agent as _agent
        self.assertEqual(0.30, _agent._RECALL_INJECT_MIN)

    def test_adopt_requires_analyzed(self):
        r = self._proposed()
        eid = r["experiment"]["id"]
        self.lab.activate(eid, now=NOW)
        self.assertFalse(self.lab.adopt(eid, "b")["ok"], "running 态不得跳过判定直接采纳")


class TestOverrideReplay(LabTestBase):
    """进程重启重放：apply_overrides 从 store 恢复覆盖（agent.py 尾部钩子契约）。"""

    def test_apply_replays_from_store(self):
        import pyext.agent as _agent
        self.assertEqual(0.45, _agent._RECALL_INJECT_STRONG)
        self.lab.adopt_value("recall_strong", 0.50)
        # 模拟进程重启：全局被打回默认后重放
        _agent._RECALL_INJECT_STRONG = 0.45
        applied = self.lab.apply_overrides()
        self.assertEqual(0.50, _agent._RECALL_INJECT_STRONG)
        self.assertIn("recall_strong", applied)

    def test_corrupt_override_skipped(self):
        from pyext import store
        store.set(self.lab.OVERRIDES_KEY, {"recall_min": "not-a-number", "bogus": 1})
        applied = self.lab.apply_overrides()
        self.assertEqual({}, applied, "非法覆盖跳过不炸")


class TestMainAndContract(LabTestBase):

    def test_main_analyze(self):
        with mock.patch.object(self.lab, "analyze", return_value={"ok": True}) as az, \
             mock.patch("pyassist._bridge") as br:
            br.extras.return_value = {}
            self.lab.main()
        az.assert_called_once()

    def test_nightops_experiment_stage_wired(self):
        from pyext import nightops
        self.assertIsNotNone(nightops._handler("experiment"), "experiment 阶段应指向 lab.analyze")

    def test_agent_replay_hook_present(self):
        src = _read(AGENT_PY)
        self.assertIn("lab_overrides", src) or None
        self.assertIn("apply_overrides()", src, "agent.py 尾部必须有覆盖重放钩子（进程重启持久化）")
        self.assertIn("_lab_overrides.apply_overrides()", src)


if __name__ == "__main__":
    unittest.main()


class TestArms(LabTestBase):
    """L2/L3 臂分配与行为钩子。"""

    def test_arm_for_deterministic_by_block(self):
        r = self.lab.create("recall_min", 0.30, 0.40)
        e = r["experiment"]["id"] and self.lab.activate(r["experiment"]["id"], now=NOW) and \
            [x for x in self.lab.list_exps() if x["id"] == r["experiment"]["id"]][0]
        t1 = NOW + 60
        t2 = NOW + 60 + 1800  # 下一个 30 分钟块
        a1 = self.lab.arm_for(e, now=t1)
        self.assertEqual(a1, self.lab.arm_for(e, now=t1 + 60), "同块内臂稳定")
        self.assertNotEqual(a1, self.lab.arm_for(e, now=t2), "跨块轮换（class1 run 级）")

    def test_arm_for_class2_day_parity(self):
        r = self.lab.create("proactive_quota", 5, 8)
        eid = r["experiment"]["id"]
        self.lab.activate(eid, now=NOW)
        e = [x for x in self.lab.list_exps() if x["id"] == eid][0]
        self.assertEqual(self.lab.arm_for(e, now=NOW), self.lab.arm_for(e, now=NOW + 3600),
                         "class2 同日同臂")

    def test_agent_recall_thresholds_reads_arm(self):
        # agent._recall_thresholds：无实验 → 默认；有 running → 臂值
        import pyext.agent as _agent
        s, m = _agent._recall_thresholds()
        self.assertEqual((0.45, 0.30), (s, m))
        r = self.lab.create("recall_min", 0.30, 0.35)
        eid = r["experiment"]["id"]
        self.lab.activate(eid, now=NOW)
        e = [x for x in self.lab.list_exps() if x["id"] == eid][0]
        arm = self.lab.arm_for(e, now=time.time())
        s2, m2 = _agent._recall_thresholds()
        self.assertEqual(e["arms"][arm], m2, "running 实验臂值覆盖注入阈值")

    def test_proactive_quota_reads_arm(self):
        from pyext import proactive
        r = self.lab.create("proactive_quota", 3, 8)
        eid = r["experiment"]["id"]
        self.lab.activate(eid, now=NOW)
        e = [x for x in self.lab.list_exps() if x["id"] == eid][0]
        arm = self.lab.arm_for(e, now=NOW)   # 臂分配与 quota_left 用同一时间基准
        self.assertEqual(e["arms"][arm], proactive.quota_left(now=NOW),
                         "quota_left 必须读实验臂值（空spoken=臂值本身）")

    def test_source_contracts(self):
        agent_src = _read(AGENT_PY)
        self.assertIn("_recall_thresholds()", agent_src, "召回注入点必须走三级阈值解析")
        self.assertIn('lab as _lab_sig', agent_src, "完成率信号钩子缺失")
        pro_src = _read(os.path.join(ROOT, "app", "src", "main", "python", "pyext", "proactive.py"))
        self.assertIn('running_for("proactive_quota")', pro_src, "quota_left 必须解析实验臂值")

# test_nightops.py —— NightOps 夜循环总线契约测试。
# 覆盖：阶段串行派发（顺序/失败隔离/未就绪跳过留痕）/ forge 单阶段契约 /
# dspace nightops 留痕 / main() extras 接线 / Kotlin 调度器源码契约
# （双 Worker/充电约束/阶段 prefs 单点）。
import io
import json
import os
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
SCHED_KT = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                        "trigger", "reflect", "NightOpsScheduler.kt")


def _read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


class NightOpsTestBase(unittest.TestCase):
    """HOME 存取对称（discover 污染守卫，同 test_butler.py 注释）。"""

    def setUp(self):
        self._old_home = os.environ.get("HOME")
        self.tmp = tempfile.mkdtemp(prefix="nightops_")
        os.environ["HOME"] = self.tmp
        for m in list(sys.modules):
            if m.endswith(("nightops", "skillgrow", "dspace")):
                del sys.modules[m]
        from pyext import nightops
        self.no = nightops

    def tearDown(self):
        if self._old_home is not None:
            os.environ["HOME"] = self._old_home


class TestRunStages(NightOpsTestBase):
    """阶段串行派发。"""

    def test_serial_order_and_success(self):
        calls = []
        fake_stage = lambda: calls.append("ran")  # noqa: E731
        with mock.patch.object(self.no, "_handler", side_effect=lambda s: fake_stage if s == "a" else None):
            results = self.no.run_stages(["a", "b"])
        self.assertEqual("ran", calls[0])
        self.assertEqual({"stage": "a", "ok": True, "note": ""}, {k: v for k, v in results[0].items() if k != "sec"})
        self.assertEqual(None, results[1]["ok"], "未知阶段跳过不炸")
        self.assertEqual("not ready", results[1]["note"])

    def test_failure_isolated(self):
        def boom():
            raise RuntimeError("阶段炸了")
        with mock.patch.object(self.no, "_handler", side_effect=lambda s: boom if s == "bad" else (lambda: None)):
            results = self.no.run_stages(["bad", "good"])
        self.assertFalse(results[0]["ok"])
        self.assertIn("阶段炸了", results[0]["note"])
        self.assertTrue(results[1]["ok"], "一段失败不得影响后续")

    def test_all_stages_lit(self):
        # 五阶段全部点亮（含 dream 睡眠巩固）：未知阶段仍应优雅跳过（派发器前向兼容契约）
        results = self.no.run_stages(["skillgrow", "experiment", "mind", "dream", "forge", "未知阶段"])
        self.assertTrue(all(r["ok"] for r in results[:5]), "五阶段应全部点亮成功")
        self.assertIsNone(results[5]["ok"], "未知阶段跳过不炸")

    def test_skillgrow_stage_dispatches_real(self):
        # skillgrow 已就绪：空池编译零成本跑通
        results = self.no.run_stages(["skillgrow"])
        self.assertTrue(results[0]["ok"])

    def test_traces_written(self):
        with mock.patch.object(self.no, "_handler", return_value=lambda: None):
            self.no.run_stages(["a"])
        from pyext import dspace
        rows = dspace.query("nightops", limit=5)
        self.assertTrue(any(r.get("stage") == "a" for r in rows),
                        "阶段留痕必须落 dspace（query 返回 {ts, **data} 扁平形状）")


class TestMain(NightOpsTestBase):

    def _main(self, extras):
        buf = io.StringIO()
        with mock.patch("pyassist._bridge") as br, redirect_stdout(buf):
            br.extras.return_value = extras
            self.no.main()
        return buf.getvalue()

    def test_main_stages_from_extras(self):
        with mock.patch.object(self.no, "run_stages", return_value=[]) as rs:
            self._main({"action": "main", "stages": "experiment,skillgrow"})
        rs.assert_called_once_with(["experiment", "skillgrow"])

    def test_main_forge_single_stage(self):
        with mock.patch.object(self.no, "run_stages", return_value=[]) as rs:
            self._main({"action": "forge"})
        rs.assert_called_once_with(["forge"])

    def test_main_default_skillgrow(self):
        with mock.patch.object(self.no, "run_stages", return_value=[]) as rs:
            self._main({})
        rs.assert_called_once_with(["skillgrow"])

    def test_main_summary_printed(self):
        with mock.patch.object(self.no, "run_stages",
                               return_value=[{"stage": "a", "ok": True, "sec": 1.0, "note": ""},
                                             {"stage": "b", "ok": None, "sec": 0.0, "note": "not ready"}]):
            out = self._main({"action": "main", "stages": "a,b"})
        self.assertIn("成功 1 / 跳过 1 / 失败 0", out)


class TestSchedulerContract(unittest.TestCase):
    """Kotlin 调度器源码契约（宿主跑不了 Android）。"""

    def test_two_workers_and_channel(self):
        src = _read(SCHED_KT)
        self.assertIn('"internal:nightops"', src, "总线必须走 internal:nightops")
        self.assertIn('class NightOpsWorker', src)
        self.assertIn('class ForgeWorker', src, "训练批必须独立 Worker（充电约束作用域）")

    def test_forge_charging_constraint(self):
        src = _read(SCHED_KT)
        self.assertIn("setRequiresCharging(true)", src, "训练批必须充电约束（功耗双闸之一）")

    def test_stage_prefs_and_order(self):
        src = _read(SCHED_KT)
        for stage in ("experiment", "skillgrow", "mind", "dream"):
            self.assertIn('"%s"' % stage, src, "主批缺阶段 %s" % stage)
        self.assertIn("MAIN_STAGES", src, "阶段顺序必须单一来源（extras 契约）")
        self.assertIn("KEY_STAGE", src, "每阶段独立 prefs 开关")

    def test_python_stages_mirror_kotlin(self):
        # 双端同构：Kotlin MAIN_STAGES 与 python 侧已登记阶段名一致（skillgrow 为已就绪锚点）
        kt = _read(SCHED_KT)
        py = _read(os.path.join(ROOT, "app", "src", "main", "python", "pyext", "nightops.py"))
        for stage in ("experiment", "skillgrow", "mind", "dream"):
            self.assertIn('"%s"' % stage, kt)
            self.assertIn('"%s"' % stage, py, "python 派发器缺阶段 %s" % stage)
        self.assertIn('"forge"', py, "python 侧必须登记 forge 训练批阶段")


if __name__ == "__main__":
    unittest.main()

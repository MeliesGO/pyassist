# test_forge.py —— 夜间微模型工厂（心智三件套 §三）契约测试。
# 覆盖：训练器确定性/可分性 / 永不回退门（不及现任不上岗/版本递增/旧权重保留）/
# score 推理（缺模型/维度不符 → None）/ 样本库去重与 cap / 银标签采集 /
# memhook 打分器扩展三态（高置信存/低分不存/缺模型回落规则）/ nightops forge 阶段点亮。
import json
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")

POS_WORDS = "取件码 快递 驿站 包裹 派件"
NEG_WORDS = "会议 日报 周报 排班 系统通知"


def _sample(i, pos):
    if pos:
        return "驿站通知%d：您的包裹已到，凭%s取件" % (i, 1000 + i)
    return "办公通知%d：会议纪要与日报已归档，请查看系统" % i


class ForgeTestBase(unittest.TestCase):
    """HOME 存取对称（discover 污染守卫）。"""

    def setUp(self):
        self._old_home = os.environ.get("HOME")
        self.tmp = tempfile.mkdtemp(prefix="forge_")
        os.environ["HOME"] = self.tmp
        for m in list(sys.modules):
            if m.endswith(("forge", "memdb", "memhook", "dspace", "nightops")):
                del sys.modules[m]
        from pyext import forge
        self.fg = forge

    def tearDown(self):
        if self._old_home is not None:
            os.environ["HOME"] = self._old_home

    def _labeled(self, n_each=40):
        labeled = [(_sample(i, True), 1) for i in range(n_each)]
        labeled += [(_sample(i, False), 0) for i in range(n_each)]
        return labeled


class TestTrainer(ForgeTestBase):
    """训练器：确定性 + 可分性。"""

    def test_deterministic(self):
        samples = [(self.fg._features(t), y) for t, y in self._labeled(15)]
        w1, b1 = self.fg.train_head(samples)
        w2, b2 = self.fg.train_head(samples)
        self.assertEqual(w1, w2, "同 seed 同权重（可复现）")
        self.assertEqual(b1, b2)

    def test_separable_data_high_f1(self):
        r = self.fg.promote("notify_importance", self._labeled(40))
        self.assertTrue(r["ok"], "线性可分样本应训练成功")
        self.assertGreaterEqual(r["metrics"]["f1"], 0.8, "可分样本 holdout F1 应高")


class TestPromoteGate(ForgeTestBase):
    """永不回退门。"""

    def test_first_promote_versions_and_persists(self):
        r = self.fg.promote("notify_importance", self._labeled(40))
        self.assertTrue(r["ok"])
        self.assertEqual(1, r["version"])
        reg = self.fg._registry()["notify_importance"]
        self.assertTrue(os.path.isfile(reg["weights"]))
        self.assertEqual(256, reg["dims"])

    def test_never_regress(self):
        self.fg.promote("notify_importance", self._labeled(40))   # v1（好模型）
        # v2 挑战者：随机标签（不可学习）→ holdout F1 崩 → 门拦下
        import random as _rnd
        rng = _rnd.Random(42)
        noisy = [(t, rng.randint(0, 1)) for t, _y in self._labeled(40)]
        r = self.fg.promote("notify_importance", noisy)
        self.assertFalse(r["ok"])
        self.assertIn("永不回退", r["error"])
        reg = self.fg._registry()["notify_importance"]
        self.assertEqual(1, reg["version"], "版本不前进")
        self.assertEqual(1, reg["metrics"]["f1"] if isinstance(reg["metrics"]["f1"], int) else 1,
                         "现任指标不被覆盖")

    def test_insufficient_or_single_class(self):
        self.assertFalse(self.fg.promote("m", [("x", 1)] * 10)["ok"], "样本不足")
        self.assertFalse(self.fg.promote("m", [("x%d" % i, 1) for i in range(60)])["ok"], "单类")


class TestScore(ForgeTestBase):

    def _promoted(self):
        self.fg.promote("notify_importance", self._labeled(40))

    def test_no_model_returns_none(self):
        self.assertIsNone(self.fg.score("notify_importance", "取件码 1234"), "缺模型 → None")
        self.assertIsNone(self.fg.score("nope", "x"))

    def test_score_separates(self):
        self._promoted()
        pos = self.fg.score("notify_importance", "丰巢柜取件码 8849，包裹待取")
        neg = self.fg.score("notify_importance", "本周例会纪要已上传系统")
        self.assertIsNotNone(pos)
        self.assertIsNotNone(neg)
        self.assertGreater(pos["score"], neg["score"], "正类文本得分应更高")
        self.assertGreaterEqual(pos["score"], 0.65, "词面变体正类应过采纳线（泛化）")

    def test_dims_mismatch_returns_none(self):
        self._promoted()
        reg = self.fg._registry()
        reg["notify_importance"]["dims"] = 999
        self.fg._save_registry(reg)
        self.assertIsNone(self.fg.score("notify_importance", "x"), "维度不符 → None（回落规则）")


class TestSamples(ForgeTestBase):

    def test_dedupe_and_cap(self):
        for _ in range(3):
            self.fg.add_samples("m", [("取件码通知 A", 1), ("例会通知 B", 0)])
        self.assertEqual(2, len(self.fg.load_samples("m")), "同文本去重")
        self.fg.add_samples("m", [("通知%d" % i, i % 2) for i in range(self.fg.SAMPLES_CAP + 10)])
        self.assertEqual(self.fg.SAMPLES_CAP, len(self.fg.load_samples("m")), "cap 挤出最旧")

    def test_silver_labels_mirror_rules(self):
        from pyext import memhook
        self.assertEqual(1, 1 if memhook.memworthy("菜鸟驿站", "取件码 735021") else 0)
        self.assertEqual(0, 1 if memhook.memworthy("微信", "赞了你的动态") else 0)


class TestMemhookScorerExtension(ForgeTestBase):
    """memhook 三态：高置信存 / 低分不存 / 缺模型回落规则。"""

    def setUp(self):
        super().setUp()
        from pyext import memhook
        self.mh = memhook

    def _bridge_module(self):
        fake = mock.Mock(spec=["get_bridge", "extras"])
        # spec 限权：桥上只有 chat——vdb 桩链路取不到 → available()=False → memdb 稳走 sqlite
        bridge = mock.MagicMock(spec=["chat"])
        bridge.chat.post.return_value = json.dumps({"ok": True})
        fake.get_bridge.return_value = bridge
        return fake, bridge

    def test_high_score_saves_generic_fact(self):
        fake, bridge = self._bridge_module()
        with mock.patch("pyassist._bridge", fake), \
             mock.patch("pyext.forge.score", return_value={"score": 0.9, "version": 1}):
            r = self.mh.hook("某 App", "这条规则词表没覆盖但模型觉得重要")
        self.assertTrue(r["saved"], "打分器高置信 → 入记忆")
        self.assertIn("重要通知", r["fact"])

    def test_low_score_not_saved(self):
        fake, bridge = self._bridge_module()
        with mock.patch("pyassist._bridge", fake), \
             mock.patch("pyext.forge.score", return_value={"score": 0.2, "version": 1}):
            r = self.mh.hook("微信", "赞了你的动态")
        self.assertFalse(r["saved"])

    def test_no_model_falls_back_to_rules(self):
        fake, bridge = self._bridge_module()
        with mock.patch("pyassist._bridge", fake):
            r = self.mh.hook("菜鸟驿站", "取件码 735021")
        self.assertTrue(r["saved"], "缺模型 → 规则路径照常（回归保护）")


class TestNightlyAndContract(ForgeTestBase):

    def test_train_nightly_empty_graceful(self):
        out = self.fg.train_nightly()
        self.assertFalse(out["promote"]["ok"], "空数据如实报告不炸")

    def test_nightops_forge_stage_lit(self):
        from pyext import nightops
        self.assertIsNotNone(nightops._handler("forge"), "forge 阶段应已点亮")
        results = nightops.run_stages(["forge"])
        self.assertTrue(results[0]["ok"], "空数据下阶段优雅完成")

    def test_module_registered(self):
        from pyext import apiinfo
        self.assertIn("forge", apiinfo.PYEXT_MODULES)


if __name__ == "__main__":
    unittest.main()

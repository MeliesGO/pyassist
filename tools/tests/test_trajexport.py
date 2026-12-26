# test_trajexport.py —— pyext/trajexport.py（轨迹导出 P0）宿主用例：
# 桥 plumbing（参数钳制透传/错误归一/坏 JSON 兜底）+ 参数校验不触桥。
import json
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyassist import _bridge  # noqa: E402
from pyext import trajexport  # noqa: E402


class _Bridge:
    def __init__(self, agent):
        self.agent = agent


class TestTrajExport(unittest.TestCase):
    def setUp(self):
        self.agent = mock.Mock()
        self.agent.exportTrajectories.return_value = json.dumps(
            {"ok": True, "path": "/ws/distill/trajectories_20260923.jsonl", "count": 12,
             "days": 30, "limit": 500, "steps_runs": 10})
        _bridge.set_bridge(_Bridge(self.agent))

    def tearDown(self):
        _bridge.set_bridge(None)

    def test_ok_passthrough_and_clamp(self):
        r = trajexport.export(days=30, limit=500)
        self.assertTrue(r["ok"])
        self.assertEqual(12, r["count"])
        self.assertEqual((30, 500), tuple(self.agent.exportTrajectories.call_args[0]))
        # 越界参数本地钳制
        trajexport.export(days=9999, limit=0)
        self.assertEqual((365, 1), tuple(self.agent.exportTrajectories.call_args[0]))

    def test_local_validation_skips_bridge(self):
        self.assertFalse(trajexport.export(days="abc")["ok"])
        self.agent.exportTrajectories.assert_not_called()

    def test_bridge_exception_and_bad_json(self):
        self.agent.exportTrajectories.side_effect = RuntimeError("binder 死亡")
        self.assertIn("桥调用失败", trajexport.export()["error"])
        self.agent.exportTrajectories.side_effect = None
        self.agent.exportTrajectories.return_value = "not json{{"
        self.assertIn("不可解析", trajexport.export()["error"])


if __name__ == "__main__":
    unittest.main()

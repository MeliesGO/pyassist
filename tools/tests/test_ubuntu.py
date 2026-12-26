# test_ubuntu.py —— pyext/ubuntu.py（内置 proot Ubuntu 脚本面）主机契约用例。
# 打桩 _bridge（test_vision.TestLocalVision 同款）：JSON 解析、ready=false、桥 None 兜底、
# 超时透传、apt_install 命令拼装（str/list 两形态 + 非零退出/未就绪失败语义）。
import json
import os
import sys
import tempfile
import types
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import ubuntu  # noqa: E402


class TestUbuntuApi(unittest.TestCase):
    """pyext.ubuntu.is_ready/run/apt_install 契约：打桩 Kotlin UbuntuApi 桥（_bridge.set_bridge）。"""

    def setUp(self):
        from pyassist import _bridge
        self._b = _bridge
        self._old_bridge = _bridge._bridge
        self.calls = []
        outer = self

        class FakeUbuntu:
            """模拟 Kotlin UbuntuApi：isReady 回放开关，run 记录 (cmd, timeoutSec) 并返回固定 JSON。"""
            ready = True

            def isReady(self):
                return self.ready

            def run(self, cmd, timeoutSec):
                outer.calls.append((cmd, timeoutSec))
                return json.dumps({"ready": True, "exit_code": 0, "output": "ok-line"})

        self.fake = FakeUbuntu()
        _bridge.set_bridge(types.SimpleNamespace(ubuntu=self.fake))

    def tearDown(self):
        self._b.set_bridge(self._old_bridge)

    def test_is_ready_true_and_false(self):
        self.assertTrue(ubuntu.is_ready())
        self.fake.ready = False
        self.assertFalse(ubuntu.is_ready())

    def test_run_parses_json_and_passes_timeout(self):
        r = ubuntu.run("uname -a", timeout=120)
        self.assertEqual(r, {"ready": True, "exit_code": 0, "output": "ok-line"})
        self.assertEqual(self.calls, [("uname -a", 120)])   # 超时秒透传到桥

    def test_run_default_timeout_300(self):
        ubuntu.run("id")
        self.assertEqual(self.calls[0][1], 300)

    def test_run_not_ready(self):
        self.fake.run = lambda cmd, t: '{"ready":false}'
        self.assertEqual(ubuntu.run("id"), {"ready": False})

    def test_run_bridge_none_and_bad_json(self):
        self.fake.run = lambda cmd, t: None
        self.assertIsNone(ubuntu.run("id"))
        self.fake.run = lambda cmd, t: "not-json"
        self.assertIsNone(ubuntu.run("id"))

    def test_bridge_missing_run_none_is_ready_false(self):
        self._b.set_bridge(None)   # get_bridge 抛 RuntimeError → 兜底
        self.assertFalse(ubuntu.is_ready())
        self.assertIsNone(ubuntu.run("id"))

    def test_apt_install_command_and_success(self):
        self.assertTrue(ubuntu.apt_install("git"))
        self.assertEqual(self.calls[0], ("apt-get install -y git", 900))

    def test_apt_install_list_and_custom_timeout(self):
        self.assertTrue(ubuntu.apt_install(["ffmpeg", "nodejs"], timeout=1200))
        self.assertEqual(self.calls[0], ("apt-get install -y ffmpeg nodejs", 1200))

    def test_apt_install_failure_semantics(self):
        # 非零退出 → False
        self.fake.run = lambda cmd, t: json.dumps({"ready": True, "exit_code": 100, "output": "E: 无法定位软件包"})
        self.assertFalse(ubuntu.apt_install("git"))
        # 未就绪 → False
        self.fake.run = lambda cmd, t: '{"ready":false}'
        self.assertFalse(ubuntu.apt_install("git"))
        # 桥 None → False
        self.fake.run = lambda cmd, t: None
        self.assertFalse(ubuntu.apt_install("git"))


if __name__ == "__main__":
    unittest.main()

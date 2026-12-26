# test_memhook.py —— pyext/memhook.py（飞轮 P3「感知→记忆」通知择优入记忆）+ Kotlin 挂钩契约。
# 覆盖：memworthy 择优规则（取件码提取/无码快递头/账单金额/日程时间/验证码不记/闲聊不记）/
# hook 落库（tmp HOME 真跑 memdb sqlite 降级后端，内容一致去重）/ main() extras 接线 /
# 源码契约：NotifyListenerService 必须有 internal:memhook 挂钩且与主动开口共用 highValueScene 预筛。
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
NOTIFY_SVC = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                          "trigger", "notify", "NotifyListenerService.kt")


def _read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


class TestMemworthy(unittest.TestCase):
    """择优规则（纯函数）：只记事实要素，验证码/闲聊一律不记。"""

    def setUp(self):
        self._old_home = os.environ.get("HOME")
        for m in list(sys.modules):
            if m.endswith("memhook"):
                del sys.modules[m]
        from pyext import memhook
        self.mh = memhook

    def tearDown(self):
        if self._old_home is not None:
            os.environ["HOME"] = self._old_home

    def test_package_code_extracted(self):
        fact = self.mh.memworthy("菜鸟驿站", "您的包裹已到，取件码 7-3-5021")
        self.assertIsNotNone(fact)
        self.assertIn("7-3-5021", fact)
        self.assertIn("取件码", fact)
        self.assertIn("菜鸟驿站", fact)

    def test_package_plain_code(self):
        fact = self.mh.memworthy("丰巢", "快件已存放柜，凭 8849 取件")
        self.assertIsNotNone(fact)
        self.assertIn("8849", fact)

    def test_package_without_code_keeps_head(self):
        fact = self.mh.memworthy("菜鸟驿站", "您有一个新包裹等待入库")
        self.assertIsNotNone(fact, "无码快递也留头（问「快递到哪了」有线索）")
        self.assertIn("菜鸟驿站", fact)

    def test_bill_with_amount(self):
        fact = self.mh.memworthy("招商银行", "您尾号1234的账户支出 ¥399.00")
        self.assertIsNotNone(fact)
        self.assertIn("¥399.00", fact)
        self.assertIn("招商银行", fact)

    def test_schedule_with_time(self):
        fact = self.mh.memworthy("日历", "明天 14:30 产品评审会议")
        self.assertIsNotNone(fact)
        self.assertIn("14:30", fact)

    def test_otp_never_saved(self):
        self.assertIsNone(self.mh.memworthy("短信", "您的验证码为 483920，请勿泄露"))
        self.assertIsNone(self.mh.memworthy("银行", "校验码 123456，转账请核对"))

    def test_chitchat_not_saved(self):
        self.assertIsNone(self.mh.memworthy("微信", "赞了你的动态"))
        self.assertIsNone(self.mh.memworthy("贴吧", "有人回复了你"))

    def test_empty_safe(self):
        self.assertIsNone(self.mh.memworthy("", ""))
        self.assertIsNone(self.mh.memworthy(None, None))


class TestHook(unittest.TestCase):
    """hook 落库：tmp HOME 真跑 memdb（宿主无 zvec → sqlite 降级后端，接口一致）。"""

    def setUp(self):
        # HOME 存取对称（污染守卫）：discover 全量跑时后续模块（如 test_workspace）
        # 依赖环境不被本模块残留——不恢复会连环红 23 例
        self._old_home = os.environ.get("HOME")
        self.tmp = tempfile.mkdtemp(prefix="memhook_")
        os.environ["HOME"] = self.tmp
        for m in list(sys.modules):
            if m.endswith(("memhook", "memdb")):
                del sys.modules[m]
        from pyext import memhook
        self.mh = memhook

    def tearDown(self):
        if self._old_home is not None:
            os.environ["HOME"] = self._old_home

    def test_hook_saves_fact(self):
        r = self.mh.hook("菜鸟驿站", "取件码 735021", package="com.cainiao")
        self.assertTrue(r["ok"])
        self.assertTrue(r["saved"])
        from pyext import memdb
        rows = memdb.db().recall("取件码", kind="notify", top_k=3)
        self.assertTrue(any("735021" in str(x.get("content")) for x in rows),
                        "写入的记忆必须能被召回（问取件码能答的验收底座）")

    def test_hook_dedupes_identical_fact(self):
        self.mh.hook("菜鸟驿站", "取件码 735021")
        r2 = self.mh.hook("菜鸟驿站", "取件码 735021")
        self.assertTrue(r2["ok"])
        from pyext import memdb
        rows = memdb.db().recall("取件码", kind="notify", top_k=10)
        matches = [x for x in rows if "735021" in str(x.get("content"))]
        self.assertEqual(1, len(matches), "同事实不得重复堆积（memdb 内容一致去重）")

    def test_hook_unworthy_no_write(self):
        r = self.mh.hook("微信", "赞了你的动态")
        self.assertTrue(r["ok"])
        self.assertFalse(r["saved"])

    def test_main_reads_extras(self):
        fake_mod = mock.Mock(spec=["get_bridge", "extras"])
        fake_bridge = mock.MagicMock()
        fake_mod.get_bridge.return_value = fake_bridge
        fake_mod.extras.return_value = {
            "title": "菜鸟驿站", "text": "取件码 2468", "package": "com.cainiao",
        }
        buf = io.StringIO()
        with mock.patch("pyassist._bridge", fake_mod), redirect_stdout(buf):
            self.mh.main()
        self.assertIn("已记", buf.getvalue())
        self.assertIn("2468", buf.getvalue())

    def test_main_without_bridge_safe(self):
        buf = io.StringIO()
        with redirect_stdout(buf):
            self.mh.main()  # 无 extras 无桥：静默不炸
        self.assertIn("memhook", buf.getvalue())


class TestNotifyServiceHookContract(unittest.TestCase):
    """Kotlin 挂钩源码契约（宿主跑不了 Android，仿 test_headless_agent_config.py）。"""

    def test_service_fires_memhook_channel(self):
        src = _read(NOTIFY_SVC)
        self.assertIn('"internal:memhook"', src, "通知监听必须挂 internal:memhook 通道（P3 感知→记忆）")
        self.assertIn("feedMemoryOnNotify", src, "入记忆挂钩函数缺失")

    def test_proactive_and_memory_share_prefilter(self):
        src = _read(NOTIFY_SVC)
        self.assertIn("highValueScene", src)
        # 主动开口与入记忆共用同一份预筛：2 处调用 + 1 处定义，词表单点维护
        self.assertEqual(3, src.count("highValueScene("),
                         "highValueScene 应为 2 调用 + 1 定义（开口 + 记忆共用预筛）")
        self.assertIn("词表改这里一处同步", src, "预筛必须标注词表单点维护契约")

    def test_memhook_module_authority_documented(self):
        src = _read(os.path.join(ROOT, "app", "src", "main", "python", "pyext", "memhook.py"))
        self.assertIn("记忆权威", src, "Python 侧必须是记忆权威（Kotlin 只做省电预筛）")


if __name__ == "__main__":
    unittest.main()

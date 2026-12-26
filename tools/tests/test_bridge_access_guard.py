# test_bridge_access_guard.py —— pyext 主动智能链 _bridge 访问形态源码守卫（H1）。
# 背景：pyassist._bridge 是模块，真桥对象必须 _bridge.get_bridge() 拿；proactive/butler/
# companion/foresight/pursuit 曾把模块当桥对象直访 _bridge.chat.post 等——真机上模块无这些
# 属性，全部被外层 except 吞掉只打日志，主动智能整链静默失效（tools/tests 里整模块
# MagicMock 换假桥给了全绿假象）。守卫：五文件不得出现模块属性直访模式，且必须存在
# get_bridge() 调用（仿 test_headless_agent_config.py 源码契约断言，漂移即红）。
import os
import re
import unittest

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
PYEXT = os.path.join(ROOT, "app", "src", "main", "python", "pyext")
TARGETS = ["proactive.py", "butler.py", "companion.py", "foresight.py", "pursuit.py"]

# 模块属性直访模式：_bridge.<桥命名空间>.<方法>（真模块只有 get_bridge/set_*/extras）
DIRECT_ACCESS = re.compile(r"_bridge\.(chat|agent|calendar|notify)\.")


def _read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


class TestBridgeAccessGuard(unittest.TestCase):
    """主动链五文件：禁止模块属性直访，必须经 get_bridge() 拿真桥对象。"""

    def test_no_direct_module_attr_access(self):
        offenders = []
        for name in TARGETS:
            path = os.path.join(PYEXT, name)
            for i, line in enumerate(_read(path).splitlines(), 1):
                if DIRECT_ACCESS.search(line):
                    offenders.append("%s:%d: %s" % (name, i, line.strip()))
        self.assertEqual([], offenders,
                         "pyext 主动链不得直访 _bridge.<chat|agent|calendar|notify>.* "
                         "（模块属性，真机必 AttributeError 被吞）：必须 _bridge.get_bridge()")

    def test_get_bridge_present(self):
        for name in TARGETS:
            path = os.path.join(PYEXT, name)
            self.assertIn("_bridge.get_bridge()", _read(path),
                          "%s 必须经 get_bridge() 拿真桥对象" % name)


if __name__ == "__main__":
    unittest.main()

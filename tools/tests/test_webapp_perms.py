# test_webapp_perms.py —— WebApp 权限词表双端一致性守卫。
# 背景：Kotlin WebAppPerms.ALL（授权弹窗/桥放行）与 agent.py _WEBAPP_PERMS（create_webapp 校验器）
# 是同一份词表的两处拷贝，历史上已漂移过一次（Kotlin 加了 file，Python 没跟上，
# agent 生成的应用声明 file 权限会被校验器打回）。本测试解析 Kotlin 源码对拍，漂移即红。
import os
import re
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import agent  # noqa: E402

KOTLIN_PERMS = os.path.join(os.path.dirname(__file__), "..", "..",
                            "app", "src", "main", "java", "com", "pyassist", "webapp", "WebAppPerms.kt")


def kotlin_perm_vocab():
    """从 WebAppPerms.kt 解析 ALL 集合的实际字符串值（const val 表 + setOf 引用两级解析）。"""
    src = open(KOTLIN_PERMS, encoding="utf-8").read()
    consts = dict(re.findall(r'const val (\w+) = "([^"]+)"', src))
    m = re.search(r"val ALL = setOf\(([^)]*)\)", src)
    assert m, "WebAppPerms.ALL 定义形态变了，解析器需要更新"
    names = [n.strip() for n in m.group(1).split(",") if n.strip()]
    missing = [n for n in names if n not in consts]
    assert not missing, "ALL 引用了未定义常量：%s" % missing
    return {consts[n] for n in names}


class TestWebAppPerms(unittest.TestCase):
    def test_kotlin_python_vocab_in_sync(self):
        """漂移守卫：agent._WEBAPP_PERMS 必须与 Kotlin WebAppPerms.ALL 完全一致。"""
        self.assertEqual(kotlin_perm_vocab(), set(agent._WEBAPP_PERMS),
                         "权限词表漂移：请同步 agent._WEBAPP_PERMS 与 WebAppPerms.ALL")

    def test_validator_accepts_full_vocab(self):
        """校验器放行全部合法权限（含 vdb/file）；非法权限仍打回。"""
        for perm in kotlin_perm_vocab():
            errs = agent._validate_webapp("x", {"permissions": [perm]}, {})
            self.assertFalse(any("权限" in e or "permissions" in e for e in errs),
                             "%s 应被校验器放行：%s" % (perm, errs))
        errs = agent._validate_webapp("x", {"permissions": ["exec_shell"]}, {})
        self.assertTrue(any("exec_shell" in e for e in errs))


if __name__ == "__main__":
    unittest.main()

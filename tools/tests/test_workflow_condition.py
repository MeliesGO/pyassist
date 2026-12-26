# test_workflow_condition.py —— 工作流条件求值（workflow_runner._evaluate_condition）安全契约。
# 背景（2026-11 审计，已实证）：旧实现 eval(expr, {"__builtins__": safe}) 被
# ().__class__.__base__.__subclasses__() 对象链逃逸可执行任意命令；条件来自 agent 可写 JSON。
# 契约：① 合法比较/布尔/算术照常 ② 属性访问/导入/lambda/推导式一律拒（返回 False 且不执行）
# ③ 巨大乘方/序列重复被限，不卡死。
import os
import sys
import tempfile
import time
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

import workflow_runner as w  # noqa: E402


def _ev(expr, inputs=None):
    return w._evaluate_condition(expr, inputs or {}, {})


class TestLegitConditions(unittest.TestCase):

    def test_bool_passthrough(self):
        self.assertTrue(_ev(True))
        self.assertFalse(_ev(False))

    def test_comparison_with_variable(self):
        self.assertTrue(_ev("$temperature < 10", {"temperature": 5}))
        self.assertFalse(_ev("$temperature < 10", {"temperature": 15}))

    def test_chained_and_boolean(self):
        self.assertTrue(_ev("1 < 2 < 3 and not False"))
        self.assertFalse(_ev("1 < 2 > 3"))

    def test_string_and_membership(self):
        self.assertTrue(_ev("$s == 'ok'", {"s": "ok"}))
        self.assertTrue(_ev("'a' in $xs", {"xs": ["a", "b"]}))

    def test_subscript_on_substituted_dict(self):
        self.assertTrue(_ev("$d['n'] >= 3", {"d": {"n": 3}}))

    def test_safe_calls(self):
        self.assertTrue(_ev("int('7') + 1 == 8"))
        self.assertTrue(_ev("len($xs) == 2", {"xs": [1, 2]}))

    def test_arithmetic(self):
        self.assertTrue(_ev("(2 + 3) * 4 == 20"))
        self.assertTrue(_ev("2 ** 10 == 1024"))


class TestEscapeAttemptsRejected(unittest.TestCase):

    def test_object_chain_escape_does_not_run_command(self):
        marker = os.path.join(tempfile.gettempdir(), "pa_eval_pwn_%d" % os.getpid())
        if os.path.exists(marker):
            os.remove(marker)
        payload = ("[c for c in ().__class__.__base__.__subclasses__() if c.__name__=='catch_warnings'][0]"
                   ".__init__.__globals__['sys'].modules['os'].system('touch %s')==0" % marker)
        self.assertFalse(_ev(payload))
        self.assertFalse(os.path.exists(marker), "逃逸 payload 不得执行命令")

    def test_attribute_access_rejected(self):
        self.assertFalse(_ev("().__class__ is not None"))
        self.assertFalse(_ev("'x'.upper() == 'X'"))

    def test_import_and_dunder_call_rejected(self):
        self.assertFalse(_ev("__import__('os').getcwd() != ''"))
        self.assertFalse(_ev("open('/etc/passwd') is not None"))
        self.assertFalse(_ev("eval('1') == 1"))

    def test_lambda_comprehension_walrus_rejected(self):
        self.assertFalse(_ev("(lambda: True)()"))
        self.assertFalse(_ev("[x for x in (1,2)] == [1,2]"))
        self.assertFalse(_ev("(y := 1) == 1"))

    def test_slice_rejected(self):
        self.assertFalse(_ev("'abc'[0:2] == 'ab'"))


class TestResourceLimits(unittest.TestCase):

    def test_huge_power_rejected_fast(self):
        t0 = time.time()
        self.assertFalse(_ev("9 ** 9 ** 9 > 0"))
        self.assertLess(time.time() - t0, 1.0)

    def test_huge_sequence_repeat_rejected_fast(self):
        t0 = time.time()
        self.assertFalse(_ev("len('a' * 10000000000) > 0"))
        self.assertLess(time.time() - t0, 1.0)

    def test_overlong_expression_rejected(self):
        self.assertFalse(_ev(" + ".join(["1"] * 500) + " > 0"))


if __name__ == "__main__":
    unittest.main()

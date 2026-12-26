# test_pyext_no_toplevel_main.py —— pyext 模块顶层副作用防线（2026-09-14 事故衍生）。
# 事故：vdbrebuild.py 顶层裸调 main()，apiinfo.manifest() import 全模块生成 API 索引时
# 被连带执行——每个 :py 进程冷启动的首次 agent 运行白跑一遍全量向量库重建
# （云端 embedding 开启后 2808 条 ≈207s），且设置页「重建语义索引」按钮实际跑两遍。
# 本守卫用 AST 扫全部 pyext 模块源码：顶层禁止裸调用 main()（runner.run_internal 会显式调）。
import ast
import os
import sys
import unittest

PYEXT_DIR = os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python", "pyext")


def _toplevel_main_calls(path):
    """模块顶层（不含函数/类/条件块内）裸调用 main() 的行号列表。"""
    with open(path, encoding="utf-8") as f:
        tree = ast.parse(f.read(), filename=path)
    hits = []
    for node in tree.body:  # 只查模块顶层语句；if __name__ 块在 If 节点内，天然豁免
        if isinstance(node, ast.Expr) and isinstance(node.value, ast.Call):
            func = node.value.func
            if isinstance(func, ast.Name) and func.id == "main":
                hits.append(node.lineno)
    return hits


class TestNoToplevelMain(unittest.TestCase):
    def test_no_toplevel_main_call(self):
        bad = {}
        for fn in sorted(os.listdir(PYEXT_DIR)):
            if not fn.endswith(".py") or fn.startswith("_"):
                continue
            hits = _toplevel_main_calls(os.path.join(PYEXT_DIR, fn))
            if hits:
                bad[fn] = hits
        self.assertEqual({}, bad,
                         "pyext 模块顶层禁止裸调 main()（import 即执行的副作用会被 apiinfo 扫描连带触发）；"
                         "入口走 runner.run_internal 显式调用，host 直跑请加 if __name__ == '__main__' 守卫")


if __name__ == "__main__":
    unittest.main()

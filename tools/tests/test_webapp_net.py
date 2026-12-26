# test_webapp_net.py —— WebApp JS 层受控网络能力（PyAssist.fetch）的 agent 侧契约断言。
# 背景：manifest.net_hosts（域名白名单）+ "net" 权限是 AI 生成页面的网络出口；
# Kotlin 侧词表/匹配逻辑由 test_webapp_perms.py（词表对拍）与 WebAppFetchTest（JVM 单测）守卫，
# 本文件守 agent.py 校验器与 scaffold/create 落盘契约（仿 test_webapp_perms.py 的源码对拍思路：
# net_hosts 语义改了，这里的断言必须同步红）。
import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import agent  # noqa: E402

GOOD_FILES = {
    "index.js": "import { h, render } from 'preact';\nrender(h('div', null, 'hi'), document.getElementById('root'));\n",
}


def _ws_webapps(*parts):
    """容器落点（产物归工作区：无 workspace_root.json 标记时 ws=$HOME/workspace）。"""
    return os.path.join(os.environ["HOME"], "workspace", "webapps", *parts)


class TestNetHostsValidate(unittest.TestCase):
    """_validate_webapp 的 net_hosts 校验：词表/形态/权限联动。"""

    def test_net_perm_in_vocab(self):
        """net 进词表（与 Kotlin WebAppPerms.NET 同词；完整对拍见 test_webapp_perms.py）。"""
        self.assertIn("net", agent._WEBAPP_PERMS)
        errs = agent._validate_webapp("x", {"permissions": ["net"]}, dict(GOOD_FILES))
        self.assertFalse(any("权限" in e or "permissions" in e for e in errs), errs)

    def test_valid_net_hosts_pass(self):
        """合法形态：精确域名 / *. 后缀通配 / localhost / IP 字面量（http 局域网场景）。"""
        for hosts in (["api.example.com"], ["*.example.com"], ["example.com"],
                      ["localhost"], ["192.168.1.10"], ["api.a.com", "*.b.com"]):
            errs = agent._validate_webapp(
                "x", {"permissions": ["net"], "net_hosts": hosts}, dict(GOOD_FILES))
            self.assertEqual([], errs, hosts)

    def test_bad_net_hosts_rejected(self):
        """非法形态一律打回：裸 * / 带协议 / 带端口 / 带路径 / 空格 / 非数组。"""
        for bad in ("*", "http://x.com", "x.com:8080", "x.com/path", "x com", "*.com"):
            errs = agent._validate_webapp(
                "x", {"permissions": ["net"], "net_hosts": [bad]}, dict(GOOD_FILES))
            self.assertTrue(any("net_hosts" in e for e in errs), bad)
        errs = agent._validate_webapp(
            "x", {"permissions": ["net"], "net_hosts": "x.com"}, dict(GOOD_FILES))
        self.assertTrue(any("数组" in e for e in errs))

    def test_net_hosts_requires_net_permission(self):
        """配了白名单却没声明 net 权限 = 落盘后 fetch 全被拒——校验器前置拦下。"""
        errs = agent._validate_webapp(
            "x", {"net_hosts": ["api.example.com"]}, dict(GOOD_FILES))
        self.assertTrue(any("net" in e and "permissions" in e for e in errs), errs)


class TestNetHostsScaffold(unittest.TestCase):
    """scaffold_webapp/create_webapp 的 net_hosts 落盘契约。"""

    def setUp(self):
        self._home = os.environ.get("HOME")
        os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-net-test-")

    def tearDown(self):
        if self._home:
            os.environ["HOME"] = self._home

    def test_scaffold_net_hosts_auto_declares_net(self):
        """scaffold 传 net_hosts：manifest 落白名单且自动带 net 权限声明。"""
        r = agent._ti_scaffold_webapp({"name": "天气面板", "pages": ["home"],
                                       "net_hosts": ["api.open-meteo.com"]})
        self.assertTrue(r.get("ok"), r)
        m = json.load(open(_ws_webapps("天气面板", "manifest.json"), encoding="utf-8"))
        self.assertEqual(["api.open-meteo.com"], m["net_hosts"])
        self.assertIn("net", m["permissions"])
        self.assertIn("run_script", m["permissions"])   # 骨架自带不受影响

    def test_scaffold_default_no_net(self):
        """不传 net_hosts：manifest 无该字段且无 net 权限（默认禁网）。"""
        r = agent._ti_scaffold_webapp({"name": "本地台账", "pages": ["home"]})
        self.assertTrue(r.get("ok"), r)
        m = json.load(open(_ws_webapps("本地台账", "manifest.json"), encoding="utf-8"))
        self.assertNotIn("net_hosts", m)
        self.assertNotIn("net", m["permissions"])

    def test_create_webapp_net_hosts_roundtrip(self):
        """create_webapp：net_hosts + net 声明齐全才放行，落盘原样保留。"""
        mf = {"permissions": ["run_script", "net"], "net_hosts": ["*.example.com", "example.com"]}
        r = agent._ti_create_webapp({"name": "聚合页", "manifest": mf, "files": dict(GOOD_FILES)})
        self.assertTrue(r.get("ok"), r)
        m = json.load(open(_ws_webapps("聚合页", "manifest.json"), encoding="utf-8"))
        self.assertEqual(["*.example.com", "example.com"], m["net_hosts"])
        # 缺 net 声明被拒且不落盘
        r2 = agent._ti_create_webapp(
            {"name": "坏聚合", "manifest": {"net_hosts": ["a.com"]}, "files": dict(GOOD_FILES)})
        self.assertFalse(r2.get("ok"))
        self.assertFalse(os.path.exists(_ws_webapps("坏聚合")))


if __name__ == "__main__":
    unittest.main()

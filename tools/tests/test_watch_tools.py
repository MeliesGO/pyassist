# test_watch_tools.py —— Watch 运行时原语 agent 工具面用例（docs/Watch运行时原语方案.md Step 2）。
# 覆盖：注册表（工具存在/triggers 分组/非核心）、危险等级（create/toggle=high）、
# 工具实现参数整形（watch_create 的 poll 兜底/去空白/config 透传 JSON、watch_toggle enabled 缺省）、
# 配置契约向量 tools/tests/vectors/watch_config.json 完整性（Kotlin 侧 WatchConfigVectorTest 消费同一文件，
# 桥面 WatchCore.parseConfig 整条归一化——Python 侧只透传，配置合法性对拍以向量文件为双方契约）。
import json
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))
sys.path.insert(0, os.path.dirname(__file__))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-")

from pyext import agent  # noqa: E402

VECTOR = os.path.join(os.path.dirname(__file__), "vectors", "watch_config.json")
_WATCH_TOOLS = ("watch_list", "watch_create", "watch_toggle")


class TestWatchRegistry(unittest.TestCase):
    """注册表对账（照 test_agent_wave2 漂移守卫口径）。"""

    def test_tools_registered_not_core_in_triggers_group(self):
        names = {t["function"]["name"] for t in agent.TOOLS}
        for n in _WATCH_TOOLS:
            self.assertIn(n, names, n)
            self.assertNotIn(n, agent._CORE_TOOLS, "%s 不应入核心常驻" % n)
            self.assertIn(n, agent._TOOL_GROUPS["triggers"][1], "%s 应入 triggers 组" % n)

    def test_danger_levels_high(self):
        # Watch=持久自主观察面：create/toggle 与触发器同级 high；list 只读不入表（low 免确认）
        self.assertEqual(agent._DANGER_LEVEL.get("watch_create"), "high")
        self.assertEqual(agent._DANGER_LEVEL.get("watch_toggle"), "high")
        self.assertNotIn("watch_list", agent._DANGER_LEVEL)
        # 删除面不进 agent（AgentApi 安全边界：删除只能人去 UI 做）
        self.assertNotIn("watch_delete", names_of(agent.TOOLS))

    def test_create_schema_contract_keywords(self):
        schema = next(t["function"] for t in agent.TOOLS if t["function"]["name"] == "watch_create")
        desc = schema["parameters"]["properties"]["config"]["description"]
        for kw in ("becomes", "remains", "changes", "conditions", "action", "policy", "semantic_query"):
            self.assertIn(kw, desc, "watch_create config 契约缺关键词 %s" % kw)
        self.assertIn("watch_list", schema["description"], "创建前查重指引应在描述里")
        res_desc = schema["parameters"]["properties"]["resource"]["description"]
        for kw in ("device://battery", "dspace://", "file://ws/", "file:///sdcard/Download",
                   "notify://", "web://", "http://"):
            self.assertIn(kw, res_desc)


def names_of(tools):
    return {t["function"]["name"] for t in tools}


class TestWatchToolImpls(unittest.TestCase):
    """工具实现参数整形（桩 _bridge_tool 记录调用）。"""

    def test_watch_create_arg_coercion(self):
        with mock.patch.object(agent, "_bridge_tool") as bt:
            bt.return_value = {"ok": True, "id": 1}
            r = agent._ti_watch_create({
                "name": " 电量提醒 ", "resource": " device://battery ",
                "poll_minutes": "abc",   # 非法 → 兜底 15
                "config": {"semantic": "becomes", "action": {"type": "notify", "message": "m"}},
            })
            self.assertTrue(r["ok"])
            args = bt.call_args[0]
            self.assertEqual(args[0], "watchCreate")
            self.assertEqual(args[1], "电量提醒")           # trim
            self.assertEqual(args[2], "device://battery")   # trim
            self.assertEqual(args[3], 15)                   # poll 兜底
            self.assertEqual(json.loads(args[4])["semantic"], "becomes")  # config 透传为 JSON 串

    def test_watch_create_poll_clamp_not_here(self):
        # 越界 clamp 归桥面（AgentApi.coerceIn 15..1440），Python 侧只透传数值
        with mock.patch.object(agent, "_bridge_tool") as bt:
            bt.return_value = {"ok": False, "error": "x"}
            agent._ti_watch_create({"name": "n", "resource": "dspace://notify",
                                    "poll_minutes": 9999, "config": {}})
            self.assertEqual(bt.call_args[0][3], 9999)

    def test_watch_toggle_default_enabled(self):
        with mock.patch.object(agent, "_bridge_tool") as bt:
            bt.return_value = {"ok": True}
            agent._ti_watch_toggle({"id": 7})
            bt.assert_called_once_with("watchToggle", 7, True)
            agent._ti_watch_toggle({"id": 7, "enabled": False})
            self.assertEqual(bt.call_args[0], ("watchToggle", 7, False))

    def test_watch_list_passthrough(self):
        with mock.patch.object(agent, "_bridge_tool") as bt:
            bt.return_value = {"watches": []}
            self.assertEqual(agent._ti_watch_list({}), {"watches": []})
            bt.assert_called_once_with("watchList")


class TestWatchConfigVector(unittest.TestCase):
    """配置契约向量文件完整性（Kotlin WatchConfigVectorTest 对拍同一文件）。"""

    def test_vector_file_sane_and_tool_desc_consistent(self):
        with open(VECTOR, encoding="utf-8") as f:
            vec = json.load(f)
        self.assertIn("valid", vec)
        self.assertIn("invalid", vec)
        self.assertTrue(vec["valid"])
        self.assertTrue(vec["invalid"])
        for v in vec["valid"]:
            self.assertIsInstance(v["json"], dict, v["name"])
            self.assertIn("expect", v, v["name"])
        for v in vec["invalid"]:
            self.assertIn("error_contains", v, v["name"])
            self.assertNotIn(v["json"], [w["json"] for w in vec["valid"]], v["name"])


if __name__ == "__main__":
    unittest.main()

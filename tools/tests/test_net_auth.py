# test_net_auth.py —— 网口分权多 token + 绑定地址开关的源码契约守卫。
# 背景：HTTP 触发(8765)/Web IDE(8766)/MCP(/mcp) 从单一共用 token 改造为三口独立 token
# （http_trigger/webide/mcp 键位）+ 各口绑定地址开关；Kotlin 实现 host 跑不了 Android，
# 按 test_scene_api.py 先例做源码级契约断言：键位/校验顺序/迁移/轮换/绑定收口，漂移即红。
import os
import unittest

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
STORE = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist", "data", "NetTokenStore.kt")
HTTP = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist", "trigger", "http", "HttpTriggerServer.kt")
WEBIDE = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist", "webide", "WebIdeServer.kt")
SCREEN = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist", "ui", "settings", "ApiKeyManagerScreen.kt")
INTERCONNECT = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist", "ui", "settings", "InterconnectSettingsScreen.kt")


def _read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


class TestNetTokenStore(unittest.TestCase):
    """凭证事实源：三口键位 / 校验顺序 / 迁移与轮换 / 绑定地址默认值。"""

    @classmethod
    def setUpClass(cls):
        cls.src = _read(STORE)

    def test_three_port_keys(self):
        # 三个键位常量：http_trigger / webide / mcp
        for key in ('HTTP_TRIGGER("http_trigger")', 'WEBIDE("webide")', 'MCP("mcp")'):
            self.assertIn(key, self.src)

    def test_accept_order_port_first_then_legacy(self):
        # 校验顺序：fail-closed（未提供即拒）→ 本口 token 优先 → 落空再试旧共用 token
        idx = self.src.index("fun accept(")
        block = self.src[idx:idx + 500]
        self.assertIn("if (provided.isNullOrEmpty()) return false", block)
        self.assertNotIn("portToken.isEmpty() && legacyToken.isEmpty()", block)
        self.assertLess(block.index("provided == portToken"),
                        block.index("provided == legacyToken"))

    def test_migration_never_overwrites(self):
        # 迁移计划：只补未初始化（null）的键；rotateAll 四口同换（全局轮换语义）
        self.assertIn("fun migrationPlan(", self.src)
        self.assertIn("existing[it] == null", self.src)
        self.assertIn("fun rotateAll(", self.src)

    def test_bind_addr_default_loopback(self):
        # 绑定地址两档 + 缺省/非法回落 LOOPBACK（安全默认，局域网需显式开启）
        self.assertIn('LOOPBACK("127.0.0.1")', self.src)
        self.assertIn('LAN("0.0.0.0")', self.src)
        idx = self.src.index("fun parseBind(")
        self.assertIn("else -> BindAddr.LOOPBACK", self.src[idx:idx + 300])


class TestHttpTriggerAuthContract(unittest.TestCase):
    """8765：鉴权走 NetTokenStore 本口优先 + 旧共用兜底；绑定地址启动时读取。"""

    @classmethod
    def setUpClass(cls):
        cls.src = _read(HTTP)

    def test_auth_via_store_http_trigger_port(self):
        self.assertIn("NetTokenStore.isAuthorized(context, NetTokenStore.NetPort.HTTP_TRIGGER", self.src)
        # /status 前的统一 authed 计算与 /run、/backup/latest 的 401 分支都还在
        self.assertIn("val authed = NetTokenStore.isAuthorized", self.src)
        self.assertGreaterEqual(self.src.count('"error":"unauthorized"'), 3)

    def test_backup_query_token_fallback_via_store(self):
        idx = self.src.index('path == "/backup/latest"')
        block = self.src[idx:idx + 600]
        self.assertIn("NetTokenStore.isAuthorized", block)  # ?token= 兜底也走同一校验链
        self.assertIn("401", block)

    def test_bind_addr_read_at_start(self):
        idx = self.src.index("fun start(")
        block = self.src[idx:idx + 900]
        self.assertIn("NetTokenStore.bindFor(appCtx, NetTokenStore.NetPort.HTTP_TRIGGER)", block)
        self.assertIn("InetSocketAddress(bindHost, PORT)", block)

    def test_pair_response_hands_port_token(self):
        # /pair 回包发本口分权 token（不再发旧共用兜底凭证）
        self.assertIn('NetTokenStore.tokenFor(context, NetTokenStore.NetPort.HTTP_TRIGGER)', self.src)


class TestWebIdeAuthContract(unittest.TestCase):
    """8766：/api 与 /ws 用 webide 键位，/mcp 用 mcp 键位；MCP「仅本机」路由层收口。"""

    @classmethod
    def setUpClass(cls):
        cls.src = _read(WEBIDE)

    def test_api_and_ws_use_webide_key(self):
        self.assertIn("NetTokenStore.isAuthorized(context, NetTokenStore.NetPort.WEBIDE", self.src)
        idx = self.src.index("private fun wsAuthorized")
        self.assertIn("NetPort.WEBIDE", self.src[idx:idx + 400])

    def test_mcp_uses_own_key(self):
        idx = self.src.index("private suspend fun mcpAuthorized")
        block = self.src[idx:idx + 900]
        self.assertIn("NetPort.MCP", block)
        self.assertIn('queryParameters["token"]', block)  # ?token= 兜底保留

    def test_mcp_loopback_guard_in_route(self):
        # 「仅本机」开关：MCP 与 Web IDE 同 socket，/mcp 路由层拒非回环来源（403 在鉴权前）
        self.assertIn("private fun mcpRemoteAllowed(", self.src)
        idx_route = self.src.index('post("/mcp")')
        idx_guard = self.src.index("mcpRemoteAllowed(appCtx, call)", idx_route)
        idx_auth = self.src.index("mcpAuthorized(appCtx, call)", idx_route)
        self.assertLess(idx_guard, idx_auth)

    def test_bind_addr_read_at_start(self):
        idx = self.src.index("fun start(")
        block = self.src[idx:idx + 1200]
        self.assertIn("NetTokenStore.bindFor(appCtx, NetTokenStore.NetPort.WEBIDE)", block)
        self.assertIn("host = bindHost", block)


class TestManagementUiContract(unittest.TestCase):
    """UI：分口凭证/绑定开关按服务归属融入互联设置页对应卡片；API Key 管理页为纯 AI 密钥。"""

    def test_interconnect_screen_hosts_port_sections(self):
        src = _read(INTERCONNECT)
        # 三口各自读取 token/绑定地址 + 分口轮换 + 绑定开关落 Store
        for port in ("NetTokenStore.NetPort.HTTP_TRIGGER",
                     "NetTokenStore.NetPort.WEBIDE",
                     "NetTokenStore.NetPort.MCP"):
            self.assertIn(port, src)
        self.assertIn("NetTokenStore.rotate(context, port)", src)   # 分口轮换
        self.assertIn("NetTokenStore.setBind(", src)                # 绑定开关落 Store
        self.assertIn("0.0.0.0", src)                               # 局域网档安全提示文案
        self.assertIn("路由层拒非回环", src)                         # MCP「仅本机」路由层说明保留
        # 顶部共用凭证卡：改题「共用凭证（兼容兜底）」，rotateAll 语义不变
        self.assertIn("共用凭证（兼容兜底）", src)
        self.assertIn("NetTokenStore.rotateAll(context)", src)
        self.assertIn("NetTokenStore.legacyToken(context)", src)

    def test_api_key_screen_back_to_ai_only(self):
        src = _read(SCREEN)
        self.assertNotIn("网口服务凭证", src)
        self.assertNotIn("NetTokenStore", src)


if __name__ == "__main__":
    unittest.main()

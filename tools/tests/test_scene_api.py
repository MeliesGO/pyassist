# test_scene_api.py —— 场景模式对外协议与链路的源码契约守卫。
# 背景：/api/scenes 与 /api/scenes/<id>/run 是 8765 对外协议新增，MCP list_scenes/run_scene 是
# 工具面新增；这些实现都在 Kotlin 侧（host 跑不了 Android），按 test_webapp_perms.py 先例做
# 源码级契约断言：路由/鉴权/响应字段/迁移注册/执行器语义，漂移即红。
import os
import re
import unittest

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
HTTP = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist", "trigger", "http", "HttpTriggerServer.kt")
MCP = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist", "webide", "McpTools.kt")
DB = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist", "data", "db", "AppDatabase.kt")
MODULE = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist", "di", "AppModule.kt")
EXECUTOR = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist", "scene", "SceneExecutor.kt")


def _read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


class TestSceneHttpApi(unittest.TestCase):
    """8765 场景端点契约：路由形态 / token 鉴权 / 响应字段 / 404 语义。"""

    @classmethod
    def setUpClass(cls):
        cls.src = _read(HTTP)

    def test_routes_exist(self):
        # GET /api/scenes 精确路径 + POST /api/scenes/<id>/run 数字 id 参数化路径
        self.assertIn('method == "GET" && path == "/api/scenes"', self.src)
        self.assertRegex(self.src, r'Regex\("\^/api/scenes/\(\\\\d\+\)/run\$"\)')

    def test_both_endpoints_behind_token(self):
        # 两个端点处理器内必须有 401 分支（token 非空且未带 Bearer 时拒绝）
        for marker in ('path == "/api/scenes"', 'sceneRunMatch != null'):
            idx = self.src.index(marker)
            block = self.src[idx:idx + 400]
            self.assertIn("401", block, "%s 处理器缺鉴权分支" % marker)

    def test_list_response_fields(self):
        # {"ok":true,"items":[{"id","name","icon","actionCount"}]}
        for key in ('"id"', '"name"', '"icon"', '"actionCount"', '"items"'):
            self.assertIn(key, self.src)

    def test_run_response_fields_and_404(self):
        # {"ok","scene","results":[{"type","ok","detail"}]} + 场景不存在 404 scene_not_found
        for key in ('"scene"', '"results"', '"type"', '"detail"'):
            self.assertIn(key, self.src)
        self.assertIn("scene_not_found", self.src)
        self.assertIn("SCENE_RUN_BUDGET_MS = 120_000L", self.src)  # 整体上限 120s 契约


class TestSceneMcpTools(unittest.TestCase):
    """MCP 工具面：list_scenes 只读免闸口 / run_scene 与 run_panel_card 同级（无管理闸口）。"""

    @classmethod
    def setUpClass(cls):
        cls.src = _read(MCP)

    def test_tools_registered(self):
        self.assertIn('"list_scenes"', self.src)
        self.assertIn('"run_scene"', self.src)
        # 注册点带只读注解的是 list_scenes；run_scene 在执行组
        idx_list = self.src.index('"list_scenes"')
        self.assertIn("ANN_READ", self.src[idx_list:idx_list + 300])

    def test_dispatch_ungated_like_run_panel_card(self):
        # 执行类直派（与 run_panel_card 同级），不经 gated() 管理闸口
        self.assertIn('"list_scenes" -> listScenes(appCtx)', self.src)
        self.assertIn('"run_scene" -> runScene(appCtx, args)', self.src)
        self.assertNotIn('"run_scene" -> gated(', self.src)

    def test_scene_executor_reuses_panel_card_core(self):
        # 场景 panel_card 动作必须走 run_panel_card 同一核心（防双实现漂移）
        ex = _read(EXECUTOR)
        self.assertIn("McpTools.runPanelCardCore", ex)
        self.assertIn("suspend fun runPanelCardCore", self.src)


class TestSceneStorage(unittest.TestCase):
    """Room 契约：scenes 表 + 21→22 迁移 + DI 注册。"""

    def test_migration_registered(self):
        db = _read(DB)
        self.assertIn("JobEntity::class", db)
        self.assertIn("version = 33", db)   # 32→33：chat_sessions.unread；watches 表在 31→32
        m = re.search(r"MIGRATION_21_22.*?CREATE TABLE IF NOT EXISTS `scenes`.*?`actionsJson` TEXT NOT NULL",
                      db, re.S)
        self.assertIsNotNone(m, "MIGRATION_21_22 建表语句漂移")
        m2 = re.search(r"MIGRATION_29_30.*?CREATE TABLE IF NOT EXISTS `jobs`.*?`idempotencyKey` TEXT",
                       db, re.S)
        self.assertIsNotNone(m2, "MIGRATION_29_30 建表语句漂移（jobs 表）")
        self.assertIn("MIGRATION_22_23", db)   # 22→23：workflows.filePath + nodes.uuid
        self.assertIn("MIGRATION_23_24", db)   # 23→24：run_logs.chainId + resumeSeg（续跑协议）
        self.assertIn("MIGRATION_24_25", db)   # 24→25：skills.useCount + lastUsedAt（自主账本 S4b）
        self.assertIn("MIGRATION_27_28", db)   # 27→28：triggers.createdAt（管家巡检 never_fired 判定）
        self.assertIn("MIGRATION_28_29", db)   # 28→29：chat_sessions.lastPreview（会话列表消息预览）
        module = _read(MODULE)
        self.assertIn("AppDatabase.MIGRATION_21_22", module)
        self.assertIn("AppDatabase.MIGRATION_22_23", module)
        self.assertIn("AppDatabase.MIGRATION_23_24", module)
        self.assertIn("AppDatabase.MIGRATION_24_25", module)
        self.assertIn("AppDatabase.MIGRATION_27_28", module)
        self.assertIn("AppDatabase.MIGRATION_28_29", module)
        self.assertIn("AppDatabase.MIGRATION_29_30", module)
        self.assertIn("sceneDao()", module)
        self.assertIn("jobDao()", module)

    def test_executor_semantics(self):
        # 顺序执行/失败不中断/单动作 60s 上限的代码证据
        ex = _read(EXECUTOR)
        self.assertIn("ACTION_TIMEOUT_MS = 60_000L", ex)
        self.assertRegex(ex, r"for \(\(i, action\) in actions\.withIndex\(\)\)")
        self.assertIn("catch (t: Throwable)", ex)   # 单动作异常被吃掉继续


if __name__ == "__main__":
    unittest.main()

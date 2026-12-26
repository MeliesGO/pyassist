# test_vdb_binding.py —— 空间→embedding 后端绑定用例（P5：切换默认后端老空间免重建）。
# 覆盖：首次语义写入落绑定（local 512 / cloud dims / 库目录选择）、绑定空间严格走绑定
# （全局切换不影响）、绑定后端不可用/维度不符的清晰报错、哈希回退不产生绑定、
# 存量老空间经桥探测推断（512→local / 其它→cloud）并持久化、重建哨兵不绑、
# rebind/unbind、vdbrebuild 单空间模式（移动语义 + 绑定改写）。
# 打桩：pyext.upy.call_func（本地 bge）、urllib.request.urlopen（云端）、
# pyassist._bridge 假桥（spaceBinding 存量推断 / rawScan/rawBatchUpsert/rawForget 迁移原语）。
import io
import json
import os
import sys
import tempfile
import types
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "python"))

os.environ["HOME"] = tempfile.mkdtemp(prefix="pyassist-test-binding-")

import pyassist  # noqa: E402
from pyassist import _bridge  # noqa: E402
from pyext import embedder, statestore  # noqa: E402
from pyext.memdb import _embed as hash_embed  # noqa: E402

CFG = {"enabled": True, "url": "http://x.test/v1", "key": "k", "model": "emb-test", "dims": 4}
MODEL_REL = os.path.join("ubuntu", "rootfs", "root", "models", "bge-small-zh-v1.5", "model.onnx")
BIND = "vdb_space_bind.json"


def _write_cfg(c):
    statestore.put_json("embedding_config", c)


def _make_model():
    p = os.path.join(os.environ["HOME"], MODEL_REL)
    os.makedirs(os.path.dirname(p), exist_ok=True)
    with open(p, "wb") as f:
        f.write(b"onnx")


def _backend(value):
    return mock.patch("pyext.store.get", side_effect=lambda k, d=None: value if k == "embedding_backend" else d)


class _FakeResp(io.BytesIO):
    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False


def _cloud_ok(dims=4):
    def _open(req, timeout=None):
        n = len(json.loads(req.data.decode())["input"])
        return _FakeResp(json.dumps({"data": [
            {"index": i, "embedding": [float(i)] * dims} for i in range(n)]}).encode())
    return _open


def _local_ok(dim=512):
    def _call(func, timeout=30, base=None, **params):
        return {"ok": True, "result": [[0.5] * dim for _ in params["texts"]]}
    return _call


def _read_bind():
    return statestore.get_json("vdb_space_bind", os.path.join(os.environ["HOME"], BIND), {})


class _BindCase(unittest.TestCase):
    def setUp(self):
        for rel in ("embedding_config.json", BIND, MODEL_REL):
            p = os.path.join(os.environ["HOME"], rel)
            if os.path.exists(p):
                os.remove(p)
        statestore.put_json("embedding_config", {})
        statestore.put_json("vdb_space_bind", {"version": 1, "libs": {}, "spaces": {}})
        embedder._PROBE_MISS.clear()
        # 其它测试模块会把 pyassist.vdb 换成假货且只恢复 sys.modules 不恢复包属性——
        # 这里强制修正，vdbrebuild/embedder 的 `from pyassist import vdb` 才拿到真模块
        import importlib
        pyassist.vdb = importlib.import_module("pyassist.vdb")
        self._old_bridge = _bridge._bridge
        self.addCleanup(self._restore)

    def tearDown(self):
        for rel in (BIND, MODEL_REL):
            p = os.path.join(os.environ["HOME"], rel)
            if os.path.exists(p):
                os.remove(p)
        statestore.put_json("vdb_space_bind", {"version": 1, "libs": {}, "spaces": {}})

    def _restore(self):
        _bridge.set_bridge(self._old_bridge)
        embedder._PROBE_MISS.clear()

    def _install_bridge(self, space_binding_result="", scan_lib=None):
        """假 Kotlin VectorDbApi：spaceBinding 回罐装结果 + raw* 迁移原语内存库。"""
        store = scan_lib if scan_lib is not None else {}  # {lib: [entry,...]}
        api = types.SimpleNamespace()
        api.spaceBinding = lambda space: space_binding_result
        api.rawScan = lambda which, space, limit: json.dumps([
            e for lib, entries in store.items() if which == "sem" and lib.startswith("zvec_vdb_sem") or lib == which
            for e in entries if not space or e.get("space") == space])
        api.available = lambda: True

        def raw_upsert(which, docs):
            arr = json.loads(docs)
            store.setdefault(which, [])
            by_pk = {e["pk"]: e for e in store[which]}
            for d in arr:
                d = dict(d)
                d["lib"] = which
                by_pk[d["pk"]] = d
            store[which] = list(by_pk.values())
            return len(arr)
        api.rawBatchUpsert = raw_upsert

        def raw_forget(which, pks, space=None):
            # 与 VectorDbApi.rawForget(which, pksJson, space) 对齐：space 非空只删该空间的行
            pks = set(json.loads(pks))
            before = len(store.get(which, []))
            store[which] = [e for e in store.get(which, [])
                            if not (e["pk"] in pks and (not space or e.get("space") == space))]
            return before - len(store[which])
        api.rawForget = raw_forget
        api.store = store
        _bridge.set_bridge(types.SimpleNamespace(vdb=api))
        return api


class TestBindingCreate(_BindCase):
    def test_first_local_write_binds_512(self):
        """无绑定空间首次本地嵌入成功 → 绑定 local/bge/512，新维度分库 zvec_vdb_sem_d512。"""
        _make_model()
        with _backend("local"), mock.patch("pyext.upy.call_func", side_effect=_local_ok()):
            out = embedder.embed("你好", space="shared:x")
        self.assertEqual(512, len(out))
        b = _read_bind()["spaces"]["shared:x"]
        self.assertEqual({"backend": "local", "model": "bge-small-zh-v1.5",
                          "dims": 512, "lib": "zvec_vdb_sem_d512"}, b)

    def test_first_cloud_write_binds_dims(self):
        _write_cfg(CFG)
        with _backend("cloud"), mock.patch("urllib.request.urlopen", side_effect=_cloud_ok(4)):
            embedder.embed("政策", space="webapp:kb")
        b = _read_bind()["spaces"]["webapp:kb"]
        self.assertEqual("cloud", b["backend"])
        self.assertEqual("emb-test", b["model"])
        self.assertEqual(4, b["dims"])
        self.assertEqual("zvec_vdb_sem_d4", b["lib"])  # 老库未钉住 → 新维度分库

    def test_lib_reuse_legacy_when_dims_match_pin(self):
        """老库钉住 1024 且新写入同为 1024 → 复用老库目录（不切后端保持单库旧行为）。"""
        _write_cfg(dict(CFG, dims=1024))
        data = {"version": 1, "libs": {"zvec_vdb_sem": 1024}, "spaces": {}}
        statestore.put_json("vdb_space_bind", data)
        with _backend("cloud"), mock.patch("urllib.request.urlopen", side_effect=_cloud_ok(1024)):
            embedder.embed("政策", space="shared:exam")
        b = _read_bind()["spaces"]["shared:exam"]
        self.assertEqual("zvec_vdb_sem", b["lib"])

    def test_hash_fallback_creates_no_binding(self):
        """语义后端都不可用 → 哈希回退（离线保底），不产生绑定（下次语义写入再绑）。"""
        out = embedder.embed("离线文本", space="webapp:x")
        self.assertEqual(list(hash_embed("离线文本")), out)
        self.assertNotIn("webapp:x", _read_bind()["spaces"])

    def test_rebuild_sentinel_never_bound(self):
        _write_cfg(CFG)
        with _backend("cloud"), mock.patch("urllib.request.urlopen", side_effect=_cloud_ok()):
            embedder.embed("重建探针", space=embedder.REBUILD_SENTINEL)
        self.assertNotIn(embedder.REBUILD_SENTINEL, _read_bind()["spaces"])

    def test_agent_space_never_bound(self):
        embedder.embed("偏好", space="agent")
        self.assertEqual({"version": 1, "libs": {}, "spaces": {}}, _read_bind())


class TestBoundStrict(_BindCase):
    def _bind(self, space, backend, model, dims):
        data = {"version": 1, "libs": {},
                "spaces": {space: {"backend": backend, "model": model, "dims": dims,
                                   "lib": "zvec_vdb_sem_d%d" % dims}}}
        statestore.put_json("vdb_space_bind", data)

    def test_bound_space_ignores_global_switch(self):
        """全局切到 local 后，cloud 绑定的老空间仍走云端（免重建的核心契约）。"""
        self._bind("shared:exam", "cloud", "emb-test", 4)
        _make_model()
        _write_cfg(CFG)
        with _backend("local"), \
                mock.patch("pyext.upy.call_func", side_effect=AssertionError("绑定空间不应触本地")), \
                mock.patch("urllib.request.urlopen", side_effect=_cloud_ok(4)):
            out = embedder.embed("查询", space="shared:exam")
        self.assertEqual(4, len(out))

    def test_bound_local_uses_local_even_with_cloud_cfg(self):
        self._bind("webapp:x", "local", "bge-small-zh-v1.5", 512)
        _make_model()
        _write_cfg(CFG)
        with _backend("cloud"), \
                mock.patch("pyext.upy.call_func", side_effect=_local_ok()) as m, \
                mock.patch("urllib.request.urlopen", side_effect=AssertionError("不应触云端")):
            out = embedder.embed("查询", space="webapp:x")
        self.assertEqual(512, len(out))
        self.assertEqual(1, m.call_count)

    def test_bound_backend_unavailable_clear_error(self):
        """绑定 local 但模型被卸 → 清晰报错（含空间/后端/出路），不静默回落用错后端。"""
        self._bind("shared:exam", "local", "bge-small-zh-v1.5", 512)
        _write_cfg(CFG)  # 云端可用也不许静默切换
        with _backend("auto"), \
                mock.patch("urllib.request.urlopen", side_effect=AssertionError("不应触云端")):
            with self.assertRaises(RuntimeError) as cm:
                embedder.embed("查询", space="shared:exam")
        msg = str(cm.exception)
        self.assertIn("shared:exam", msg)
        self.assertIn("本地", msg)
        self.assertIn("重建", msg)

    def test_bound_dims_mismatch_clear_error(self):
        """绑定 1024 但云端实际产出 4 维 → 报错（防语义污染），不写不错。"""
        self._bind("shared:exam", "cloud", "emb-test", 1024)
        _write_cfg(CFG)
        with _backend("cloud"), mock.patch("urllib.request.urlopen", side_effect=_cloud_ok(4)):
            with self.assertRaises(RuntimeError) as cm:
                embedder.embed("查询", space="shared:exam")
        self.assertIn("维度", str(cm.exception))


class TestLegacyInfer(_BindCase):
    def test_infer_512_as_local(self):
        """老空间无绑定：桥探测返回 local/512 绑定（Kotlin 已持久化）→ 嵌入走本地。"""
        binding = json.dumps({"backend": "local", "model": "bge-small-zh-v1.5",
                              "dims": 512, "lib": "zvec_vdb_sem"})
        # Kotlin 侧推断后会持久化——假桥模拟：第一次探测时写文件
        def persist_binding(space):
            data = _read_bind()
            data["spaces"][space] = json.loads(binding)
            statestore.put_json("vdb_space_bind", data)
            return binding
        api = types.SimpleNamespace()
        api.spaceBinding = persist_binding
        _bridge.set_bridge(types.SimpleNamespace(vdb=api))
        _make_model()
        with _backend("auto"), mock.patch("pyext.upy.call_func", side_effect=_local_ok()):
            out = embedder.embed("老空间查询", space="shared:legacy")
        self.assertEqual(512, len(out))
        self.assertEqual("local", _read_bind()["spaces"]["shared:legacy"]["backend"])

    def test_infer_1024_as_cloud(self):
        binding = json.dumps({"backend": "cloud", "model": "emb-old",
                              "dims": 1024, "lib": "zvec_vdb_sem"})

        def persist_binding(space):
            data = _read_bind()
            data["spaces"][space] = json.loads(binding)
            statestore.put_json("vdb_space_bind", data)
            return binding
        api = types.SimpleNamespace()
        api.spaceBinding = persist_binding
        _bridge.set_bridge(types.SimpleNamespace(vdb=api))
        _write_cfg(dict(CFG, dims=1024))
        with _backend("auto"), mock.patch("urllib.request.urlopen", side_effect=_cloud_ok(1024)):
            out = embedder.embed("老空间查询", space="shared:legacy")
        self.assertEqual(1024, len(out))
        self.assertEqual("cloud", _read_bind()["spaces"]["shared:legacy"]["backend"])

    def test_probe_miss_negative_cached(self):
        """桥探测无老条目 → 不绑定；进程内负缓存，第二次嵌入不再问桥。"""
        calls = []
        api = types.SimpleNamespace()
        api.spaceBinding = lambda space: (calls.append(space), "")[1]
        _bridge.set_bridge(types.SimpleNamespace(vdb=api))
        _write_cfg(CFG)
        with _backend("cloud"), mock.patch("urllib.request.urlopen", side_effect=_cloud_ok()):
            embedder.embed("a", space="shared:new")
            embedder.embed("b", space="shared:new")
        self.assertEqual(["shared:new"], calls)  # 只探了一次（第二次嵌入已绑定，不再探测）

    def test_no_bridge_no_probe(self):
        """无桥（桌面/降级）→ 不推断不崩，走现行路由。"""
        _write_cfg(CFG)
        with _backend("cloud"), mock.patch("urllib.request.urlopen", side_effect=_cloud_ok()):
            out = embedder.embed("x", space="shared:y")
        self.assertEqual(4, len(out))


class TestRebindHelpers(_BindCase):
    def test_rebind_overwrites(self):
        embedder.rebind("shared:x", "cloud", "m1", 1024)
        b = embedder.space_binding("shared:x")
        self.assertEqual(("cloud", "m1", 1024, "zvec_vdb_sem_d1024"),
                         (b["backend"], b["model"], b["dims"], b["lib"]))
        embedder.rebind("shared:x", "local", "bge-small-zh-v1.5", 512)
        b = embedder.space_binding("shared:x")
        self.assertEqual(("local", 512), (b["backend"], b["dims"]))

    def test_unbind(self):
        embedder.rebind("shared:x", "cloud", "m1", 4)
        embedder.unbind("shared:x")
        self.assertIsNone(embedder.space_binding("shared:x"))

    def test_lib_for_dims(self):
        self.assertEqual("zvec_vdb_sem", embedder.lib_for_dims({"zvec_vdb_sem": 1024}, 1024))
        self.assertEqual("zvec_vdb_sem_d512", embedder.lib_for_dims({"zvec_vdb_sem": 1024}, 512))
        self.assertEqual("zvec_vdb_sem_d1024", embedder.lib_for_dims({}, 1024))


class TestRebuildSpace(_BindCase):
    def test_space_rebuild_moves_and_rebinds(self):
        """单空间重建：老库 1024 条目按当前默认（local 512）重嵌 → 搬入 d512 库、
        老库副本删除、绑定改写为 local/512；其它空间条目不动。"""
        from pyext import vdbrebuild
        entries = [{"pk": "p1", "space": "shared:exam", "kind": "knowledge",
                    "content": "政策甲", "meta": "", "hits": 2, "updated_at": 9,
                    "lib": "zvec_vdb_sem"},
                   {"pk": "q1", "space": "shared:other", "kind": "knowledge",
                    "content": "别动我", "meta": "", "hits": 0, "updated_at": 8,
                    "lib": "zvec_vdb_sem"}]
        api = self._install_bridge(scan_lib={"zvec_vdb_sem": list(entries)})
        _make_model()
        _bridge.set_extras({"vdb_space": "shared:exam"})
        self.addCleanup(lambda: _bridge.set_extras({}))
        with _backend("local"), mock.patch("pyext.upy.call_func", side_effect=_local_ok()):
            vdbrebuild.main()
        # 目标库拿到重嵌条目；老库只剩其它空间条目
        self.assertEqual(["p1"], [e["pk"] for e in api.store["zvec_vdb_sem_d512"]])
        self.assertEqual(["q1"], [e["pk"] for e in api.store["zvec_vdb_sem"]])
        b = embedder.space_binding("shared:exam")
        self.assertEqual(("local", 512, "zvec_vdb_sem_d512"), (b["backend"], b["dims"], b["lib"]))

    def test_space_rebuild_hash_direction_unbinds(self):
        """当前默认语义后端不可用 → 条目哈希重嵌搬主库、摘除绑定（下次语义写入重绑）。"""
        from pyext import vdbrebuild
        entries = [{"pk": "p1", "space": "shared:exam", "kind": "knowledge",
                    "content": "政策甲", "meta": "", "hits": 0, "updated_at": 9,
                    "lib": "zvec_vdb_sem"}]
        api = self._install_bridge(scan_lib={"zvec_vdb_sem": list(entries)})
        embedder.rebind("shared:exam", "cloud", "emb-old", 1024)
        _bridge.set_extras({"vdb_space": "shared:exam"})
        self.addCleanup(lambda: _bridge.set_extras({}))
        with _backend("cloud"):  # 云端未配置完整 → 哈希方向
            vdbrebuild.main()
        self.assertEqual(["p1"], [e["pk"] for e in api.store["zvec_vdb"]])
        self.assertEqual([], api.store["zvec_vdb_sem"])
        self.assertIsNone(embedder.space_binding("shared:exam"))

    def test_space_rebuild_empty_space_unbinds(self):
        from pyext import vdbrebuild
        self._install_bridge(scan_lib={})
        embedder.rebind("shared:empty", "cloud", "m", 1024)
        _bridge.set_extras({"vdb_space": "shared:empty"})
        self.addCleanup(lambda: _bridge.set_extras({}))
        vdbrebuild.main()
        self.assertIsNone(embedder.space_binding("shared:empty"))


if __name__ == "__main__":
    unittest.main()

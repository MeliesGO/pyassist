# test_geofence_event_contract.py —— 地理围栏事件契约（双端）对拍。
# 向量：tools/tests/vectors/geofence_event.json；对拍 Kotlin 侧
# EventConfig（config 字段名/事件值）与 GeoFenceMonitor（extras 键名/迁移取值）源码，漂移即红。
import json
import os
import unittest

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
VECTORS = os.path.join(os.path.dirname(__file__), "vectors", "geofence_event.json")
EVENT_CONFIG = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                            "trigger", "event", "EventConfig.kt")
MONITOR = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                       "trigger", "geofence", "GeoFenceMonitor.kt")
STATE_MACHINE = os.path.join(ROOT, "app", "src", "main", "java", "com", "pyassist",
                             "trigger", "geofence", "GeoFenceStateMachine.kt")


class TestGeofenceEventVector(unittest.TestCase):
    """契约向量形态 + Kotlin 源码对拍。"""

    @classmethod
    def setUpClass(cls):
        with open(VECTORS, encoding="utf-8") as f:
            cls.vec = json.load(f)

    def test_vector_well_formed(self):
        self.assertEqual("geofence", self.vec["event"])
        # config 字段全集（圆心/半径/迁移方向/停留秒）
        for k in ("event", "lat", "lng", "radius_m", "transition", "dwell_sec"):
            self.assertIn(k, self.vec["config_fields"])
        # extras 键全集（触发来源/事件名/迁移方向/围栏参数/实测点/距离）
        keys = self.vec["extras_keys"]
        for k in ("trigger", "event", "transition",
                  "fence_lat", "fence_lng", "fence_radius_m",
                  "lat", "lng", "accuracy", "distance_m"):
            self.assertIn(k, keys)
        # 迁移取值：enter/exit 为产出值，both 为 config 过滤值
        self.assertEqual(["enter", "exit", "both"], self.vec["transition_values"])

    def test_event_config_source_matches_vector(self):
        src = open(EVENT_CONFIG, encoding="utf-8").read()
        # 事件值与向量一致
        self.assertIn('GEOFENCE = "%s"' % self.vec["event"], src)
        # config 字段名（序列化键）与向量一致
        self.assertIn('val lat: Double', src)
        self.assertIn('val lng: Double', src)
        self.assertIn('@SerialName("%s") val radiusM: Int' % self.vec["config_fields"]["radius_m"], src)
        self.assertIn('val transition: String', src)
        self.assertIn('@SerialName("%s") val dwellSec: Int' % self.vec["config_fields"]["dwell_sec"], src)

    def test_monitor_source_matches_vector(self):
        src = open(MONITOR, encoding="utf-8").read()
        # extras 键常量值与向量逐一相等（KEY_* 常量 → 向量键名）
        const_map = {
            "transition": "KEY_TRANSITION",
            "fence_lat": "KEY_FENCE_LAT",
            "fence_lng": "KEY_FENCE_LNG",
            "fence_radius_m": "KEY_FENCE_RADIUS_M",
            "lat": "KEY_LAT",
            "lng": "KEY_LNG",
            "accuracy": "KEY_ACCURACY",
            "distance_m": "KEY_DISTANCE_M",
        }
        for key, const in const_map.items():
            self.assertEqual(key, self.vec["extras_keys"][key])
            self.assertIn('%s = "%s"' % (const, key), src)
        # 派发走 EVENT 通道且事件名与向量一致（脚本侧 intent_extra()["event"] == "geofence"）
        self.assertIn("EventTriggerDispatcher.KEY_EVENT to EventConfig.GEOFENCE", src)
        # 禁用 GMS 的硬约束：不引入 play-services，距离用框架 Location.distanceTo
        self.assertIn("PASSIVE_PROVIDER", src)
        self.assertIn("distanceTo", src)
        self.assertNotIn("com.google.android.gms", src)

    def test_state_machine_source_matches_vector(self):
        src = open(STATE_MACHINE, encoding="utf-8").read()
        # 迁移取值常量与向量一致
        self.assertIn('TRANSITION_ENTER = "enter"', src)
        self.assertIn('TRANSITION_EXIT = "exit"', src)
        self.assertIn('TRANSITION_BOTH = "both"', src)


if __name__ == "__main__":
    unittest.main()

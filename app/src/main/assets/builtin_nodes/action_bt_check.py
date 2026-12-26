"""蓝牙连接检查节点（通用）。
检查蓝牙音频设备是否已连接（经 pyext.bt → Kotlin BtApi，Python→Kotlin）。
可用于任何需要判断蓝牙状态的工作流。
"""


def _connected_audio_devices(check_type):
    """按 check_type 过滤当前已连接的蓝牙音频设备。

    check_type: any=A2DP 或 HEADSET（SCO 电话音频）；a2dp=仅媒体音频；sco=仅电话音频。
    GATT 连接（手环等）不算音频设备，不计入。
    """
    from pyext import bt
    devices = bt.connected()  # [{"name","mac","profile","battery"}]，无权限/无连接返回 []
    if check_type == "a2dp":
        profiles = {"A2DP"}
    elif check_type == "sco":
        profiles = {"HEADSET"}
    else:
        profiles = {"A2DP", "HEADSET"}
    return [d for d in devices if d.get("profile") in profiles]


def run(inputs, config, ctx):
    """检查蓝牙连接状态。

    inputs: 无
    config:
        check_type: 检查类型（any/a2dp/sco），默认 any
    outputs:
        connected: 是否已连接（bool）
        device_count: 已连接音频设备数
        devices: 已连接设备名列表
    """
    check_type = config.get("check_type", "any")

    try:
        matched = _connected_audio_devices(check_type)
        names = [d.get("name") or d.get("mac", "?") for d in matched]
        ctx.log(f"蓝牙检查({check_type}): {len(matched)} 个设备 {names}")
        return {
            "connected": bool(matched),
            "device_count": len(matched),
            "devices": names,
        }
    except Exception as e:
        # 无蓝牙权限/系统服务异常：按未连接处理并记日志，不炸工作流
        ctx.log(f"蓝牙检查失败: {e}")
        return {
            "connected": False,
            "device_count": 0,
            "devices": [],
        }

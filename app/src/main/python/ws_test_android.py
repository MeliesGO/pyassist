"""Android 端 WS 测试脚本：调用桌面端 ws_test 并观察实时输出。
在 Android Python 环境中运行（Chaquopy），通过 pyassist._bridge.get_bridge().remote 调用。
"""
from pyassist import _bridge

remote = _bridge.get_bridge().remote

print("=== Android WS 测试 ===")

# 检查连接状态
print(f"WS 已连接: {remote.wsIsConnected()}")

# 调用桌面端 ws_test 脚本
print("调用桌面端 ws_test...")
result = remote.wsCall("Desktop", "ws_test", '{"test_from": "android"}')
print(f"调用结果: {result}")

# 等几秒让脚本执行
import time
time.sleep(3)

# 发送输入到运行中的脚本
print("发送输入...")
# 注意: logId 需要从 WS 事件流获取，这里用 0 做示例
# 实际使用时 logId 来自 statusEvents 中的 "RUNNING" 事件
# remote.wsSendInput(logId, "Android 用户")

print("=== 测试结束 ===")

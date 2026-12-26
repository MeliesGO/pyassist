"""定时触发器节点：返回触发信号和时间戳。"""
import time


def run(inputs, config, ctx):
    return {
        "trigger": True,
        "timestamp": int(time.time() * 1000)
    }

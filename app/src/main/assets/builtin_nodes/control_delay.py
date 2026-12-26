"""延时节点（控制流专用）。"""
import time

def run(inputs, config, ctx):
    ms = int(inputs.get("ms", config.get("ms", 1000)))
    seconds = ms / 1000.0
    ctx.log(f"延时 {ms}ms")
    time.sleep(seconds)
    return {"trigger": True, "delayed_ms": ms}

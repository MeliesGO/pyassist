"""延时等待节点。"""
import time

def run(inputs, config, ctx):
    seconds = float(inputs.get("seconds", config.get("seconds", 1)))
    ctx.log(f"等待 {seconds} 秒")
    time.sleep(seconds)
    return {"waited": seconds}

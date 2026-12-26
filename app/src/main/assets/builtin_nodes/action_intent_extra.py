"""获取触发上下文节点。
从工作流变量 _trigger_extras 读取触发器传入的参数。
如果在脚本执行环境中，也尝试从 pyassist.intent_extra() 读取。
"""

def run(inputs, config, ctx):
    key = inputs.get("key", config.get("key", ""))

    # 从工作流变量读取触发器 extras
    extras = ctx.get_var("_trigger_extras", {})
    if isinstance(extras, str):
        import json
        try:
            extras = json.loads(extras)
        except Exception:
            extras = {}

    # 如果工作流变量中没有，尝试从 pyassist 读取
    if not extras:
        try:
            from pyassist import intent_extra
            extras = intent_extra()
        except Exception:
            pass

    if not extras:
        extras = {}

    if key:
        return {"value": extras.get(key), "key": key, "all": extras}
    return {"extras": extras}

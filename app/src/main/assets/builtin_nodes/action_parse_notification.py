"""通知解析节点（通用）。
从触发器 extras 中解析通知信息，输出结构化数据。
适用于任何需要处理通知的工作流。
"""

def run(inputs, config, ctx):
    """解析通知 extras。

    inputs:
        extras: 触发器 extras 字典
    outputs:
        title: 通知标题
        text: 通知正文
        package: 来源应用包名
        app_name: 来源应用名（需配置映射）
    """
    extras = inputs.get("extras", {})
    if isinstance(extras, str):
        import json
        try:
            extras = json.loads(extras)
        except Exception:
            extras = {}

    title = extras.get("title", "").strip()
    text = extras.get("text", "").strip()
    package = extras.get("package", "")
    post_time = extras.get("postTime", "")

    # 应用名映射（可扩展）
    app_names = {
        "com.tencent.mm": "微信",
        "com.tencent.mobileqq": "QQ",
        "com.alibaba.android.rimet": "钉钉",
        "com.ss.android.lark": "飞书",
    }
    app_name = app_names.get(package, package)

    return {
        "title": title,
        "text": text,
        "package": package,
        "app_name": app_name,
        "post_time": post_time,
        "has_content": bool(title or text)
    }

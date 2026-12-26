"""HTTP 请求节点：发送 HTTP 请求并返回响应。"""
import json

import requests


def _bool(v, default=False):
    """配置布尔兼容：画布属性面板写字符串 "true"/"false"，模板/API 写真布尔。"""
    if v is None:
        return default
    if isinstance(v, bool):
        return v
    return str(v).strip().lower() in ("true", "1", "yes", "on")


def _num(v, default):
    """配置数字兼容：面板写字符串，引擎传数字。"""
    try:
        return float(v)
    except (TypeError, ValueError):
        return default


def run(inputs, config, ctx):
    url = inputs.get("url", "")
    if not url:
        return {"status_code": 0, "body": "URL 为空", "headers": {}}

    method = str(inputs.get("method", "GET")).upper()
    headers = inputs.get("headers") or {}
    if isinstance(headers, str):
        # 连线/transform 传入的 headers 常是 JSON 字符串
        try:
            headers = json.loads(headers)
        except ValueError:
            headers = {}
    body = inputs.get("body")
    timeout = _num(config.get("timeout", 10), 10)
    follow_redirect = _bool(config.get("follow_redirect"), True)

    resp = requests.request(
        method, url,
        headers=headers,
        data=body,
        timeout=timeout,
        allow_redirects=follow_redirect
    )
    return {
        "status_code": resp.status_code,
        "body": resp.text[:10000],
        "headers": dict(resp.headers),
    }

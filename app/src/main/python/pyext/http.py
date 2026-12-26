# pyext/http.py —— requests 封装：默认超时 + 失败指数退避重试 + 流式下载
import os
import time

import requests


def _request(method, url, retries, timeout, **kw):
    """发请求：默认超时 timeout 秒；失败重试 retries 次（退避 1s/2s/...），最终失败抛最后一次异常"""
    kw.setdefault("timeout", timeout)
    last_exc = None
    for attempt in range(retries + 1):
        try:
            return requests.request(method, url, **kw)
        except requests.RequestException as e:
            last_exc = e
            if attempt < retries:
                time.sleep(2 ** attempt)
    raise last_exc


def get(url, retries=2, timeout=10, **kw):
    """GET，返回 requests.Response；其余 kwargs 原样透传 requests"""
    return _request("GET", url, retries, timeout, **kw)


def post(url, retries=2, timeout=10, **kw):
    """POST，返回 requests.Response；其余 kwargs 原样透传 requests"""
    return _request("POST", url, retries, timeout, **kw)


def download(url, path, timeout=30):
    """流式下载到 workspace 相对路径，返回绝对路径；HTTP 错误/网络失败抛异常"""
    with _request("GET", url, 0, timeout, stream=True) as r:
        r.raise_for_status()
        with open(path, "wb") as f:
            for chunk in r.iter_content(chunk_size=8192):
                f.write(chunk)
    return os.path.abspath(path)

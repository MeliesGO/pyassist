# pyext/fileops.py —— 文件操作：读/写/复制/删除/列目录/判断存在
# 工作目录是 workspace（files/workspace），相对路径从这里开始
import os
import shutil

_HOME = os.environ.get("HOME", ".")


def _resolve(path):
    """相对路径 → 绝对路径（基于 workspace）"""
    if os.path.isabs(path):
        return path
    return os.path.join(_HOME, path)


def exists(path):
    """文件/目录是否存在"""
    return os.path.exists(_resolve(path))


def is_file(path):
    """是否是文件"""
    return os.path.isfile(_resolve(path))


def is_dir(path):
    """是否是目录"""
    return os.path.isdir(_resolve(path))


def read(path, encoding="utf-8"):
    """读取文本文件内容；不存在返回 None"""
    p = _resolve(path)
    if not os.path.exists(p):
        return None
    try:
        with open(p, "r", encoding=encoding) as f:
            return f.read()
    except Exception as e:
        return None


def read_bytes(path):
    """读取二进制文件内容（bytes）；不存在返回 None"""
    p = _resolve(path)
    if not os.path.exists(p):
        return None
    try:
        with open(p, "rb") as f:
            return f.read()
    except Exception:
        return None


def write(path, content, encoding="utf-8", append=False):
    """写入文本文件；append=True 追加模式"""
    p = _resolve(path)
    os.makedirs(os.path.dirname(p) or ".", exist_ok=True)
    mode = "a" if append else "w"
    try:
        with open(p, mode, encoding=encoding) as f:
            f.write(content)
        return True
    except Exception:
        return False


def write_bytes(path, content):
    """写入二进制文件"""
    p = _resolve(path)
    os.makedirs(os.path.dirname(p) or ".", exist_ok=True)
    try:
        with open(p, "wb") as f:
            f.write(content)
        return True
    except Exception:
        return False


def delete(path):
    """删除文件；不存在返回 True（幂等）"""
    p = _resolve(path)
    if not os.path.exists(p):
        return True
    try:
        if os.path.isfile(p):
            os.remove(p)
        elif os.path.isdir(p):
            shutil.rmtree(p)
        return True
    except Exception:
        return False


def copy(src, dst):
    """复制文件或目录"""
    s, d = _resolve(src), _resolve(dst)
    try:
        os.makedirs(os.path.dirname(d) or ".", exist_ok=True)
        if os.path.isfile(s):
            shutil.copy2(s, d)
        elif os.path.isdir(s):
            shutil.copytree(s, d)
        return True
    except Exception:
        return False


def move(src, dst):
    """移动/重命名文件或目录"""
    s, d = _resolve(src), _resolve(dst)
    try:
        os.makedirs(os.path.dirname(d) or ".", exist_ok=True)
        shutil.move(s, d)
        return True
    except Exception:
        return False


def mkdir(path):
    """创建目录（递归）"""
    try:
        os.makedirs(_resolve(path), exist_ok=True)
        return True
    except Exception:
        return False


def list_dir(path=".", pattern=None):
    """列出目录内容；pattern 可选通配符（如 "*.py"）；返回 [{"name":..., "is_dir":..., "size":...}]"""
    p = _resolve(path)
    if not os.path.isdir(p):
        return []
    try:
        entries = []
        for name in os.listdir(p):
            if pattern:
                import fnmatch
                if not fnmatch.fnmatch(name, pattern):
                    continue
            full = os.path.join(p, name)
            entries.append({
                "name": name,
                "is_dir": os.path.isdir(full),
                "size": os.path.getsize(full) if os.path.isfile(full) else 0
            })
        return sorted(entries, key=lambda e: (not e["is_dir"], e["name"].lower()))
    except Exception:
        return []


def size(path):
    """文件大小（字节）；不存在返回 -1"""
    p = _resolve(path)
    try:
        return os.path.getsize(p)
    except Exception:
        return -1


def mtime(path):
    """文件最后修改时间（epoch 秒）；不存在返回 -1"""
    p = _resolve(path)
    try:
        return os.path.getmtime(p)
    except Exception:
        return -1

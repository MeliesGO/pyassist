# pyext/codecheck.py —— 生成代码静态校验（施工方案 E6）：compile 之后、运行之前拦截 API 幻觉。
# 调用方向：Python 内部模块（codegen._parse_output、agent create_script/update_script 工具接入）。
# 只做「确定性可判」的检查：pyassist/pyext 的 import 目标存在性、函数被当模块用的属性误用。
# 第三方裸 import 不拦——依赖自动安装（pyfiglet 场景）是合法路径，装不上由运行期保障兜底。
import ast

_PYASSIST_SUBMODULES = {"voice", "panel", "node"}  # from pyassist import X 合法的子模块名


def _pyassist_names():
    """pyassist 顶层可导入名（函数/类 + 子模块）。"""
    import pyassist
    names = {n for n in dir(pyassist) if not n.startswith("_")}
    return names | _PYASSIST_SUBMODULES


def _pyext_names():
    """pyext 模块名集合（与 apiinfo 同源：目录扫描 + 设备端静态清单兜底）。"""
    from . import apiinfo
    return apiinfo.pyext_module_names()


def _resolve(module_path):
    import importlib
    try:
        return importlib.import_module(module_path)
    except Exception:
        return None


def validate(code):
    """静态校验，返回错误列表（带行号、可直接回喂 LLM）；空列表 = 通过。"""
    try:
        tree = ast.parse(code or "")
    except SyntaxError as e:
        return ["第%s行语法错误：%s" % (e.lineno, e.msg)]
    pa = _pyassist_names()
    px = _pyext_names()
    errors = []
    for node in ast.walk(tree):
        if isinstance(node, ast.ImportFrom) and node.module:
            root = node.module.split(".")[0]
            if root == "pyassist":
                mod = _resolve(node.module)
                if mod is None:
                    errors.append("第%d行：pyassist 没有「%s」这个子模块" % (node.lineno, node.module))
                    continue
                extra = _PYASSIST_SUBMODULES if node.module == "pyassist" else set()
                for alias in node.names:
                    if alias.name == "*":
                        continue
                    if not hasattr(mod, alias.name) and alias.name not in extra:
                        errors.append("第%d行：%s 没有「%s」可导入" % (node.lineno, node.module, alias.name))
            elif root == "pyext":
                if _resolve(node.module) is None:
                    errors.append("第%d行：pyext 没有「%s」这个模块" % (node.lineno, node.module))
                elif node.module == "pyext":
                    for alias in node.names:
                        if alias.name != "*" and alias.name not in px:
                            errors.append("第%d行：pyext 没有「%s」这个模块" % (node.lineno, alias.name))
        elif isinstance(node, ast.Import):
            for alias in node.names:
                top = alias.name.split(".")[0]
                if top in pa:
                    errors.append("第%d行：「import %s」写法错误，应为「from pyassist import %s」" % (node.lineno, alias.name, top))
                elif top in px:
                    errors.append("第%d行：「import %s」写法错误，应为「from pyext import %s」" % (node.lineno, alias.name, top))
        elif isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute):
            fv = node.func.value
            if isinstance(fv, ast.Name) and fv.id in ("notify", "toast", "intent_extra"):
                errors.append("第%d行：「%s」是函数不是模块，不能 .%s(...)；直接调用 %s(...)" % (
                    node.lineno, fv.id, node.func.attr, fv.id))
    return errors

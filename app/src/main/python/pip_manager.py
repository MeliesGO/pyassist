# pip_manager.py —— 运行时安装 Python 包：纯 Python 包走 PyPI；含 C 扩展的包
# 自动改用 Chaquopy 官方 Android 预编译 wheel 仓库（chaquo.com/pypi-13.1）重试。
import pip
import os
import platform

# Chaquopy 构建期 pip 使用的官方 Android wheel 仓库（与 build.gradle 同源）
CHAQUO_INDEX = "https://chaquo.com/pypi-13.1"


def _android_platform_tag():
    """把 platform.machine() 映射成 Chaquopy wheel 的 android ABI 标签。"""
    m = platform.machine().lower()
    if m in ("aarch64", "arm64"):
        return "android_21_arm64_v8a"
    if m.startswith("arm"):
        return "android_21_armeabi_v7a"
    if m == "x86_64":
        return "android_21_x86_64"
    return "android_21_arm64_v8a"  # 兜底，安装失败会给出明确错误

def _pip_main():
    # ⚠️ 偏离文档（Step 6）：pip.main 在 pip>=21 已移除，现代 pip 入口在 pip._internal.cli.main
    try:
        return pip.main
    except AttributeError:
        from pip._internal.cli.main import main
        return main

def _patch_pip_metadata_scan():
    # ⚠️ 文档外决策（Step 6）：Chaquopy 的 meta_path 导入器会为 .imy 资产里的 dist-info
    # 返回 AssetPath 类型的 info_location（没有 pathlib 接口），pip 24 扫描已装包时在
    # info_location.parent 处 AttributeError。把这类 dist 的 info_location 置 None：
    # pip 对预装包只读名称/版本做“已安装”判断，不读路径，不受影响。
    from pip._internal.metadata.importlib import _envs
    _orig_find_impl = _envs._DistributionFinder._find_impl
    def _find_impl_safe(self, location):
        for dist, info_location in _orig_find_impl(self, location):
            if info_location is not None and not hasattr(info_location, "parent"):
                info_location = None
            yield dist, info_location
    _envs._DistributionFinder._find_impl = _find_impl_safe

# ─── 依赖自动扫描（执行前保障：所有执行路径经 runner.run_script 统一受益） ───

# import 名 → pip 包名映射（常见不一致；未列出的按同名处理）
IMPORT_TO_PKG = {
    "PIL": "Pillow", "yaml": "PyYAML", "cv2": "opencv-python", "bs4": "beautifulsoup4",
    "sklearn": "scikit-learn", "Crypto": "pycryptodome", "dateutil": "python-dateutil",
    "fitz": "PyMuPDF", "magic": "python-magic", "usb": "pyusb", "serial": "pyserial",
    "dotenv": "python-dotenv", "jose": "python-jose", "ldap": "python-ldap",
}

# 项目内模块（非 pip 包，不参与扫描）
PROJECT_MODS = {
    "pyassist", "pyext", "runner", "pip_manager", "workflow_runner", "cron_helper",
    "bootstrap", "importer", "openai_llm", "mimo_llm", "mimo_tts", "ollama_llm", "codegen", "agent",
}


def scan_imports(code):
    """扫描代码顶级 import 名，过滤标准库与项目内模块，返回排序后的缺失候选名列表。"""
    import re
    import sys
    tops = set()
    for m in re.finditer(r"^\s*(?:import|from)\s+([A-Za-z_]\w*)", code or "", re.M):
        tops.add(m.group(1))
    stdlib = set(getattr(sys, "stdlib_module_names", ()))
    return sorted(tops - stdlib - PROJECT_MODS)


def can_import(name):
    """尝试导入验证（覆盖预装+运行时安装的全部来源；比扫目录准）。"""
    import importlib
    try:
        importlib.import_module(name)
        return True
    except Exception:
        return False


def ensure_imports_for_file(script_path, on_stage=None):
    """执行前依赖保障：扫描脚本 import，缺的自动 pip install 并验证。
    返回 (ok, installed_list, failed_list)；failed 元素带 error+hint（手动建议）。"""
    try:
        with open(script_path, encoding="utf-8") as f:
            code = f.read()
    except Exception:
        return True, [], []  # 读不了不阻塞执行

    installed, failed = [], []
    script_dir = os.path.dirname(os.path.abspath(script_path))
    for imp in scan_imports(code):
        # 同目录模块（多文件脚本/容器内 import cards 等）本地满足，不经 pip——
        # 防误装同名 PyPI 包（血泪：import cards 曾装上 PyPI 的 cards 2.0.0 遮蔽容器 cards.py）
        if os.path.isfile(os.path.join(script_dir, imp + ".py")) or \
                os.path.isfile(os.path.join(script_dir, imp, "__init__.py")):
            continue
        if can_import(imp):
            continue
        pkg = IMPORT_TO_PKG.get(imp, imp)
        if on_stage:
            on_stage("正在安装依赖包 %s" % pkg)
        ok, msg = install(pkg, _pylibs_target())
        if ok and can_import(imp):
            installed.append(pkg)
        else:
            # pip 失败详情必须留进脚本日志（此前只在 failed 列表里，日志只见裸 traceback 无法定位）
            print("[runner] ⚠️ 依赖 %s 安装失败，pip 输出尾部：%s" % (pkg, (msg or "未知错误")[-400:]))
            hint = ("「%s」可能含 C 扩展：纯 Python 包才能在线装；主流库（numpy/pandas 等）会自动用 "
                    "Chaquopy 预编译版，其他需改 build.gradle 预装重打包。手动安装：工具 → 包管理 → 输入 %s"
                    % (pkg, pkg))
            failed.append({"import": imp, "package": pkg, "error": (msg or "未知错误")[-300:], "hint": hint})
    return (not failed), installed, failed


def _pylibs_target():
    """pylibs 目录路径（运行时装包目标）。"""
    import sys
    for p in sys.path:
        if os.path.basename(p.rstrip("/")) == "pylibs":
            return p
    return os.path.join(os.environ.get("HOME", "."), "pylibs")


def _read_mirror():
    """读镜像源配置（HOME/pip_index_url.txt，由包管理设置写入；空=PyPI 官方）。所有调用方共享。"""
    try:
        path = os.path.join(os.environ.get("HOME", "."), "pip_index_url.txt")
        with open(path, encoding="utf-8") as f:
            return f.read().strip()
    except Exception:
        return ""


def install(package, target_dir):
    """Kotlin 调用。安装到 target_dir，返回 (ok, message)。

    两阶段安装：
    1. 常规 pip install（PyPI + Chaquopy 索引），纯 Python 包在这里成功；
    2. 失败后按本机 ABI 指定 --platform android_21_* 并 --only-binary :all: 重试，
       让 pip 接受 Chaquopy 官方预编译的 Android 原生 wheel（numpy/pandas 等）。
    """
    os.makedirs(target_dir, exist_ok=True)
    import io
    # ⚠️ 偏离文档（Step 6）：bootstrap 把 stdout/stderr 重定向到了日志回调，pip 的输出会被丢弃，
    # 失败时只剩 "exit code: 1" 无法定位问题。安装期间用线程局部捕获（不替换全局 sys.stdout/
    # stderr，避免并发任务输出互相串台）截获进缓冲区，取末尾几行作为 message。
    from bootstrap import capture_output
    buf = io.StringIO()
    try:
        with capture_output(buf):
            _patch_pip_metadata_scan()
            # --disable-pip-version-check：版本自检会 fork 子进程跑 sys.executable，
            # 在 Android 上没有可用的 python 可执行文件，白白拖慢甚至卡住安装（⚠️ 文档外决策）
            base_args = ["install", "--target", target_dir, "--no-compile", "--quiet",
                         "--disable-pip-version-check", "--timeout", "30",
                         "--extra-index-url", CHAQUO_INDEX]
            # 镜像源（国内加速）：配置了就用 -i 替换默认 PyPI 源（Chaquo 索引作为 extra 保留）
            mirror = _read_mirror()
            if mirror:
                base_args += ["-i", mirror]
                buf.write("[pip_manager] 使用镜像源：%s\n" % mirror)
            code = _pip_main()(base_args + [package])
            if code != 0:
                # 阶段 2：原生 wheel 重试（--platform 要求 --only-binary）
                buf.write(f"\n[pip_manager] 常规安装失败（exit {code}），尝试 Chaquopy 原生 wheel…\n")
                code = _pip_main()(base_args + [
                    "--only-binary", ":all:",
                    "--platform", _android_platform_tag(),
                    package])
        lines = [l for l in buf.getvalue().replace("\r", "\n").splitlines() if l.strip()]
        tail = "\n".join(lines[-5:])
        if code == 0:
            return True, tail.splitlines()[-1] if tail else "OK"
        return False, f"exit code: {code}\n{tail}"
    except Exception as e:
        return False, str(e)

def list_runtime(target_dir):
    """扫描 target_dir 的 *.dist-info 目录，返回 [(name, version), ...]"""
    import glob, json
    out = []
    for meta in glob.glob(os.path.join(target_dir, "*.dist-info", "METADATA")):
        name = version = ""
        with open(meta, encoding="utf-8", errors="ignore") as f:
            for line in f:
                if line.startswith("Name: "): name = line[6:].strip()
                elif line.startswith("Version: "): version = line[9:].strip()
                if name and version: break
        if name: out.append({"name": name, "version": version})
    return json.dumps(out)

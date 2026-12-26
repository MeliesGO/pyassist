package com.pyassist.data

/**
 * Ubuntu 常驻 Python worker（upy）纯逻辑层：协议端口、worker 脚本落点、
 * 本地 embedding 模型（bge-small-zh-v1.5 ONNX）下载常量与安装命令。无 Android 依赖，JVM 单测直测。
 * worker 脚本本体在 assets/upy/upy_worker.py（[WORKER_ASSET]），安装时写入 rootfs。
 */
object UpyWorkerCore {

    /** worker 监听端口（proot 不隔离网络命名空间，host 127.0.0.1 直达——UbuntuMcpProxy 同款既有事实）。 */
    const val WORKER_PORT = 8899

    /** worker 脚本在 APK assets 内的路径（UpyWorkerManager 安装时拷入 rootfs）。 */
    const val WORKER_ASSET = "upy/upy_worker.py"

    /** worker 脚本在 rootfs 内的落点（相对 rootfs 根）。 */
    const val WORKER_SCRIPT_REL = "root/upy_worker.py"

    /** supervisor 模块在 APK assets 内的路径（v1.1 起随 worker 一并安装；worker 同目录 import）。 */
    const val SUPERVISOR_ASSET = "upy/upy_supervisor.py"

    /** supervisor 模块在 rootfs 内的落点（相对 rootfs 根，与 worker 同目录才能 import）。 */
    const val SUPERVISOR_SCRIPT_REL = "root/upy_supervisor.py"

    /** worker 启动命令（proot 内）。 */
    const val WORKER_START_CMD = "python3 /root/upy_worker.py"

    /** 健康检查端点（GET，200 即就绪）。 */
    const val HEALTH_URL = "http://127.0.0.1:$WORKER_PORT/health"

    /** ensureWorker 健康轮询总预算（proot 冷起 + python 解释器初始化实测秒级，30s 充裕）。 */
    const val HEALTH_BUDGET_MS = 30_000L

    /** onnxruntime 安装命令（noble 是 PEP 668 externally-managed，容器内 --break-system-packages 可接受；
     *  aarch64 manylinux wheel 存在性 2026-09-17 经 pypi.org/pypi/onnxruntime/json 实证，cp312 对应 noble python3.12）。 */
    const val ONNX_INSTALL_CMD = "pip3 install --break-system-packages onnxruntime"

    // ─── bge-small-zh-v1.5 ONNX 模型常量（2026-09-17 hf-mirror 实证：Xenova 导出单文件 onnx，无外部 data） ───

    /** 模型+tokenizer 在 rootfs 内的目录（相对 rootfs 根）。 */
    const val MODEL_DIR_REL = "root/models/bge-small-zh-v1.5"

    /** bge-small-zh-v1.5 fp32 ONNX（Xenova 导出，BAAI 官方仓无 onnx 文件；x-linked-size 实证 94,851,877 字节）。 */
    const val MODEL_URL =
        "https://hf-mirror.com/Xenova/bge-small-zh-v1.5/resolve/main/onnx/model.onnx"
    const val MODEL_FILE = "model.onnx"
    const val MODEL_SIZE = 94851877L

    /** 配套 tokenizer.json（vocab 内嵌，纯 Python WordPiece 直接消费；实证 439,125 字节）。 */
    const val TOKENIZER_URL =
        "https://hf-mirror.com/Xenova/bge-small-zh-v1.5/resolve/main/tokenizer.json"
    const val TOKENIZER_FILE = "tokenizer.json"
    const val TOKENIZER_SIZE = 439125L

    /** 本地产出向量维度（bge-small-zh hidden=512；embedder 语义库 dims 判定用）。 */
    const val LOCAL_EMBED_DIMS = 512

    /** worker 脚本内容是否需要（重）写入：落点缺失或内容漂移（App 升级带新版脚本时覆盖）。 */
    fun needsScriptWrite(current: String?, asset: String): Boolean = current != asset
}

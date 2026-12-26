package com.pyassist.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Docker 镜像拉取管线（Android 粘合层，Phase1）：proot Ubuntu 内 `skopeo --override-arch arm64 copy`
 * + `skopeo inspect --config`（取镜像配置）+ `umoci unpack` 解出完整 rootfs，
 * 落 `ubuntuDir/docker/<safeName>/`（oci/ + bundle/rootfs + image.json 元信息）；
 * Docker Hub 名字逐镜像源回退（[DockerImageCore.REGISTRY_MIRRORS]，直连 docker.io 被 DNS 污染不放）。
 * 首用自检 skopeo/umoci，缺则 apt install（USTC 镜像已在环境安装时配好）。
 * 纯逻辑（名称规范化/config 解析/消毒）在 [DockerImageCore]（JVM 可测）；本类只做 IO 粘合。
 * 一切 suspend 函数均在 Dispatchers.IO 执行。
 */
@Singleton
class DockerImageManager @Inject constructor(
    private val env: UbuntuEnvManager
) {
    /** 镜像存储根（宿主侧；proot 内经 extraBinds 挂到 [DockerImageCore.GUEST_DOCKER_DIR]）。 */
    val dockerDir: File get() = File(env.ubuntuDir, "docker")

    /** 已拉取镜像列表行（元信息 + 磁盘占用）。 */
    data class PulledImageEntry(val meta: DockerImageCore.PulledImage, val sizeBytes: Long)

    /** 「探测配置」预览结果：实际命中的完整引用 + 解析出的镜像配置。 */
    data class ProbeResult(val ref: String, val config: DockerImageCore.ImageConfig)

    fun imageDir(safeName: String): File = File(dockerDir, safeName)

    /** 镜像运行 rootfs（umoci unpack 产物 bundle/rootfs；DockerRuntime 顶层 proot 直挂）。 */
    fun bundleRootfs(safeName: String): File = File(imageDir(safeName), "bundle/rootfs")

    /** 镜像已拉取解包（rootfs 目录在）。 */
    fun imagePulled(safeName: String): Boolean = bundleRootfs(safeName).isDirectory

    /** 读镜像元信息（缺失/损坏 → null）。 */
    fun loadMeta(safeName: String): DockerImageCore.PulledImage? = runCatching {
        DockerImageCore.parseImageMeta(File(imageDir(safeName), "image.json").readText())
    }.getOrNull()

    // ─── 工具链自检 ───

    /** skopeo/umoci 自检；缺失先 apt install 再复核。返回 false=不可用（原因已进 [onLog]）。 */
    suspend fun ensureTools(onLog: (String) -> Unit): Boolean = withContext(Dispatchers.IO) {
        if (!env.isReady()) {
            onLog("Ubuntu 环境未安装——请先到「设置 → 运行环境」一键安装")
            return@withContext false
        }
        val check = env.runCommand(
            "command -v skopeo && command -v umoci && skopeo --version",
            DockerImageCore.TOOL_CHECK_TIMEOUT_MS
        ) { }
        if (check == 0) return@withContext true
        onLog("安装 skopeo + umoci（apt，首次拉取一次性）…")
        val code = env.runCommand(
            "apt-get update && apt-get install -y skopeo umoci",
            DockerImageCore.APT_INSTALL_TIMEOUT_MS, onLog
        )
        if (code != 0) {
            onLog("✗ apt 安装 skopeo/umoci 失败（退出码 $code）")
            return@withContext false
        }
        val recheck = env.runCommand("skopeo --version && umoci --version", DockerImageCore.TOOL_CHECK_TIMEOUT_MS, onLog)
        if (recheck != 0) {
            onLog("✗ skopeo/umoci 安装后自检失败")
            return@withContext false
        }
        onLog("✓ skopeo/umoci 就绪")
        true
    }

    // ─── 拉取 ───

    /**
     * 只取镜像配置不拉层（拉取对话框「探测配置」用）：逐源 `skopeo inspect --config docker://…`，
     * 结果落 ubuntu /tmp 再由宿主读回。失败返回 null（原因已进 [onLog]）。
     */
    suspend fun probe(input: String, onLog: (String) -> Unit): ProbeResult? = withContext(Dispatchers.IO) {
        val ref = normalizeOrLog(input, onLog) ?: return@withContext null
        if (!ensureTools(onLog)) return@withContext null
        val tmp = "docker-probe-${DockerImageCore.safeImageName(ref.display)}.json"
        for (cand in DockerImageCore.pullCandidates(ref)) {
            val code = env.runCommand(
                "skopeo --override-arch arm64 inspect --config docker://$cand > /tmp/$tmp",
                DockerImageCore.INSPECT_TIMEOUT_MS
            ) { }
            if (code != 0) {
                onLog("源 $cand 探测失败（退出码 $code），换下一个源")
                continue
            }
            val cfg = readGuestTmpJson(tmp)?.let { runCatching { DockerImageCore.parseInspectConfig(it) }.getOrNull() }
            deleteGuestTmp(tmp)
            if (cfg != null) {
                onLog("✓ 探测成功：$cand")
                return@withContext ProbeResult(cand, cfg)
            }
            onLog("源 $cand 配置解析失败，换下一个源")
        }
        onLog("✗ 全部镜像源探测失败")
        null
    }

    /**
     * 拉取并解包镜像（幂等：同 tag 重拉先删旧 oci+bundle 再解）。全程逐行进度回调；
     * 成功返回元信息（已落 image.json），失败 null（原因已进 [onLog]）。
     */
    suspend fun pull(input: String, onLog: (String) -> Unit): DockerImageCore.PulledImage? = withContext(Dispatchers.IO) {
        val ref = normalizeOrLog(input, onLog) ?: return@withContext null
        if (!ensureTools(onLog)) return@withContext null
        dockerDir.mkdirs()
        val safe = DockerImageCore.safeImageName(ref.display)
        val guest = "${DockerImageCore.GUEST_DOCKER_DIR}/$safe"
        val binds = listOf(dockerDir to DockerImageCore.GUEST_DOCKER_DIR)
        // 捷径：oci 已在本地（含上次解包失败/残缺 bundle）→ 跳过重拉直接重解包
        val ociExists = java.io.File(imageDir(safe), "oci/index.json").isFile
        if (ociExists) {
            onLog("oci 已在本地（$safe），跳过拉取直接重解包…")
            if (!unpackWithFallback(guest, ref.tag, safe, binds, onLog)) return@withContext null
            val cfg = loadMeta(safe)?.config ?: readConfigFromOci(guest, safe, binds, onLog) ?: return@withContext null
            val meta = DockerImageCore.PulledImage(safe, ref.display, "cached", ref.tag, cfg, System.currentTimeMillis())
            File(imageDir(safe), "image.json").writeText(DockerImageCore.imageMetaToJson(meta))
            // 容器镜像 resolv.conf 常缺失 → 写公共 DNS（proot 无 Docker 内嵌 DNS）
            UbuntuEnvCore.writeResolvConf(bundleRootfs(safe))
            onLog("✓ 解包完成（重用本地 oci）：docker/$safe/bundle/rootfs")
            cfg.defaultCommand?.let { onLog("默认启动命令：$it") }
            cfg.exposedPorts.takeIf { it.isNotEmpty() }?.let { onLog("暴露端口：${it.joinToString()}") }
            return@withContext meta
        }
        var usedRef: String? = null
        for (cand in DockerImageCore.pullCandidates(ref)) {
            onLog("拉取 $cand …")
            val code = env.runCommand(
                "mkdir -p $guest && rm -rf $guest/oci $guest/bundle && " +
                    "skopeo --override-arch arm64 copy docker://$cand oci:$guest/oci:${ref.tag}",
                DockerImageCore.PULL_TIMEOUT_MS, binds, onLog
            )
            if (code == 0) {
                usedRef = cand
                break
            }
            onLog("✗ 源 $cand 拉取失败（退出码 $code），换下一个源")
        }
        if (usedRef == null) {
            onLog("✗ 全部镜像源均拉取失败")
            return@withContext null
        }
        onLog("✓ 镜像层拉取完成（源 $usedRef）")
        // 镜像配置：从本地 oci 读（免二次网络；字段在 config 子对象）
        val tmp = "docker-cfg-$safe.json"
        val icode = env.runCommand(
            "skopeo inspect --config oci:$guest/oci:${ref.tag} > /tmp/$tmp",
            DockerImageCore.INSPECT_TIMEOUT_MS, binds
        ) { }
        val cfg = if (icode == 0) {
            readGuestTmpJson(tmp)?.let { runCatching { DockerImageCore.parseInspectConfig(it) }.getOrNull() }
        } else null
        deleteGuestTmp(tmp)
        if (cfg == null) {
            onLog("✗ 镜像配置解析失败（退出码 $icode）")
            return@withContext null
        }
        onLog("解包 rootfs…")
        if (!unpackWithFallback(guest, ref.tag, safe, binds, onLog)) {
            return@withContext null
        }
        val meta = DockerImageCore.PulledImage(safe, ref.display, usedRef, ref.tag, cfg, System.currentTimeMillis())
        File(imageDir(safe), "image.json").writeText(DockerImageCore.imageMetaToJson(meta))
        // 容器镜像 resolv.conf 常缺失 → 写公共 DNS（proot 无 Docker 内嵌 DNS）
        UbuntuEnvCore.writeResolvConf(bundleRootfs(safe))
        onLog("✓ 解包完成：docker/$safe/bundle/rootfs")
        cfg.defaultCommand?.let { onLog("默认启动命令：$it") } ?: onLog("镜像无 entrypoint/cmd——登记时须填启动命令")
        if (cfg.exposedPorts.isNotEmpty()) onLog("暴露端口：${cfg.exposedPorts.joinToString()}")
        DockerImageCore.lowPortHint(cfg.lowPorts)?.let(onLog)
        meta
    }

    // ─── 列表 / 删除 ───

    /** 已拉取镜像列表（image.json 缺失/损坏的目录跳过；大小 = 目录递归文件和）。 */
    suspend fun list(): List<PulledImageEntry> = withContext(Dispatchers.IO) {
        dockerDir.listFiles()?.filter { it.isDirectory }?.mapNotNull { dir ->
            val meta = loadMeta(dir.name) ?: return@mapNotNull null
            PulledImageEntry(meta, duBytes(dir))
        }?.sortedBy { it.meta.display } ?: emptyList()
    }

    /** 删除镜像（oci + bundle + 元信息连目录删干净；调用方负责先停相关服务）。 */
    suspend fun remove(safeName: String): Boolean = withContext(Dispatchers.IO) {
        imageDir(safeName).deleteRecursively()
    }

    // ─── 内部工具 ───

    /** 解包：优先 umoci，失败（如 zstd 层）回退按层 tar。 */
    private suspend fun unpackWithFallback(
        guest: String,
        tag: String,
        safe: String,
        binds: List<Pair<java.io.File, String>>,
        onLog: (String) -> Unit
    ): Boolean {
        onLog("umoci unpack…")
        val ucode = env.runCommand(
            "rm -rf $guest/bundle && umoci unpack --image $guest/oci:$tag $guest/bundle",
            DockerImageCore.UNPACK_TIMEOUT_MS, binds, onLog
        )
        if (ucode == 0 && bundleRootfs(safe).isDirectory) return true
        onLog("umoci 解包失败（退出码 $ucode）——回退按层 tar 解包（兼容 zstd）…")
        return unpackByLayers(guest, tag, safe, binds, onLog)
    }

    /** 从本地 oci 读镜像配置（重解包捷径用；失败 null）。 */
    private suspend fun readConfigFromOci(
        guest: String,
        safe: String,
        binds: List<Pair<java.io.File, String>>,
        onLog: (String) -> Unit
    ): DockerImageCore.ImageConfig? {
        val tmp = "docker-cfg-$safe.json"
        val code = env.runCommand(
            "skopeo inspect --config oci:$guest/oci:latest > /tmp/$tmp 2>/dev/null || " +
                "skopeo inspect --config oci:$guest/oci > /tmp/$tmp",
            DockerImageCore.INSPECT_TIMEOUT_MS, binds
        ) { }
        val cfg = if (code == 0) {
            readGuestTmpJson(tmp)?.let { runCatching { DockerImageCore.parseInspectConfig(it) }.getOrNull() }
        } else null
        deleteGuestTmp(tmp)
        if (cfg == null) onLog("✗ 镜像配置解析失败")
        return cfg
    }

    private fun normalizeOrLog(input: String, onLog: (String) -> Unit): DockerImageCore.ImageRef? =
        runCatching { DockerImageCore.normalizeImage(input) }
            .onFailure { onLog("✗ 镜像名非法：${it.message}") }
            .getOrNull()

    /**
     * 按层 tar 解包（umoci 回退）：读 OCI manifest → 逐层解压进 rootfs → 清 whiteout。
     * zstd 层用 `zstd -dc`，gzip 用 `gzip -dc`，raw 直接 tar。需 guest 内有 zstd/tar。
     */
    private suspend fun unpackByLayers(
        guest: String,
        tag: String,
        safe: String,
        binds: List<Pair<java.io.File, String>>,
        onLog: (String) -> Unit
    ): Boolean {
        // 1) 读 index/manifest（host 直读文件，免 guest 往返）
        val ociDir = java.io.File(imageDir(safe), "oci")
        val indexJson = runCatching { java.io.File(ociDir, "index.json").readText() }.getOrNull()
        if (indexJson == null) {
            onLog("✗ oci/index.json 不可读")
            return false
        }
        val manifestDigest = DockerImageCore.ociManifestDigest(indexJson)
        if (manifestDigest == null) {
            onLog("✗ oci/index.json 无 manifest digest")
            return false
        }
        val manifestJson = runCatching {
            java.io.File(ociDir, DockerImageCore.blobRelPath(manifestDigest)).readText()
        }.getOrNull()
        if (manifestJson == null) {
            onLog("✗ 读 manifest 失败：$manifestDigest")
            return false
        }
        val layers = DockerImageCore.parseOciLayers(indexJson, manifestJson)
        if (layers.isEmpty()) {
            onLog("✗ manifest 无 layers")
            return false
        }
        onLog("按层解包：${layers.size} 层（zstd/gzip 自适配）")
        // 2) 确保 zstd 在位（gzip 通常自带）——装完必须复核，管道空跑会假成功
        env.runCommand(
            "command -v zstd >/dev/null 2>&1 || (apt-get update -qq && apt-get install -y -qq zstd); zstd --version",
            DockerImageCore.APT_INSTALL_TIMEOUT_MS, binds
        ) { onLog("  tool: $it") }
        // 3) 建 rootfs 并逐层解
        val rootfsGuest = "$guest/bundle/rootfs"
        var prep = env.runCommand(
            "rm -rf $guest/bundle && mkdir -p $rootfsGuest",
            30_000, binds, onLog
        )
        if (prep != 0) return false
        for ((i, layer) in layers.withIndex()) {
            val blob = "$guest/oci/${DockerImageCore.blobRelPath(layer.digest)}"
            val tmpTar = "$guest/layer-tmp.tar"
            // 两步解压（先落 tar 再解）：管道失败码会被 tar 吞掉。
            // --no-same-owner/--no-same-permissions + 排除 dev/*：层里的设备节点在 proot 建不了
            // （mknod/utime 拒绝）会让 tar exit 2，但其余文件已解出——见下 exit 2 容忍。
            val extract = when (layer.compression) {
                "zstd" -> "zstd -dc $blob > $tmpTar && tar -xf $tmpTar -C $rootfsGuest " +
                    "--no-same-owner --no-same-permissions --exclude='dev/*'; rc=\$?; rm -f $tmpTar; exit \$rc"
                "gzip" -> "gzip -dc $blob > $tmpTar && tar -xf $tmpTar -C $rootfsGuest " +
                    "--no-same-owner --no-same-permissions --exclude='dev/*'; rc=\$?; rm -f $tmpTar; exit \$rc"
                else -> "tar -xf $blob -C $rootfsGuest --no-same-owner --no-same-permissions --exclude='dev/*'"
            }
            val code = env.runCommand(
                "set -o pipefail; $extract",
                DockerImageCore.UNPACK_TIMEOUT_MS, binds
            ) { line -> onLog("  [${i + 1}/${layers.size} ${layer.compression}] $line") }
            // tar exit 2 = "some files failed"（设备节点/属主），在 proot 里是常态；只把 0/2 当成功
            if (code != 0 && code != 2) {
                onLog("✗ 层 ${layer.digest.take(20)} 解压失败（退出码 $code，${layer.compression}）")
                return false
            }
            // whiteout：.wh.<name> 删 name；.wh..wh..opq 清空目录内容
            // （shell 变量用 ${'$'} 转义，避免 Kotlin 模板插值）
            val whiteout = "find $rootfsGuest -name '.wh..wh..opq' | while read w; do " +
                "d=`dirname \"${'$'}w\"`; find \"${'$'}d\" -mindepth 1 -maxdepth 1 ! -name '.wh.*' -exec rm -rf {} +; " +
                "rm -f \"${'$'}w\"; done; " +
                "find $rootfsGuest -name '.wh.*' ! -name '.wh..wh..opq' | while read w; do " +
                "d=`dirname \"${'$'}w\"`; b=`basename \"${'$'}w\"`; " +
                "rm -rf \"${'$'}d/${'$'}{b#.wh.}\"; rm -f \"${'$'}w\"; done"
            env.runCommand(whiteout, 120_000, binds) { }
            if (i % 5 == 0 || i == layers.lastIndex) onLog("  层 ${i + 1}/${layers.size} ✓")
        }
        return bundleRootfs(safe).isDirectory
    }

    /** 读 ubuntu rootfs /tmp 下的 JSON（skopeo 输出重定向落点）；读不到/空 → null。 */
    private fun readGuestTmpJson(name: String): String? =
        File(env.ubuntuDir, "rootfs/tmp/$name").takeIf { it.isFile }?.readText()?.takeIf { it.isNotBlank() }

    private fun deleteGuestTmp(name: String) {
        File(env.ubuntuDir, "rootfs/tmp/$name").delete()
    }

    private fun duBytes(dir: File): Long =
        dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
}

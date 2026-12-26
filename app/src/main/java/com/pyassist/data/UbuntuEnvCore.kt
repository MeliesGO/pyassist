package com.pyassist.data

import org.apache.commons.compress.archivers.ar.ArArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.tukaani.xz.XZInputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.StandardCopyOption

/** deb 下载源描述：url + 期望大小（完整性校验，无官方 sha256 时的兜底）+ 要抽取的成员（tar 内路径 → ubuntuDir 相对落点）。 */
class DebSpec(val url: String, val fileName: String, val expectedSize: Long, val members: Map<String, String>)

/**
 * 内置 Ubuntu 环境（P0 spike）纯逻辑层：下载源常量、deb（ar+data.tar.xz）成员抽取、
 * rootfs tar.xz 树解压（符号链接原样重建、硬链接当普通文件复制）、resolv.conf 与 apt 镜像改写、
 * proot 命令/环境变量拼装、带回退重试的 HTTP 下载。无 Android 依赖，JVM 单测直测。
 */
object UbuntuEnvCore {

    // ─── 下载源常量（2026-09-17 侦察确认的真实文件名/大小；rootfs 换镜像时改这里，P1 再做多镜像逻辑） ───

    /** Termux proot 5.1.107.92 aarch64 deb（packages.termux.dev 官方仓库 pool）。 */
    private const val PROOT_DEB_URL =
        "https://packages.termux.dev/apt/termux-main/pool/main/p/proot/proot_5.1.107.92_aarch64.deb"

    /** proot 运行依赖 libtalloc（DT_NEEDED libtalloc.so.2）。 */
    private const val TALLOC_DEB_URL =
        "https://packages.termux.dev/apt/termux-main/pool/main/libt/libtalloc/libtalloc_2.4.3_aarch64.deb"

    /** proot 运行依赖 libandroid-shmem（DT_NEEDED libandroid-shmem.so，control Depends 实测确认）。 */
    private const val SHMEM_DEB_URL =
        "https://packages.termux.dev/apt/termux-main/pool/main/liba/libandroid-shmem/libandroid-shmem_0.7_aarch64.deb"

    /** Ubuntu 24.04（noble）aarch64 rootfs，proot-distro Releases v4.18.0 附件（该 release 无 sha256 附件，仅校验大小）。 */
    const val ROOTFS_URL =
        "https://github.com/termux/proot-distro/releases/download/v4.18.0/ubuntu-noble-aarch64-pd-v4.18.0.tar.xz"
    const val ROOTFS_FILE_NAME = "ubuntu-noble-aarch64-pd-v4.18.0.tar.xz"
    const val ROOTFS_SIZE = 64133552L

    private const val TERMUX_USR = "data/data/com.termux/files/usr"

    /** 三个 deb 的完整下载/抽取表（成员路径已对照 deb 内 data.tar.xz 实测）。
     *  2026-09-17 起 proot 运行库改 APK 内置（jniLibs lib*.so，规避 untrusted_app_34 的 app_data_file exec 禁令），
     *  本表不再被安装流调用，保留为备用获取路径与单测对照。 */
    val DEBS: List<DebSpec> = listOf(
        DebSpec(
            PROOT_DEB_URL, "proot_5.1.107.92_aarch64.deb", 97440L,
            mapOf(
                "$TERMUX_USR/bin/proot" to "libexec/proot",
                // proot 二进制内硬编码 loader 路径为 Termux 安装位，缺了必崩——必须一并取出经 PROOT_LOADER 指过去
                "$TERMUX_USR/libexec/proot/loader" to "libexec/loader",
                "$TERMUX_USR/libexec/proot/loader32" to "libexec/loader32"
            )
        ),
        DebSpec(
            TALLOC_DEB_URL, "libtalloc_2.4.3_aarch64.deb", 33128L,
            // .so / .so.2 是符号链接，只取版本号实体文件，落点直接命名 libtalloc.so.2
            mapOf("$TERMUX_USR/lib/libtalloc.so.2.4.3" to "libexec/lib/libtalloc.so.2")
        ),
        DebSpec(
            SHMEM_DEB_URL, "libandroid-shmem_0.7_aarch64.deb", 7216L,
            mapOf("$TERMUX_USR/lib/libandroid-shmem.so" to "libexec/lib/libandroid-shmem.so")
        )
    )

    /** 环境自检命令（[运行测试命令] 按钮执行内容）。 */
    const val TEST_COMMAND = "uname -a && cat /etc/os-release | head -2 && apt --version"

    /** 单条命令执行超时（可中断 destroy）。 */
    const val RUN_TIMEOUT_MS = 300_000L

    /** 工作区在 proot 内的挂载点（宿主侧 = 当前工作区根，与 WorkspaceManager 同源解析）。 */
    const val SHARED_MOUNT_GUEST = "/root/shared"

    /** npm 镜像源（npmmirror，国内稳定；真机实测 registry.npmjs.org 直连 tarball 截断）。 */
    const val NPM_REGISTRY = "https://registry.npmmirror.com"

    /**
     * Node 22 LTS arm64 官方 tarball（npmmirror 二进制镜像，2026-09-17 实测 latest-v22.x 列表最新即此文件）。
     * 备选官方地址：https://nodejs.org/dist/v22.20.0/node-v22.20.0-linux-arm64.tar.xz
     * 不走 apt 的原因（真机 2026-09-17）：noble 源 nodejs=18.19.1，MCP 服务依赖链（@hono/node-server）要求 node>=20。
     */
    const val NODE_TARBALL_URL =
        "https://registry.npmmirror.com/-/binary/node/latest-v22.x/node-v22.20.0-linux-arm64.tar.xz"

    /** nodejs+npm 一键安装命令（官方 tarball 直装 /usr/local + npm  registry 指 npmmirror + 版本自检）。 */
    const val NODE_INSTALL_COMMAND =
        "apt-get install -y curl xz-utils ca-certificates && " +
            "curl -fsSL $NODE_TARBALL_URL -o /tmp/node.tar.xz && " +
            "tar -xJf /tmp/node.tar.xz -C /usr/local --strip-components=1 && " +
            "rm -f /tmp/node.tar.xz && " +
            "npm config set registry $NPM_REGISTRY -g && " +
            "node --version && npm --version"

    /** nodejs 安装形态（探测：/usr/local=官方 tarball 优先，/usr/bin=apt 旧装兜底）。 */
    enum class NodejsFlavor { NONE, APT, OFFICIAL }

    /** 探测 rootfs 内 nodejs 安装形态（免起进程；isFile 跟随符号链接）。 */
    fun detectNodejs(rootfs: File): NodejsFlavor = when {
        File(rootfs, "usr/local/bin/node").isFile -> NodejsFlavor.OFFICIAL
        File(rootfs, "usr/bin/node").isFile -> NodejsFlavor.APT
        else -> NodejsFlavor.NONE
    }

    // ─── proot 命令/环境拼装 ───

    /** 拼装 proot 执行命令：--link2symlink -0 -r rootfs -b 伪绑定 [-b 工作区挂载] -w /root env -i 干净环境 bash -lc。
     *  proot 二进制取 APK nativeLibraryDir（libproot.so）——2026-09-17 真机实测：HyperOS（Android 17）
     *  SELinux 按 targetSdk 分级，untrusted_app_34 被拒 execute_no_trans on app_data_file（可写目录），
     *  apk_data_file 的 nativeLibraryDir 不在此限（Termux targetSdk 28 能跑同理）。
     *  [wsRoot] 非空时以 `-b <wsRoot>:/root/shared` 挂载（proot 语法是冒号单参数；调用方须保证目录已存在）。
     *
     *  Docker 镜像直跑泛化（缺省值与原行为逐字节一致，存量调用零影响）：
     *  [rootfs] 换根（镜像 bundle/rootfs；嵌套 proot 被 SELinux 拒 exec，必须顶层直挂——2026-09-25 尖刺实证）；
     *  [guestWorkDir]/[guestShell] 换工作目录与 shell（镜像可能无 bash，alpine 用 /bin/sh -c）；
     *  [guestEnv] 追加/覆盖 env -i 注入项（镜像 env + 用户 env，可覆盖默认 PATH；exec argv 传递不经 shell 解析）；
     *  [extraBinds] 额外挂载（拉取管线把 ubuntuDir/docker 挂进 ubuntu 环境用）。 */
    fun buildProotCommand(
        nativeLibDir: File,
        ubuntuDir: File,
        wsRoot: File?,
        shellCmd: String,
        rootfs: File = File(ubuntuDir, "rootfs"),
        guestWorkDir: String = "/root",
        guestShell: List<String> = listOf("/bin/bash", "-lc"),
        guestEnv: Map<String, String> = emptyMap(),
        extraBinds: List<Pair<File, String>> = emptyList()
    ): List<String> {
        val cmd = mutableListOf(
            File(nativeLibDir, "libproot.so").absolutePath,
            "--link2symlink", "-0",
            "-r", rootfs.absolutePath,
            "-b", "/dev", "-b", "/proc", "-b", "/sys", "-b", "/sdcard"
        )
        extraBinds.forEach { (host, guest) -> cmd += listOf("-b", "${host.absolutePath}:$guest") }
        if (wsRoot != null) cmd += listOf("-b", "${wsRoot.absolutePath}:$SHARED_MOUNT_GUEST")
        val envMap = linkedMapOf(
            "HOME" to "/root",
            "TERM" to "dumb",
            "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        )
        guestEnv.forEach { (k, v) -> envMap[k] = v }
        cmd += listOf("-w", guestWorkDir, "/usr/bin/env", "-i")
        envMap.forEach { (k, v) -> cmd += "$k=$v" }
        cmd += guestShell
        cmd += shellCmd
        return cmd
    }

    /** proot 进程附加环境变量：nativeLibraryDir 内的 .so 搜索路径 + seccomp 拦截规避 + loader 位置 + tmp 目录 + npm 镜像。 */
    fun prootEnv(nativeLibDir: File, ubuntuDir: File): Map<String, String> = mapOf(
        "LD_LIBRARY_PATH" to nativeLibDir.absolutePath,
        "PROOT_NO_SECCOMP" to "1",
        "PROOT_LOADER" to File(nativeLibDir, "libproot_loader.so").absolutePath,
        "PROOT_LOADER_32" to File(nativeLibDir, "libproot_loader32.so").absolutePath,
        // proot 二进制内嵌 Termux 安装位 tmp 路径，本机不存在会报 glue rootfs 错——指到 ubuntuDir/tmp
        "PROOT_TMP_DIR" to File(ubuntuDir, "tmp").absolutePath,
        // npm 走 npmmirror（双保险：NODE_INSTALL_COMMAND 已 npm config set -g 持久化，env 覆盖残留/旧配置）
        "npm_config_registry" to NPM_REGISTRY
    )

    // ─── 下载（3 次重试 + 进度回调 + 大小校验） ───

    /** 下载 url 到 dest（覆盖写），期望大小 >0 时强校验相等；失败重试 [retries] 次，耗尽抛 IOException。 */
    fun downloadWithRetry(
        url: String,
        dest: File,
        expectedSize: Long,
        retries: Int = 3,
        onProgress: (done: Long, total: Long) -> Unit = { _, _ -> }
    ) {
        var last: Exception? = null
        repeat(retries) { attempt ->
            try {
                downloadOnce(url, dest, expectedSize, onProgress)
                return
            } catch (e: Exception) {
                last = e
                dest.delete()
                if (attempt < retries - 1) Thread.sleep(1000L * (attempt + 1))
            }
        }
        throw IOException("下载失败（已重试 $retries 次）：$url\n${last?.message}")
    }

    private fun downloadOnce(
        url: String,
        dest: File,
        expectedSize: Long,
        onProgress: (done: Long, total: Long) -> Unit
    ) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true   // GitHub release 会跳转到对象存储 CDN
            setRequestProperty("User-Agent", "PyAssist")
        }
        try {
            if (conn.responseCode !in 200..299) throw IOException("HTTP ${conn.responseCode}")
            val total = conn.contentLengthLong
            dest.parentFile?.mkdirs()
            conn.inputStream.use { inp ->
                dest.outputStream().buffered().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        onProgress(done, total)
                    }
                }
            }
            if (dest.length() == 0L) throw IOException("下载内容为空")
            if (expectedSize > 0 && dest.length() != expectedSize) {
                throw IOException("大小校验失败：期望 $expectedSize 字节，实际 ${dest.length()} 字节")
            }
        } finally {
            conn.disconnect()
        }
    }

    // ─── deb 解包（ar → data.tar.xz → 按名抽取） ───

    /**
     * 从 deb 抽取 [wanted] 指定成员（tar 内归一化路径 → 落点文件），符号链接一律不取（表内只列实体文件）。
     * 任一成员缺失抛 IOException。
     */
    fun extractDebMembers(deb: File, wanted: Map<String, File>, onLog: (String) -> Unit = {}) {
        ArArchiveInputStream(deb.inputStream().buffered()).use { ar ->
            while (true) {
                val entry = ar.nextEntry ?: break
                if (entry.name.removeSuffix("/") != "data.tar.xz") continue
                val found = mutableSetOf<String>()
                tarStream(XZInputStream(ar)).use { tar ->
                    while (true) {
                        val e = tar.nextEntry ?: break
                        val name = normalizeTarName(e.name)
                        val dest = wanted[name] ?: continue
                        dest.parentFile?.mkdirs()
                        Files.copy(tar, dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
                        found += name
                        onLog("抽取 $name → ${dest.name}")
                    }
                }
                val missing = wanted.keys - found
                if (missing.isNotEmpty()) throw IOException("${deb.name} 内缺少成员：$missing")
                return
            }
        }
        throw IOException("${deb.name} 内没有 data.tar.xz（不支持的 deb 结构）")
    }

    // ─── rootfs 解压（tar.xz → 目录树） ───

    /**
     * 解压 rootfs tar.xz 到 [destDir]：符号链接原样重建，硬链接当普通文件复制内容，
     * 设备节点/fifo 等 Android 建不了的类型跳过；权限位尽力恢复（失败忽略，Android 限制）；
     * 单个失败项记日志不中止。每 500 项回调一次已处理数。
     */
    fun extractRootfs(tarXz: File, destDir: File, onLog: (String) -> Unit = {}, onCount: (Int) -> Unit = {}) {
        destDir.mkdirs()
        val rootPath = destDir.canonicalFile.toPath()
        val hardlinks = mutableListOf<Pair<String, File>>()   // linkName → dest（第二轮当普通文件复制）
        var count = 0
        tarStream(XZInputStream(tarXz.inputStream().buffered())).use { tar ->
            while (true) {
                val e = tar.nextEntry ?: break
                val name = normalizeTarName(e.name)
                if (name.isEmpty()) continue
                val dest = File(destDir, name)
                // 防路径穿越：解析后必须仍在 destDir 内（中间符号链接重定向也经 canonical 捕获）
                if (!dest.canonicalFile.toPath().startsWith(rootPath)) {
                    onLog("跳过越界项：$name")
                    continue
                }
                runCatching {
                    when {
                        e.isDirectory -> dest.mkdirs()
                        e.isSymbolicLink -> {
                            dest.parentFile?.mkdirs()
                            if (dest.exists() || Files.isSymbolicLink(dest.toPath())) dest.deleteRecursively()
                            Files.createSymbolicLink(dest.toPath(), Paths.get(e.linkName))
                        }
                        e.isLink -> hardlinks += normalizeTarName(e.linkName) to dest
                        e.isFile -> {
                            dest.parentFile?.mkdirs()
                            Files.copy(tar, dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
                            restoreMode(e, dest)
                        }
                        else -> onLog("跳过特殊项（Android 不支持）：$name")
                    }
                }.onFailure { onLog("解压失败项（忽略继续）：$name — ${it.message}") }
                count++
                if (count % 500 == 0) onCount(count)
            }
        }
        // 硬链接第二轮：目标此时必已落盘，复制成普通文件
        for ((linkName, dest) in hardlinks) {
            runCatching {
                val target = File(destDir, linkName)
                if (target.isFile) {
                    dest.parentFile?.mkdirs()
                    Files.copy(target.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }.onFailure { onLog("硬链接复制失败（忽略继续）：${dest.name} — ${it.message}") }
        }
        flattenSingleTopDir(destDir, onLog)
        onCount(count)
    }

    /**
     * proot-distro tarball 全量内容裹在一层顶层目录里（如 ubuntu-noble-aarch64/）：
     * 解压后若 destDir 只有一个子目录则把其内容上提一层（同分区 rename，廉价）。
     */
    private fun flattenSingleTopDir(destDir: File, onLog: (String) -> Unit) {
        while (true) {
            val children = destDir.listFiles() ?: return
            if (children.size != 1 || !children[0].isDirectory) return
            val wrapper = children[0]
            wrapper.listFiles()?.forEach { child ->
                if (!child.renameTo(File(destDir, child.name))) {
                    throw IOException("展平顶层目录失败：${child.name}")
                }
            }
            onLog("展平顶层目录：${wrapper.name}/")
            wrapper.delete()
        }
    }

    /** 解压完成后写 DNS（resolv.conf 可能是符号链接，先删再写实体文件）。 */
    fun writeResolvConf(rootfs: File) {
        val f = File(rootfs, "etc/resolv.conf")
        f.parentFile?.mkdirs()
        Files.deleteIfExists(f.toPath())   // deleteIfExists 不跟随符号链接，删的是链接本体
        f.writeText("nameserver 223.5.5.5\nnameserver 8.8.8.8\n")
    }

    /** apt 源换 USTC 镜像（24.04 为 deb822 格式 ubuntu.sources；兼容旧版 sources.list），返回被改写的相对路径。 */
    fun rewriteAptMirror(rootfs: File, mirror: String = "mirrors.ustc.edu.cn"): List<String> {
        val changed = mutableListOf<String>()
        for (rel in listOf("etc/apt/sources.list", "etc/apt/sources.list.d/ubuntu.sources")) {
            val f = File(rootfs, rel)
            if (!f.isFile || Files.isSymbolicLink(f.toPath())) continue
            val orig = f.readText()
            val rewritten = orig.replace("ports.ubuntu.com", mirror).replace("archive.ubuntu.com", mirror)
            if (rewritten != orig) {
                f.writeText(rewritten)
                changed += rel
            }
        }
        return changed
    }

    // ─── 内部工具 ───

    /** tar 项名归一化：去 "./" 前缀与末尾 "/"（目录标记），用于匹配与落盘。 */
    private fun normalizeTarName(name: String): String =
        name.removePrefix("./").removeSuffix("/")

    private fun tarStream(xz: XZInputStream): TarArchiveInputStream =
        TarArchiveInputStream(xz, "UTF-8")

    /** 尽力恢复可执行位（owner x 位有就给全员 x）；Android 上 chmod 受限，失败忽略。 */
    private fun restoreMode(e: TarArchiveEntry, dest: File) {
        runCatching {
            dest.setReadable(true, false)
            if (e.mode and 0x40 != 0) dest.setExecutable(true, false)
        }
    }
}

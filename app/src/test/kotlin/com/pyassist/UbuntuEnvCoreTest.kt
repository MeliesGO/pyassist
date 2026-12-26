package com.pyassist

import com.pyassist.data.UbuntuEnvCore
import org.apache.commons.compress.archivers.ar.ArArchiveEntry
import org.apache.commons.compress.archivers.ar.ArArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths

/** 内置 Ubuntu 环境 P0 spike 纯逻辑用例：deb/tar.xz 解包、proot 命令与环境拼装、resolv.conf/镜像源改写。 */
class UbuntuEnvCoreTest {

    // ─── 测试夹具：内存里造极小的 tar.xz / deb ───

    private fun tarFile(name: String, content: String): Pair<TarArchiveEntry, ByteArray> {
        val bytes = content.toByteArray()
        val e = TarArchiveEntry(name)
        e.size = bytes.size.toLong()
        return e to bytes
    }

    private fun tarDir(name: String): Pair<TarArchiveEntry, ByteArray?> = TarArchiveEntry(name) to null

    private fun tarSymlink(name: String, target: String): Pair<TarArchiveEntry, ByteArray?> =
        TarArchiveEntry(name, TarConstants.LF_SYMLINK).apply { linkName = target } to null

    private fun tarHardlink(name: String, target: String): Pair<TarArchiveEntry, ByteArray?> =
        TarArchiveEntry(name, TarConstants.LF_LINK).apply { linkName = target } to null

    private fun buildTarXz(vararg entries: Pair<TarArchiveEntry, ByteArray?>): ByteArray {
        val baos = ByteArrayOutputStream()
        TarArchiveOutputStream(XZOutputStream(baos, LZMA2Options())).use { tar ->
            for ((e, content) in entries) {
                tar.putArchiveEntry(e)
                if (content != null) tar.write(content)
                tar.closeArchiveEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun buildDeb(dir: File, dataTarXz: ByteArray): File {
        val deb = File(dir, "fixture.deb")
        ArArchiveOutputStream(deb.outputStream().buffered()).use { ar ->
            listOf(
                "debian-binary" to "2.0\n".toByteArray(),
                "control.tar.xz" to buildTarXz(tarFile("./control", "x")),
                "data.tar.xz" to dataTarXz
            ).forEach { (name, bytes) ->
                ar.putArchiveEntry(ArArchiveEntry(name, bytes.size.toLong()))
                ar.write(bytes)
                ar.closeArchiveEntry()
            }
        }
        return deb
    }

    // ─── deb 解包 ───

    @Test
    fun `deb 解包 按表抽取实体文件 未请求的符号链接不落盘`() {
        val dir = Files.createTempDirectory("deb-ok").toFile()
        val data = buildTarXz(
            tarFile("./data/data/com.termux/files/usr/bin/proot", "PROOT-BIN"),
            tarFile("./data/data/com.termux/files/usr/lib/libtalloc.so.2.4.3", "TALLOC-LIB"),
            tarSymlink("./data/data/com.termux/files/usr/lib/libtalloc.so.2", "libtalloc.so.2.4.3")
        )
        val deb = buildDeb(dir, data)
        val prootDest = File(dir, "out/libexec/proot")
        val tallocDest = File(dir, "out/libexec/lib/libtalloc.so.2")
        UbuntuEnvCore.extractDebMembers(
            deb,
            mapOf(
                "data/data/com.termux/files/usr/bin/proot" to prootDest,
                "data/data/com.termux/files/usr/lib/libtalloc.so.2.4.3" to tallocDest
            )
        )
        assertEquals("PROOT-BIN", prootDest.readText())
        assertEquals("TALLOC-LIB", tallocDest.readText())
        // 抽取表只列实体文件：符号链接成员被跳过，目录里不会多出东西
        assertEquals(listOf("libtalloc.so.2"), File(dir, "out/libexec/lib").list()?.toList())
    }

    @Test
    fun `deb 解包 缺成员直接报错`() {
        val dir = Files.createTempDirectory("deb-miss").toFile()
        val deb = buildDeb(dir, buildTarXz(tarFile("./data/data/com.termux/files/usr/bin/proot", "P")))
        assertThrows(IOException::class.java) {
            UbuntuEnvCore.extractDebMembers(
                deb,
                mapOf("data/data/com.termux/files/usr/bin/nonexistent" to File(dir, "out/x"))
            )
        }
    }

    // ─── rootfs 解压 ───

    @Test
    fun `rootfs 解压 目录文件符号链接硬链接 l2s 全部按语义落盘`() {
        val dir = Files.createTempDirectory("rootfs").toFile()
        val tarXz = File(dir, "rootfs.tar.xz")
        tarXz.writeBytes(
            buildTarXz(
                tarDir("./etc/"),
                tarFile("./etc/os-release", "PRETTY_NAME=\"Ubuntu 24.04 LTS\""),
                tarDir("./usr/bin/"),
                tarFile("./usr/bin/real", "REAL-CONTENT"),
                tarSymlink("./usr/bin/sym", "real"),
                tarHardlink("./usr/bin/hard", "./usr/bin/real"),
                tarDir("./.l2s/"),
                tarFile("./.l2s/meta", "L2S-DATA")
            )
        )
        val rootfs = File(dir, "rootfs")
        UbuntuEnvCore.extractRootfs(tarXz, rootfs)
        assertEquals("PRETTY_NAME=\"Ubuntu 24.04 LTS\"", File(rootfs, "etc/os-release").readText())
        // 符号链接原样重建
        val sym = File(rootfs, "usr/bin/sym").toPath()
        assertTrue(Files.isSymbolicLink(sym))
        assertEquals("real", Files.readSymbolicLink(sym).toString())
        // 硬链接当普通文件复制内容
        val hard = File(rootfs, "usr/bin/hard")
        assertTrue(hard.isFile)
        assertFalse(Files.isSymbolicLink(hard.toPath()))
        assertEquals("REAL-CONTENT", hard.readText())
        // .l2s 元数据保留（proot --link2symlink 要用）
        assertEquals("L2S-DATA", File(rootfs, ".l2s/meta").readText())
    }

    @Test
    fun `rootfs 解压 proot-distro 单层顶层目录自动展平`() {
        val dir = Files.createTempDirectory("rootfs-flat").toFile()
        val tarXz = File(dir, "pd.tar.xz")
        // 与真实 proot-distro tarball 同构：全部内容裹在 ubuntu-noble-aarch64/ 一层目录里
        tarXz.writeBytes(
            buildTarXz(
                tarDir("ubuntu-noble-aarch64/"),
                tarDir("ubuntu-noble-aarch64/etc/"),
                tarFile("ubuntu-noble-aarch64/etc/os-release", "NAME=Ubuntu"),
                tarDir("ubuntu-noble-aarch64/.l2s/"),
                tarFile("ubuntu-noble-aarch64/.l2s/x", "L2S")
            )
        )
        val rootfs = File(dir, "rootfs")
        UbuntuEnvCore.extractRootfs(tarXz, rootfs)
        assertEquals("NAME=Ubuntu", File(rootfs, "etc/os-release").readText())
        assertEquals("L2S", File(rootfs, ".l2s/x").readText())
        assertFalse(File(rootfs, "ubuntu-noble-aarch64").exists())
    }

    // ─── resolv.conf / apt 镜像 ───

    @Test
    fun `resolv conf 覆盖符号链接写入国内 DNS`() {
        val dir = Files.createTempDirectory("resolv").toFile()
        val rootfs = File(dir, "rootfs")
        File(rootfs, "etc").mkdirs()
        val f = File(rootfs, "etc/resolv.conf")
        Files.createSymbolicLink(f.toPath(), Paths.get("../run/systemd/resolve/stub-resolv.conf"))
        UbuntuEnvCore.writeResolvConf(rootfs)
        assertFalse(Files.isSymbolicLink(f.toPath()))
        assertEquals("nameserver 223.5.5.5\nnameserver 8.8.8.8\n", f.readText())
    }

    @Test
    fun `apt 源 ports ubuntu com 换 USTC 镜像且幂等`() {
        val dir = Files.createTempDirectory("mirror").toFile()
        val rootfs = File(dir, "rootfs")
        val sourcesDir = File(rootfs, "etc/apt/sources.list.d")
        sourcesDir.mkdirs()
        val ubuntuSources = File(sourcesDir, "ubuntu.sources")
        ubuntuSources.writeText("Types: deb\nURIs: http://ports.ubuntu.com/ubuntu-ports\nSuites: noble noble-updates\n")
        // proot-distro 真包实际用的是旧式 sources.list（deb822 被剥掉），两条路径都要覆盖
        val legacySources = File(rootfs, "etc/apt/sources.list")
        legacySources.writeText("deb http://ports.ubuntu.com/ubuntu-ports noble main universe multiverse\n")
        val changed = UbuntuEnvCore.rewriteAptMirror(rootfs)
        assertEquals(
            listOf("etc/apt/sources.list", "etc/apt/sources.list.d/ubuntu.sources"),
            changed.sorted()
        )
        val text = ubuntuSources.readText()
        assertTrue(text.contains("http://mirrors.ustc.edu.cn/ubuntu-ports"))
        assertFalse(text.contains("ports.ubuntu.com"))
        assertTrue(legacySources.readText().contains("http://mirrors.ustc.edu.cn/ubuntu-ports noble main"))
        // 幂等：再跑一次不再改写
        assertTrue(UbuntuEnvCore.rewriteAptMirror(rootfs).isEmpty())
    }

    // ─── proot 命令/环境拼装 ───

    @Test
    fun `proot 命令拼装 与方案定案逐项一致`() {
        val ubuntuDir = File("/data/data/com.pyassist/files/ubuntu")
        val nld = File("/data/app/xx/com.pyassist-yy/lib/arm64")
        assertEquals(
            listOf(
                "/data/app/xx/com.pyassist-yy/lib/arm64/libproot.so",
                "--link2symlink", "-0",
                "-r", "/data/data/com.pyassist/files/ubuntu/rootfs",
                "-b", "/dev", "-b", "/proc", "-b", "/sys", "-b", "/sdcard",
                "-w", "/root",
                "/usr/bin/env", "-i",
                "HOME=/root", "TERM=dumb",
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                "/bin/bash", "-lc", "echo hi"
            ),
            UbuntuEnvCore.buildProotCommand(nld, ubuntuDir, null, "echo hi")
        )
    }

    @Test
    fun `proot 命令拼装 工作区根挂载到 root shared 冒号单参数`() {
        val ubuntuDir = File("/u/ubuntu")
        val nld = File("/nld")
        val cmd = UbuntuEnvCore.buildProotCommand(nld, ubuntuDir, File("/sdcard/Documents/PyAssist"), "ls")
        val bindIdx = cmd.indexOf("/sdcard/Documents/PyAssist:/root/shared")
        // 挂载参数紧随 -b，位于 -w 之前（proot 语法 -b host:guest 单参数，不能拆成两个）
        assertTrue(bindIdx > 0 && cmd[bindIdx - 1] == "-b")
        assertTrue(bindIdx < cmd.indexOf("-w"))
        // wsRoot=null 时不带 /root/shared
        assertFalse(UbuntuEnvCore.buildProotCommand(nld, ubuntuDir, null, "ls").any { it.contains("/root/shared") })
    }

    @Test
    fun `proot 环境变量 nativeLibraryDir 库路径 seccomp 规避 loader 覆盖`() {
        val nld = File("/x/nld")
        val env = UbuntuEnvCore.prootEnv(nld, File("/x/ubuntu"))
        assertEquals("/x/nld", env["LD_LIBRARY_PATH"])
        assertEquals("1", env["PROOT_NO_SECCOMP"])
        assertEquals("/x/nld/libproot_loader.so", env["PROOT_LOADER"])
        assertEquals("/x/nld/libproot_loader32.so", env["PROOT_LOADER_32"])
        assertEquals("/x/ubuntu/tmp", env["PROOT_TMP_DIR"])
        // npm 镜像 env 双保险（spawnInteractive/runCommand 共用 prootEnv）
        assertEquals("https://registry.npmmirror.com", env["npm_config_registry"])
    }

    // ─── Docker 镜像直跑泛化参数（缺省行为逐字节不变的护栏在上方「proot 命令拼装」用例） ───

    @Test
    fun `proot 命令拼装 docker 泛化 换 rootfs 工作目录 shell 与 guest env`() {
        val ubuntuDir = File("/data/data/com.pyassist/files/ubuntu")
        val nld = File("/nld")
        val imgRootfs = File("/data/data/com.pyassist/files/ubuntu/docker/nginx_latest/bundle/rootfs")
        val cmd = UbuntuEnvCore.buildProotCommand(
            nld, ubuntuDir, null, "exec nginx -g 'daemon off;'",
            rootfs = imgRootfs,
            guestWorkDir = "/",
            guestShell = listOf("/bin/sh", "-c"),
            guestEnv = mapOf("PATH" to "/usr/local/sbin:/usr/bin:/bin", "NGINX_VERSION" to "1.27.5")
        )
        // 换根生效、shell 换 /bin/sh -c、工作目录 /
        assertEquals(imgRootfs.absolutePath, cmd[cmd.indexOf("-r") + 1])
        assertEquals("/", cmd[cmd.indexOf("-w") + 1])
        assertEquals(listOf("/bin/sh", "-c", "exec nginx -g 'daemon off;'"), cmd.takeLast(3))
        // 镜像 env 覆盖默认 PATH 且只出现一次（env -i 注入，合并去重）
        val envArgs = cmd.drop(cmd.indexOf("-i") + 1).takeWhile { it.contains('=') }
        assertEquals(1, envArgs.count { it.startsWith("PATH=") })
        assertTrue(envArgs.contains("PATH=/usr/local/sbin:/usr/bin:/bin"))
        assertTrue(envArgs.contains("NGINX_VERSION=1.27.5"))
        assertTrue(envArgs.contains("HOME=/root"))
    }

    @Test
    fun `proot 命令拼装 extraBinds 挂载在 -w 之前`() {
        val cmd = UbuntuEnvCore.buildProotCommand(
            File("/nld"), File("/u/ubuntu"), null, "ls",
            extraBinds = listOf(File("/u/ubuntu/docker") to "/root/docker")
        )
        val idx = cmd.indexOf("/u/ubuntu/docker:/root/docker")
        assertTrue(idx > 0 && cmd[idx - 1] == "-b")
        assertTrue(idx < cmd.indexOf("-w"))
        // 缺省调用不受影响（无额外挂载项）
        assertFalse(
            UbuntuEnvCore.buildProotCommand(File("/nld"), File("/u/ubuntu"), null, "ls")
                .any { it.contains("/root/docker") }
        )
    }

    // ─── nodejs 官方 tarball 直装（真机修复轮：apt 18 不满足 MCP 依赖链 node>=20） ───

    @Test
    fun `nodejs 探测 usr local 优先 apt 兜底 缺失 NONE`() {
        val dir = Files.createTempDirectory("nodeflavor").toFile()
        val rootfs = File(dir, "rootfs")
        // 全缺失 → NONE
        assertEquals(UbuntuEnvCore.NodejsFlavor.NONE, UbuntuEnvCore.detectNodejs(rootfs))
        // 仅 apt 旧装 → APT
        File(rootfs, "usr/bin").mkdirs()
        File(rootfs, "usr/bin/node").writeText("ELF")
        assertEquals(UbuntuEnvCore.NodejsFlavor.APT, UbuntuEnvCore.detectNodejs(rootfs))
        // 官方 tarball 装上后优先 OFFICIAL（PATH 前段覆盖，不冲突）
        File(rootfs, "usr/local/bin").mkdirs()
        File(rootfs, "usr/local/bin/node").writeText("ELF")
        assertEquals(UbuntuEnvCore.NodejsFlavor.OFFICIAL, UbuntuEnvCore.detectNodejs(rootfs))
    }

    @Test
    fun `nodejs 安装命令 curl 下载 tar 解压 npm 换源三段齐备`() {
        val cmd = UbuntuEnvCore.NODE_INSTALL_COMMAND
        // 依赖段 + 下载段 + 解压段 + 换源段 + 自检段
        assertTrue(cmd.contains("apt-get install -y curl xz-utils ca-certificates"))
        assertTrue(cmd.contains("curl -fsSL ${UbuntuEnvCore.NODE_TARBALL_URL} -o /tmp/node.tar.xz"))
        assertTrue(cmd.contains("tar -xJf /tmp/node.tar.xz -C /usr/local --strip-components=1"))
        assertTrue(cmd.contains("npm config set registry https://registry.npmmirror.com"))
        assertTrue(cmd.contains("node --version") && cmd.contains("npm --version"))
        // 钉住的镜像 URL：npmmirror latest-v22.x 实测文件名（官方 nodejs.org 备选见 core 注释）
        assertTrue(UbuntuEnvCore.NODE_TARBALL_URL.startsWith("https://registry.npmmirror.com/-/binary/node/"))
        assertTrue(UbuntuEnvCore.NODE_TARBALL_URL.endsWith("node-v22.20.0-linux-arm64.tar.xz"))
    }

    // ─── 下载源常量自检（侦察确认值的防手滑护栏） ───

    @Test
    fun `下载源常量 三 deb 与 rootfs 齐备 落点都在 libexec 下`() {
        assertEquals(3, UbuntuEnvCore.DEBS.size)
        UbuntuEnvCore.DEBS.forEach { spec ->
            assertTrue(spec.url.endsWith(spec.fileName))
            assertTrue(spec.expectedSize > 0)
            spec.members.values.forEach { dest -> assertTrue(dest.startsWith("libexec/")) }
        }
        assertTrue(UbuntuEnvCore.ROOTFS_URL.endsWith(UbuntuEnvCore.ROOTFS_FILE_NAME))
        assertTrue(UbuntuEnvCore.ROOTFS_SIZE > 60_000_000)
    }
}

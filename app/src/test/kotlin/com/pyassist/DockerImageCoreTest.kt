package com.pyassist

import com.pyassist.data.DockerImageCore
import com.pyassist.data.ServiceSupervisorCore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** DockerImageCore（镜像名规范化/镜像源回退/inspect 配置解析/服务定义读写/命令与环境拼装/消毒）用例。 */
class DockerImageCoreTest {

    // ─── 名称规范化全矩阵 ───

    @Test
    fun `名称规范化 裸名补 library 与 latest`() {
        val r = DockerImageCore.normalizeImage("nginx")
        assertEquals("library/nginx", r.path)
        assertEquals("latest", r.tag)
        assertNull(r.registry)
        assertEquals("nginx:latest", r.display)
    }

    @Test
    fun `名称规范化 带 tag 与多段路径`() {
        DockerImageCore.normalizeImage("nginx:17").let {
            assertEquals("library/nginx", it.path)
            assertEquals("17", it.tag)
            assertEquals("nginx:17", it.display)
        }
        DockerImageCore.normalizeImage("user/repo").let {
            assertEquals("user/repo", it.path)   // 有斜杠不补 library/
            assertEquals("latest", it.tag)
            assertNull(it.registry)
            assertEquals("user/repo:latest", it.display)
        }
    }

    @Test
    fun `名称规范化 显式注册表原样保留`() {
        DockerImageCore.normalizeImage("nginx.io/x/y/z").let {
            assertEquals("nginx.io", it.registry)   // 首段含 . 判注册表
            assertEquals("x/y/z", it.path)
            assertEquals("latest", it.tag)
            assertEquals("nginx.io/x/y/z:latest", it.display)
        }
        DockerImageCore.normalizeImage("host:5000/x:1").let {
            assertEquals("host:5000", it.registry)   // 首段含 : 判注册表，冒号不吞 tag
            assertEquals("x", it.path)
            assertEquals("1", it.tag)
        }
        DockerImageCore.normalizeImage("localhost:5000/x").let {
            assertEquals("localhost:5000", it.registry)
            assertEquals("x", it.path)
        }
        // docker.io / index.docker.io 归一为 Hub 名字（直连被污染，照样走镜像源）
        DockerImageCore.normalizeImage("docker.io/library/nginx:1.27").let {
            assertNull(it.registry)
            assertEquals("library/nginx", it.path)
            assertEquals("nginx:1.27", it.display)
        }
    }

    @Test
    fun `名称规范化 非法输入逐个拒绝`() {
        listOf("", "   ", "ng inx", "nginx;rm -rf /", "nginx:latest'", "nginx\"x", ":latest", "reg.io/")
            .forEach { bad ->
                try {
                    DockerImageCore.normalizeImage(bad)
                    fail("应当拒绝：$bad")
                } catch (e: IllegalArgumentException) {
                    assertTrue(e.message!!.isNotBlank())
                }
            }
    }

    @Test
    fun `镜像源回退 Hub 名走双源 显式注册表只直连`() {
        assertEquals(
            listOf(
                "docker.m.daocloud.io/library/nginx:latest",
                "docker.1ms.run/library/nginx:latest"
            ),
            DockerImageCore.pullCandidates(DockerImageCore.normalizeImage("nginx"))
        )
        // 直连 docker.io 不在候选表（DNS 污染）
        assertFalse(
            DockerImageCore.pullCandidates(DockerImageCore.normalizeImage("user/x:2"))
                .any { it.startsWith("docker.io") }
        )
        assertEquals(
            listOf("nginx.io/x/y/z:latest"),
            DockerImageCore.pullCandidates(DockerImageCore.normalizeImage("nginx.io/x/y/z"))
        )
    }

    @Test
    fun `safeName 消毒 保留点线其余折下划线`() {
        assertEquals("nginx_latest", DockerImageCore.safeImageName("nginx:latest"))
        assertEquals("user_x_1", DockerImageCore.safeImageName("user/x:1"))
        assertEquals("nginx.io_x_y_z_latest", DockerImageCore.safeImageName("nginx.io/x/y/z:latest"))
        assertEquals("image", DockerImageCore.safeImageName(""))
    }

    @Test
    fun `服务名默认值 镜像名消毒成 NAME_REGEX 形态`() {
        assertEquals("nginx", DockerImageCore.defaultServiceName("nginx:latest"))
        assertEquals("user-x", DockerImageCore.defaultServiceName("user/x:1"))
        assertEquals("nginx-io-x-y-z", DockerImageCore.defaultServiceName("nginx.io/x/y/z:latest"))
    }

    // ─── skopeo inspect --config 解析 ───

    /** nginx 官方镜像 inspect --config 的真实形态（字段在 config 子对象）。 */
    private val NGINX_CONFIG = """
        |{
        |  "architecture": "arm64",
        |  "config": {
        |    "Env": ["PATH=/usr/local/sbin:/usr/sbin:/sbin", "NGINX_VERSION=1.27.5"],
        |    "Entrypoint": ["/docker-entrypoint.sh"],
        |    "Cmd": ["nginx", "-g", "daemon off;"],
        |    "WorkingDir": "",
        |    "ExposedPorts": { "80/tcp": {} }
        |  },
        |  "os": "linux"
        |}
        """.trimMargin()

    @Test
    fun `config 解析 config 子对象全字段`() {
        val cfg = DockerImageCore.parseInspectConfig(NGINX_CONFIG)
        assertEquals(mapOf("PATH" to "/usr/local/sbin:/usr/sbin:/sbin", "NGINX_VERSION" to "1.27.5"), cfg.env)
        assertEquals(listOf("/docker-entrypoint.sh"), cfg.entrypoint)
        assertEquals(listOf("nginx", "-g", "daemon off;"), cfg.cmd)
        assertEquals("", cfg.workingDir)
        assertEquals(listOf(80), cfg.exposedPorts)
        assertEquals(listOf(80), cfg.lowPorts)
        // entrypoint + cmd 合并为默认启动命令（含特殊字符的词加单引号）
        assertEquals("/docker-entrypoint.sh nginx -g 'daemon off;'", cfg.defaultCommand)
    }

    @Test
    fun `config 解析 兼容裸 inspect 顶层字段与缺失字段`() {
        // 无 "config" 包裹（裸 inspect 顶层同名）；Entrypoint 为 null；ExposedPorts 多协议去重排序
        val cfg = DockerImageCore.parseInspectConfig(
            """{"Env":["A=b","FLAG"],"Cmd":["/bin/sh","-c","echo hi"],
               |"WorkingDir":"/app","ExposedPorts":{"8080/tcp":{},"53/udp":{},"53/tcp":{}}}""".trimMargin()
        )
        assertEquals(mapOf("A" to "b", "FLAG" to ""), cfg.env)   // 无 '=' 按空值收
        assertEquals(emptyList<String>(), cfg.entrypoint)
        assertEquals(listOf("/bin/sh", "-c", "echo hi"), cfg.cmd)
        assertEquals("/app", cfg.workingDir)
        assertEquals(listOf(53, 8080), cfg.exposedPorts)
        assertEquals(listOf(53), cfg.lowPorts)   // 53 < 1024 算低端口
        assertEquals("/bin/sh -c 'echo hi'", cfg.defaultCommand)
    }

    @Test
    fun `config 解析 空 entrypoint cmd 默认命令为 null`() {
        val cfg = DockerImageCore.parseInspectConfig("""{"config":{}}""")
        assertNull(cfg.defaultCommand)
        assertEquals(emptyMap<String, String>(), cfg.env)
    }

    // ─── shell 词引用 / 命令与环境拼装 ───

    @Test
    fun `shell 词引用 安全词原样 特殊词单引号`() {
        assertEquals("nginx", DockerImageCore.shellQuote("nginx"))
        assertEquals("/usr/bin/x", DockerImageCore.shellQuote("/usr/bin/x"))
        assertEquals("'daemon off;'", DockerImageCore.shellQuote("daemon off;"))
        assertEquals("'it'\\''s'", DockerImageCore.shellQuote("it's"))
    }

    @Test
    fun `resolveRunCmd 用户命令优先 镜像默认兜底 皆空 null`() {
        val cfg = DockerImageCore.parseInspectConfig(NGINX_CONFIG)
        val defUser = DockerImageCore.DockerDef(name = "n", image = "nginx:latest", cmd = "sh /init.sh")
        assertEquals("sh /init.sh", DockerImageCore.resolveRunCmd(defUser, cfg))
        val defBlank = DockerImageCore.DockerDef(name = "n", image = "nginx:latest")
        assertEquals(cfg.defaultCommand, DockerImageCore.resolveRunCmd(defBlank, cfg))
        assertNull(DockerImageCore.resolveRunCmd(defBlank, null))
        assertNull(DockerImageCore.resolveRunCmd(defBlank, DockerImageCore.parseInspectConfig("""{}""")))
    }

    @Test
    fun `guest 环境合并 用户覆盖镜像 PATH 可换`() {
        val merged = DockerImageCore.mergedGuestEnv(
            mapOf("PATH" to "/img/bin", "A" to "1"),
            mapOf("A" to "2", "B" to "3")
        )
        assertEquals(mapOf("PATH" to "/img/bin", "A" to "2", "B" to "3"), merged)
        assertEquals(mapOf("A" to "1"), DockerImageCore.mergedGuestEnv(mapOf("A" to "1"), emptyMap()))
    }

    @Test
    fun `低端口提醒 空表无文案 含 80 出文案`() {
        assertNull(DockerImageCore.lowPortHint(emptyList()))
        assertNull(DockerImageCore.lowPortHint(listOf(8080)))
        DockerImageCore.lowPortHint(listOf(80, 443, 8080)).let {
            assertNotNull(it)
            assertTrue(it!!.startsWith("⚠ 镜像暴露端口含低端口 80, 443："))   // 8080 不算低端口不进列表
        }
    }

    // ─── 服务定义读写 ───

    @Test
    fun `DockerDef 缺省归一化与序列化回读`() {
        val def = DockerImageCore.parseDockerDef("""{"name":"web","image":"nginx:latest"}""")
        assertEquals("", def.cmd)
        assertEquals(ServiceSupervisorCore.RestartPolicy.ON_FAILURE, def.restart)
        assertFalse(def.autostart)
        assertEquals("127.0.0.1", def.host)
        assertEquals(0L, def.createdAt)
        // 回读无损
        val full = def.copy(cmd = "sh x.sh", env = mapOf("A" to "b"), autostart = true,
            restart = ServiceSupervisorCore.RestartPolicy.NO, host = "0.0.0.0", createdAt = 123L)
        assertEquals(full, DockerImageCore.parseDockerDef(DockerImageCore.dockerDefToJson(full)))
    }

    @Test
    fun `DockerDef 非法字段逐个拒绝`() {
        val cases = listOf(
            """{"image":"nginx:latest"}""",                                        // 缺 name
            """{"name":"ok"}""",                                                  // 缺 image
            """{"name":"带中文","image":"nginx:latest"}""",
            """{"name":"ok","image":"nginx:latest","restart":"always"}""",        // docker 只收 no/on-failure
            """{"name":"ok","image":"nginx:latest","restart":"sometimes"}""",
            """{"name":"ok","image":"nginx:latest","host":"192.168.1.1"}""",
            """{"name":"ok","image":"nginx:latest","env":{"A":1}}"""
        )
        cases.forEach { json ->
            try {
                DockerImageCore.parseDockerDef(json)
                fail("应当拒绝：$json")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message!!.isNotBlank())
            }
        }
        // 容错版：坏 JSON / 非法定义 → null 不抛
        assertNull(DockerImageCore.parseDockerDefOrNull("not json"))
        assertNull(DockerImageCore.parseDockerDefOrNull(cases.first()))
    }

    // ─── 镜像元信息读写 ───

    @Test
    fun `镜像元信息 序列化回读无损 损坏容错`() {
        val cfg = DockerImageCore.parseInspectConfig(NGINX_CONFIG)
        val meta = DockerImageCore.PulledImage(
            safeName = "nginx_latest",
            display = "nginx:latest",
            ref = "docker.m.daocloud.io/library/nginx:latest",
            tag = "latest",
            config = cfg,
            pulledAt = 456L
        )
        assertEquals(meta, DockerImageCore.parseImageMeta(DockerImageCore.imageMetaToJson(meta)))
        assertNull(DockerImageCore.parseImageMeta("not json"))
        assertNull(DockerImageCore.parseImageMeta("""{"safeName":""}"""))
        // config 缺失按空配置兜底；tag 缺省 latest
        val bare = DockerImageCore.parseImageMeta("""{"safeName":"a_b","display":"a:b"}""")
        assertNotNull(bare)
        assertEquals("latest", bare!!.tag)
        assertEquals(emptyList<Int>(), bare.config.exposedPorts)
    }

    // ─── OCI 层解析（zstd 兼容解包回退） ───

    @Test
    fun `OCI 层 mediaType 判压缩形态`() {
        val zstd = DockerImageCore.OciLayer("sha256:aa", "application/vnd.oci.image.layer.v1.tar+zstd")
        assertEquals("zstd", zstd.compression)
        val gzip = DockerImageCore.OciLayer("sha256:bb", "application/vnd.oci.image.layer.v1.tar+gzip")
        assertEquals("gzip", gzip.compression)
        val raw = DockerImageCore.OciLayer("sha256:cc", "application/vnd.oci.image.layer.v1.tar")
        assertEquals("raw", raw.compression)
    }

    @Test
    fun `OCI manifest layers 解析`() {
        val manifest = """
            {"schemaVersion":2,"layers":[
              {"mediaType":"application/vnd.oci.image.layer.v1.tar+gzip","digest":"sha256:l1","size":10},
              {"mediaType":"application/vnd.oci.image.layer.v1.tar+zstd","digest":"sha256:l2","size":20}
            ]}
        """.trimIndent()
        val layers = DockerImageCore.parseOciLayers("{}", manifest)
        assertEquals(2, layers.size)
        assertEquals("zstd", layers[1].compression)
        assertEquals("sha256:l1", layers[0].digest)
    }

    @Test
    fun `OCI index 取 manifest digest`() {
        val index = """{"schemaVersion":2,"manifests":[{"digest":"sha256:m1","mediaType":"application/vnd.oci.image.manifest.v1+json"}]}"""
        assertEquals("sha256:m1", DockerImageCore.ociManifestDigest(index))
        assertNull(DockerImageCore.ociManifestDigest("""{"manifests":[]}"""))
    }

    @Test
    fun `blobRelPath 映射 blobs 路径`() {
        assertEquals("blobs/sha256/abc", DockerImageCore.blobRelPath("sha256:abc"))
        assertEquals("sha256:zz".let { "blobs/sha256/zz" }, DockerImageCore.blobRelPath("sha256:zz"))
    }

    // ─── proot 适配：剥 tini ───

    @Test
    fun `adaptProotCommand 剥 tini 前缀`() {
        assertEquals(
            "/docker-entrypoint.sh",
            DockerImageCore.adaptProotCommand("tini -- /docker-entrypoint.sh")
        )
        assertEquals(
            "/docker-entrypoint.sh n8n",
            DockerImageCore.adaptProotCommand("tini -- /docker-entrypoint.sh n8n")
        )
        assertEquals(
            "/docker-entrypoint.sh",
            DockerImageCore.adaptProotCommand("tini -s -- /docker-entrypoint.sh")
        )
        assertEquals(
            "/docker-entrypoint.sh",
            DockerImageCore.adaptProotCommand("/sbin/tini -- /docker-entrypoint.sh")
        )
        // 无 tini 原样返回
        assertEquals("nginx -g 'daemon off;'", DockerImageCore.adaptProotCommand("nginx -g 'daemon off;'"))
        // 空 → null
        assertNull(DockerImageCore.adaptProotCommand(""))
        assertNull(DockerImageCore.adaptProotCommand("tini --"))
    }

    @Test
    fun `resolveRunCmd 自动剥 tini`() {
        val def = DockerImageCore.DockerDef(name = "n8n", image = "n8nio/n8n", cmd = "")
        val cfg = DockerImageCore.ImageConfig(
            env = emptyMap(),
            entrypoint = listOf("tini", "--", "/docker-entrypoint.sh"),
            cmd = listOf("n8n"),
            workingDir = "",
            exposedPorts = listOf(5678)
        )
        // defaultCommand = "tini -- /docker-entrypoint.sh n8n" → 剥后
        assertEquals("/docker-entrypoint.sh n8n", DockerImageCore.resolveRunCmd(def, cfg))
        // 用户显式 cmd 同样剥
        val def2 = def.copy(cmd = "tini -- /docker-entrypoint.sh")
        assertEquals("/docker-entrypoint.sh", DockerImageCore.resolveRunCmd(def2, null))
    }
}

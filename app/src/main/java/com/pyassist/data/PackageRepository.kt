package com.pyassist.data

import android.content.Context
import com.pyassist.data.db.PackageDao
import com.pyassist.data.db.PackageEntity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** pip 包仓库：packages 表管理 + pylibs 目录文件操作（预装清单入库、运行时安装记录、卸载删目录）。 */
@Singleton
class PackageRepository @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val packageDao: PackageDao
) {
    private val pylibsDir get() = File(ctx.filesDir, "pylibs").apply { mkdirs() }

    fun observeAll(): Flow<List<PackageEntity>> = packageDao.observeAll()

    /** 预装清单幂等入库：清掉旧 PRESET 记录再整批重写（版本构建期确定，这里不展示版本号）。 */
    suspend fun syncPreset() {
        packageDao.deleteBySource(SOURCE_PRESET)
        val now = System.currentTimeMillis()
        PRESET_PACKAGES.forEach { name ->
            packageDao.insert(
                PackageEntity(name = name, source = SOURCE_PRESET, installedAt = now)
            )
        }
    }

    /** 记录一次运行时安装（同名先去重）。 */
    suspend fun recordRuntimeInstall(name: String, version: String) {
        packageDao.deleteByName(name)
        packageDao.insert(
            PackageEntity(
                name = name,
                version = version,
                source = SOURCE_RUNTIME,
                installedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun deleteRecord(name: String) = packageDao.deleteByName(name)

    /**
     * 卸载运行时包：删除 pylibs 下包目录、单文件模块与 dist-info/egg-info。
     * 包名里的 "-" 与目录名的 "_" 互为变体，两种前缀都匹配。
     * @return 实际删除的条目名（供 UI 提示）
     */
    suspend fun uninstallFiles(name: String): List<String> = withContext(Dispatchers.IO) {
        val variants = setOf(name, name.replace('-', '_'), name.replace('_', '-'))
        val victims = pylibsDir.listFiles().orEmpty().filter { f ->
            variants.any { v ->
                f.name == v || f.name == "$v.py" ||
                    (f.name.startsWith("$v-") &&
                        (f.name.endsWith(".dist-info") || f.name.endsWith(".egg-info")))
            }
        }
        victims.forEach { it.deleteRecursively() }
        victims.map { it.name }
    }

    companion object {
        const val SOURCE_PRESET = "PRESET"
        const val SOURCE_RUNTIME = "RUNTIME"

        /** 预装清单：与 app/build.gradle.kts 的 chaquopy pip 块保持一致。 */
        val PRESET_PACKAGES = listOf("requests", "beautifulsoup4", "croniter")
    }
}

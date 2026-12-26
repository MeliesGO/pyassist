package com.pyassist.data

import com.pyassist.data.db.DeviceDao
import com.pyassist.data.db.DeviceEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** 设备注册表仓库：设备的增删改查与最近连通时间维护。 */
@Singleton
class DeviceRepository @Inject constructor(
    private val deviceDao: DeviceDao
) {
    fun observeAll(): Flow<List<DeviceEntity>> = deviceDao.observeAll()

    /** 新建（id=0）或更新（id>0）设备；自动维护 createdAt/updatedAt。 */
    suspend fun upsert(device: DeviceEntity) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (device.id == 0L) {
            deviceDao.insert(device.copy(createdAt = now, updatedAt = now))
        } else {
            deviceDao.update(device.copy(updatedAt = now))
        }
    }

    suspend fun delete(id: Long) = withContext(Dispatchers.IO) {
        deviceDao.deleteById(id)
    }

    /** 回写最近连通时间（ping 成功时调用）。 */
    suspend fun touchSeen(id: Long) = withContext(Dispatchers.IO) {
        deviceDao.touchSeen(id, System.currentTimeMillis())
    }

    /**
     * 配对落库（Step 38 设备双向绑定）：按 host:port 幂等——同地址的 HTTP 设备已存在则
     * 更新名称/Token（换 Token 后重新配对即修复 401），否则新建。返回设备 id。
     */
    suspend fun upsertPaired(name: String, host: String, port: Int, token: String): Long = withContext(Dispatchers.IO) {
        val address = "$host:$port"
        val existing = deviceDao.getAll().firstOrNull {
            it.channel == "HTTP" && normalizeHttpAddress(it.address) == address
        }
        val now = System.currentTimeMillis()
        if (existing != null) {
            deviceDao.update(existing.copy(name = name, address = address, token = token, updatedAt = now))
            existing.id
        } else {
            deviceDao.insert(
                DeviceEntity(
                    name = name, channel = "HTTP", address = address, token = token,
                    createdAt = now, updatedAt = now
                )
            )
        }
    }

    /** HTTP 地址归一化：缺省端口补 8765（与 DeviceViewModel.hostWithPort 同规则，防空端口串误判）。 */
    private fun normalizeHttpAddress(address: String): String {
        val a = address.trim()
        val suffix = a.substringAfterLast(':', "")
        return if (':' in a && suffix.isNotEmpty() && suffix.all { it.isDigit() }) a else "$a:8765"
    }
}

package com.pyassist.ui.tools

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.api.accessibility.PyAccessibilityService
import com.pyassist.data.TimeMachineStore
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.GlassChip
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.GlassIconButton
import com.pyassist.ui.theme.LiquidSegmented
import com.pyassist.ui.theme.LiquidTabBarClearance
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.StatusColors
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import javax.inject.Inject

/**
 * 个人时光机页：屏幕文本采集的管理入口——功能说明、总开关、无障碍授权引导、App 黑名单、
 * 保留天数、采集统计与最近 10 条预览。采集端是 :py 进程的无障碍服务；本页只写配置
 * （TimeMachineStore）、只读 dataspace.db 出统计，全部状态走 [TimeMachineViewModel]。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TimeMachineScreen(
    onBack: () -> Unit,
    viewModel: TimeMachineViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val enabled by viewModel.enabled.collectAsState()
    val blacklist by viewModel.blacklist.collectAsState()
    val retentionDays by viewModel.retentionDays.collectAsState()
    val accessibilityEnabled by viewModel.accessibilityEnabled.collectAsState()
    val totalCount by viewModel.totalCount.collectAsState()
    val todayCount by viewModel.todayCount.collectAsState()
    val recent by viewModel.recent.collectAsState()

    var showAddDialog by remember { mutableStateOf(false) }
    var removeTarget by remember { mutableStateOf<String?>(null) }

    // 从系统设置页返回（ON_RESUME）刷新无障碍授权状态与统计
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshAccessibility()
                viewModel.reload()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "时光机",
                onBack = onBack,
                actions = {
                    GlassIconButton(onClick = { viewModel.reload() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新",
                            modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp, top = 12.dp,
                bottom = 16.dp + LiquidTabBarClearance
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // ─── 说明 ───
            item {
                ContentCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text("时光机是什么", style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "记录你在各 App 看过的屏幕文本，之后可以问 AI『我哪天在哪看过什么』；全程只存本机。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // ─── 无障碍授权引导（未授权时：开着开关也采不到） ───
            if (!accessibilityEnabled) {
                item {
                    ContentCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text(
                                "无障碍服务未开启", style = MaterialTheme.typography.titleSmall,
                                color = StatusColors.warning
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "时光机靠无障碍服务读取屏幕文本；未开启时打开开关也采不到内容。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            TextButton(onClick = {
                                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            }) { Text("去开启") }
                        }
                    }
                }
            }

            // ─── 总开关 ───
            item {
                ContentCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("记录屏幕内容", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "更改后随引擎下次启动生效（约 1 分钟内）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(checked = enabled, onCheckedChange = { viewModel.setEnabled(it) })
                    }
                }
            }

            // ─── 保留天数 ───
            item {
                ContentCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text("保留天数", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "记录只在本机保留设定天数，过期由引擎自动清理",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(10.dp))
                        LiquidSegmented(
                            options = listOf("7 天", "14 天", "30 天"),
                            selectedIndex = RETENTION_OPTIONS.indexOf(retentionDays)
                                .let { if (it >= 0) it else 1 },
                            onSelect = { viewModel.setRetentionDays(RETENTION_OPTIONS[it]) }
                        )
                    }
                }
            }

            // ─── App 黑名单（点 chip 移出；预置项移出前给提示） ───
            item {
                ContentCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "App 黑名单", style = MaterialTheme.typography.titleSmall,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { showAddDialog = true }) { Text("添加") }
                        }
                        Text(
                            "名单内 App 的屏幕内容不会被记录；点按包名移出",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(8.dp))
                        if (blacklist.isEmpty()) {
                            Text(
                                "名单为空（所有 App 都会记录）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                blacklist.forEach { pkg ->
                                    GlassChip(text = pkg, onClick = { removeTarget = pkg })
                                }
                            }
                        }
                    }
                }
            }

            // ─── 采集统计 ───
            item {
                ContentCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text("采集统计", style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "共 $totalCount 条记录 · 今日新增 $todayCount 条",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // ─── 最近 10 条预览 ───
            item {
                Text(
                    "最近记录", style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 4.dp)
                )
            }
            if (recent.isEmpty()) {
                item {
                    Text(
                        "还没有采集记录。打开总开关并保持无障碍服务开启后，看过的屏幕内容会出现在这里",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp)
                    )
                }
            }
            items(recent, key = { "${it.ts}_${it.pkg}_${it.text.hashCode()}" }) { e ->
                ContentCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                formatTime(e.ts), style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                e.pkg, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (e.text.isNotBlank()) {
                            Spacer(Modifier.height(2.dp))
                            Text(
                                e.text, style = MaterialTheme.typography.bodySmall,
                                maxLines = 2, overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }

    // 添加黑名单弹窗（校验非空）
    if (showAddDialog) {
        var input by remember { mutableStateOf("") }
        var error by remember { mutableStateOf<String?>(null) }
        GlassDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("添加黑名单") },
            text = {
                Column {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it; error = null },
                        label = { Text("包名（如 com.example.app）") },
                        singleLine = true,
                        isError = error != null,
                        modifier = Modifier.fillMaxWidth()
                    )
                    error?.let {
                        Spacer(Modifier.height(4.dp))
                        Text(it, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val pkg = input.trim()
                    if (pkg.isEmpty()) {
                        error = "包名不能为空"
                    } else {
                        viewModel.addBlacklist(pkg)
                        showAddDialog = false
                    }
                }) { Text("添加") }
            },
            dismissButton = { TextButton(onClick = { showAddDialog = false }) { Text("取消") } }
        )
    }

    // 移出黑名单确认（预置 com.pyassist 可删但提示自采集风险）
    removeTarget?.let { pkg ->
        GlassDialog(
            onDismissRequest = { removeTarget = null },
            title = { Text("移出黑名单") },
            text = {
                Text(
                    if (pkg in TimeMachineStore.DEFAULT_BLACKLIST) {
                        "「$pkg」是预置项：移出后 PyAssist 自己的界面也会被记录（包括你和 AI 的对话）。确定移出？"
                    } else {
                        "移出「$pkg」？该 App 的屏幕内容将恢复记录。"
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.removeBlacklist(pkg)
                    removeTarget = null
                }) { Text("移出", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { removeTarget = null }) { Text("取消") } }
        )
    }
}

/** 保留天数分段选项（与 LiquidSegmented 下标一一对应）。 */
private val RETENTION_OPTIONS = listOf(7, 14, 30)

/** 预览时间格式（MM-dd HH:mm，同 RemoteFileScreen 先例）。 */
private fun formatTime(ms: Long): String =
    SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))

/**
 * 时光机页 ViewModel：TimeMachineStore 配置读写（总开关/黑名单/保留天数）+ 直读 dataspace.db
 * 「screen」空间出统计与最近 10 条预览（读法同 TimelineViewModel）；无障碍授权状态由页面
 * ON_RESUME 触发刷新。
 */
@HiltViewModel
class TimeMachineViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context
) : ViewModel() {

    /** 最近记录预览（时间 + 包名 + 截断到 80 字符的文本）。 */
    data class Preview(val ts: Long, val pkg: String, val text: String)

    private val store = TimeMachineStore.get(ctx)

    private val _enabled = MutableStateFlow(store.isEnabled())
    val enabled: StateFlow<Boolean> = _enabled

    private val _blacklist = MutableStateFlow(store.blacklist())
    val blacklist: StateFlow<List<String>> = _blacklist

    private val _retentionDays = MutableStateFlow(store.retentionDays())
    val retentionDays: StateFlow<Int> = _retentionDays

    private val _accessibilityEnabled = MutableStateFlow(false)
    val accessibilityEnabled: StateFlow<Boolean> = _accessibilityEnabled

    private val _totalCount = MutableStateFlow(0)
    val totalCount: StateFlow<Int> = _totalCount

    private val _todayCount = MutableStateFlow(0)
    val todayCount: StateFlow<Int> = _todayCount

    private val _recent = MutableStateFlow<List<Preview>>(emptyList())
    val recent: StateFlow<List<Preview>> = _recent

    init {
        refreshAccessibility()
        reload()
    }

    fun setEnabled(on: Boolean) {
        store.setEnabled(on)
        _enabled.value = store.isEnabled()
        // 总开关翻转可能让常驻心跳冻结↔排程（tm 是 prefs 不走 Room 流，需显式重评）
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { com.pyassist.trigger.schedule.ResidencyHeartbeat.refresh(ctx) }
        }
    }

    fun setRetentionDays(days: Int) {
        store.setRetentionDays(days)
        _retentionDays.value = store.retentionDays()
    }

    fun addBlacklist(pkg: String) {
        store.addBlacklist(pkg)
        _blacklist.value = store.blacklist()
    }

    fun removeBlacklist(pkg: String) {
        store.removeBlacklist(pkg)
        _blacklist.value = store.blacklist()
    }

    /** 无障碍授权状态（系统设置页返回后由页面 ON_RESUME 触发刷新）。 */
    fun refreshAccessibility() {
        _accessibilityEnabled.value = isAccessibilityServiceEnabled(ctx)
    }

    /** 读 dataspace.db「screen」空间：总条数 / 今日条数 / 最近 10 条预览（文本去换行、截 80 字符）。 */
    fun reload() {
        viewModelScope.launch(Dispatchers.IO) {
            val dayStart = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
            var total = 0
            var today = 0
            val list = mutableListOf<Preview>()
            runCatching {
                val db = SQLiteDatabase.openDatabase(
                    File(ctx.filesDir, "dataspace.db").absolutePath, null,
                    SQLiteDatabase.OPEN_READONLY
                )
                db.rawQuery("SELECT COUNT(*) FROM entries WHERE space='screen'", null).use { c ->
                    if (c.moveToFirst()) total = c.getInt(0)
                }
                db.rawQuery(
                    "SELECT COUNT(*) FROM entries WHERE space='screen' AND ts>=?",
                    arrayOf(dayStart.toString())
                ).use { c ->
                    if (c.moveToFirst()) today = c.getInt(0)
                }
                db.rawQuery(
                    "SELECT ts, data FROM entries WHERE space='screen' ORDER BY ts DESC LIMIT 10",
                    null
                ).use { c ->
                    while (c.moveToNext()) {
                        val o = JSONObject(c.getString(1))
                        list += Preview(
                            ts = c.getLong(0),
                            pkg = o.optString("pkg"),
                            text = o.optString("text").replace("\n", " ").take(80)
                        )
                    }
                }
                db.close()
            }
            _totalCount.value = total
            _todayCount.value = today
            _recent.value = list
        }
    }
}

/** 无障碍授权状态判定（同 PermissionsSettingsScreen 先例：全名/短名两种格式都匹配）。 */
private fun isAccessibilityServiceEnabled(context: Context): Boolean {
    val component = ComponentName(context, PyAccessibilityService::class.java)
    val full = component.flattenToString()           // com.pyassist/com.pyassist.api.accessibility.PyAccessibilityService
    val short = component.flattenToShortString()     // com.pyassist/.api.accessibility.PyAccessibilityService
    val enabled = Settings.Secure.getString(
        context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    ) ?: return false
    return enabled.split(':').any { it.equals(full, ignoreCase = true) || it.equals(short, ignoreCase = true) }
}

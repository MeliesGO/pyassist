package com.pyassist.ui.settings

import android.Manifest
import android.app.AlarmManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.pyassist.api.PermissionGate
import com.pyassist.api.accessibility.PyAccessibilityService
import com.pyassist.ui.theme.LiquidTopBar

/**
 * 权限与授权汇总页（Step 25 从设置主页拆出）：通知监听 / 无障碍 / 扩展权限（短信·定位·蓝牙）/
 * 写入系统设置 / 所有文件访问 / 保活设置入口。全部授权状态在 ON_RESUME 时自动刷新。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PermissionsSettingsScreen(onBack: () -> Unit, onOpenKeepAlive: () -> Unit) {
    val context = LocalContext.current
    var notifyListenerEnabled by remember { mutableStateOf(isNotifyListenerEnabled(context)) }
    var accessibilityEnabled by remember { mutableStateOf(isAccessibilityServiceEnabled(context)) }
    // 扩展权限（运行时：短信/定位；Step 14 起含蓝牙）
    var smsGranted by remember { mutableStateOf(isPermissionGranted(context, Manifest.permission.SEND_SMS)) }
    // Step 27：收短信（短信接收触发器用）
    var receiveSmsGranted by remember { mutableStateOf(isPermissionGranted(context, Manifest.permission.RECEIVE_SMS)) }
    var locationGranted by remember {
        mutableStateOf(isPermissionGranted(context, Manifest.permission.ACCESS_FINE_LOCATION))
    }
    val btPerms = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        } else {
            emptyList()
        }
    }
    var btGranted by remember {
        mutableStateOf(btPerms.isEmpty() || btPerms.all { isPermissionGranted(context, it) })
    }
    var canWriteSettings by remember { mutableStateOf(Settings.System.canWrite(context)) }
    // 精确闹钟（SCHEDULE_EXACT_ALARM；安卓14+/澎湃对非闹钟类应用默认拒绝，未授予时定时走降级闹钟、可能严重延迟）
    var exactAlarmGranted by remember { mutableStateOf(canScheduleExactAlarms(context)) }
    // 路线 3：Termux 联动（com.termux.permission.RUN_COMMAND 运行时权限；Termux 未装则引导安装）
    var termuxState by remember { mutableStateOf(com.pyassist.api.TermuxBridge.permissionState(context)) }
    val termuxPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        termuxState = com.pyassist.api.TermuxBridge.permissionState(context)
    }
    // 所有文件访问（MANAGE_EXTERNAL_STORAGE，读 Gadgetbridge 健康数据导出等共享文件）
    var allFilesAccess by remember {
        mutableStateOf(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager() else true
        )
    }
    // P1 权限沙箱：收紧存量脚本（无插件上下文的高危调用也拦）
    var scriptPermStrict by remember { mutableStateOf(PermissionGate.strictEnabled(context)) }
    var pluginList by remember { mutableStateOf(emptyList<com.pyassist.data.PluginStore.PluginInfo>()) }
    LaunchedEffect(Unit) {
        pluginList = runCatching {
            val ep = dagger.hilt.android.EntryPointAccessors.fromApplication(
                context.applicationContext, com.pyassist.di.AppEntryPoint::class.java
            )
            ep.pluginStore().list()
        }.getOrDefault(emptyList())
    }
    val extPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        smsGranted = isPermissionGranted(context, Manifest.permission.SEND_SMS)
        receiveSmsGranted = isPermissionGranted(context, Manifest.permission.RECEIVE_SMS)
        locationGranted = isPermissionGranted(context, Manifest.permission.ACCESS_FINE_LOCATION)
        btGranted = btPerms.isEmpty() || btPerms.all { isPermissionGranted(context, it) }
    }
    // 从系统授权页返回后（ON_RESUME）刷新授权状态
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notifyListenerEnabled = isNotifyListenerEnabled(context)
                accessibilityEnabled = isAccessibilityServiceEnabled(context)
                smsGranted = isPermissionGranted(context, Manifest.permission.SEND_SMS)
                receiveSmsGranted = isPermissionGranted(context, Manifest.permission.RECEIVE_SMS)
                locationGranted = isPermissionGranted(context, Manifest.permission.ACCESS_FINE_LOCATION)
                btGranted = btPerms.isEmpty() || btPerms.all { isPermissionGranted(context, it) }
                canWriteSettings = Settings.System.canWrite(context)
                exactAlarmGranted = canScheduleExactAlarms(context)
                allFilesAccess = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Environment.isExternalStorageManager()
                } else true
                termuxState = com.pyassist.api.TermuxBridge.permissionState(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        topBar = {
            LiquidTopBar(title = "权限与授权", onBack = onBack)
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            SettingsContentScope {
            SettingsGroupHeader("自动化授权")

            SettingsCard {
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("通知监听", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (notifyListenerEnabled) "已授权，通知触发器可正常工作"
                        else "未授权，通知触发器不会工作",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (notifyListenerEnabled) MaterialTheme.colorScheme.onSurfaceVariant
                        else MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                TextButton(onClick = {
                    context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                }) {
                    Text(if (notifyListenerEnabled) "管理" else "去授权")
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("无障碍服务", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (accessibilityEnabled) "已授权，脚本可读屏幕文字、模拟点击"
                        else "未授权，accessibility API 将返回 None",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (accessibilityEnabled) MaterialTheme.colorScheme.onSurfaceVariant
                        else MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                TextButton(onClick = {
                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }) {
                    Text(if (accessibilityEnabled) "管理" else "去授权")
                }
            }
            }

            SettingsGroupHeader("运行时权限")

            SettingsCard {

            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("扩展权限", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "发短信 ${if (smsGranted) "已授权" else "未授权"} · 收短信 ${if (receiveSmsGranted) "已授权" else "未授权"} · " +
                            "定位 ${if (locationGranted) "已授权" else "未授权"} · " +
                            "蓝牙 ${if (btGranted) "已授权" else "未授权"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (smsGranted && receiveSmsGranted && locationGranted && btGranted) MaterialTheme.colorScheme.onSurfaceVariant
                        else MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                TextButton(onClick = {
                    if (smsGranted && receiveSmsGranted && locationGranted && btGranted) {
                        // 全部已授权时再发申请系统不弹窗（死端），改跳应用详情页供查看/撤销
                        context.startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:${context.packageName}")
                            )
                        )
                    } else {
                        extPermLauncher.launch(
                            arrayOf(
                                Manifest.permission.SEND_SMS,
                                Manifest.permission.RECEIVE_SMS,
                                Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION
                            ) + btPerms.toTypedArray()
                        )
                    }
                }) {
                    Text(if (smsGranted && receiveSmsGranted && locationGranted && btGranted) "管理" else "去授权")
                }
            }

            // Termux 联动（路线 3：agent 把重型 shell 任务委托给本机 Termux；dangerous 运行时权限）
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Termux 联动", style = MaterialTheme.typography.titleMedium)
                    Text(
                        when (termuxState) {
                            com.pyassist.api.TermuxBridge.State.READY -> "● 已就绪，agent 可委托 Termux 跑重型命令"
                            com.pyassist.api.TermuxBridge.State.NOT_GRANTED -> "未授权，termux_run 工具不可用"
                            else -> "未安装 Termux——从 F-Droid 安装后可启用（Play 商店版已停更）"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (termuxState == com.pyassist.api.TermuxBridge.State.READY)
                            MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                TextButton(onClick = {
                    when (termuxState) {
                        com.pyassist.api.TermuxBridge.State.NOT_GRANTED ->
                            termuxPermLauncher.launch(com.pyassist.api.TermuxBridge.PERMISSION)
                        com.pyassist.api.TermuxBridge.State.NOT_INSTALLED ->
                            context.startActivity(Intent(Intent.ACTION_VIEW,
                                Uri.parse("https://f-droid.org/en/packages/com.termux/")))
                        else -> {}
                    }
                }) {
                    Text(
                        when (termuxState) {
                            com.pyassist.api.TermuxBridge.State.NOT_GRANTED -> "去授权"
                            com.pyassist.api.TermuxBridge.State.NOT_INSTALLED -> "去安装"
                            else -> "管理"
                        }
                    )
                }
            }
            }

            SettingsGroupHeader("特殊权限")

            SettingsCard {

            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("写入系统设置", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (canWriteSettings) "已授权，脚本可改系统亮度" else "未授权，device.set_brightness 将返回 False",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (canWriteSettings) MaterialTheme.colorScheme.onSurfaceVariant
                        else MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                TextButton(onClick = {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_WRITE_SETTINGS,
                            Uri.parse("package:${context.packageName}")
                        )
                    )
                }) {
                    Text(if (canWriteSettings) "管理" else "去授权")
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("所有文件访问", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (allFilesAccess) "已授权，脚本可读写共享存储" else "未授权，读手环数据导出等共享文件需要先授权",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (allFilesAccess) MaterialTheme.colorScheme.onSurfaceVariant
                        else MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                TextButton(onClick = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:${context.packageName}")
                            )
                        )
                    }
                }) {
                    Text(if (allFilesAccess) "管理" else "去授权")
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("精确闹钟", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (exactAlarmGranted) "已授权，定时任务准点触发"
                        else "未授权，定时任务到点可能严重延迟（安卓14+/澎湃默认关闭）；若授权后仍不准请完成下方保活设置",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (exactAlarmGranted) MaterialTheme.colorScheme.onSurfaceVariant
                        else MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                TextButton(onClick = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                Uri.parse("package:${context.packageName}")
                            )
                        )
                    }
                }) {
                    Text(if (exactAlarmGranted) "管理" else "去授权")
                }
            }
            }

            SettingsGroupHeader("脚本权限")

            SettingsCard {
            // 收紧存量脚本：默认关=普通脚本全权（自用现状）；开启后未声明插件权限的高危调用会被拦
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("收紧存量脚本", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "开启后，普通脚本（无插件声明）访问无障碍/通知/剪贴板/弹窗/Shizuku/Termux/跨设备 也会被拦",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                Switch(
                    checked = scriptPermStrict,
                    onCheckedChange = { checked ->
                        PermissionGate.setStrictEnabled(context, checked)
                        scriptPermStrict = checked
                    }
                )
            }
            }

            if (pluginList.isNotEmpty()) {
            SettingsCard {
                pluginList.forEach { p ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                    ) {
                        Text(
                            listOfNotNull(p.manifest?.icon?.takeIf { it.isNotBlank() }, "${p.id}  v${p.version}").joinToString(" "),
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            p.manifest?.let { m ->
                                if (m.permissions.isEmpty()) "未声明权限（高危能力全禁）"
                                else "权限：" + m.permissions.joinToString { it.wire }
                            } ?: (p.manifestError ?: ""),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                    }
                }
            }
            }

            SettingsGroupHeader("后台存活")

            SettingsCard {

            // 保活设置入口（通知权限/电池优化白名单/自启动引导页）
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenKeepAlive)
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("保活设置", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "通知权限、电池优化白名单、自启动",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            }
            }
        }
    }
}

/** 通知监听授权状态：本 App 是否在系统已启用的监听列表中。 */
private fun isNotifyListenerEnabled(context: Context): Boolean =
    NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

/** 运行时权限授权状态（checkSelfPermission）。 */
private fun isPermissionGranted(context: Context, permission: String): Boolean =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

/** 精确闹钟授权状态（API 31 以下无需授权，恒 true）。 */
private fun canScheduleExactAlarms(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

/** 无障碍授权状态：ENABLED_ACCESSIBILITY_SERVICES 列表是否包含本服务（全名/短名两种格式都匹配）。 */
private fun isAccessibilityServiceEnabled(context: Context): Boolean {
    val component = ComponentName(context, PyAccessibilityService::class.java)
    val full = component.flattenToString()           // com.pyassist/com.pyassist.api.accessibility.PyAccessibilityService
    val short = component.flattenToShortString()     // com.pyassist/.api.accessibility.PyAccessibilityService
    val enabled = Settings.Secure.getString(
        context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    ) ?: return false
    return enabled.split(':').any { it.equals(full, ignoreCase = true) || it.equals(short, ignoreCase = true) }
}

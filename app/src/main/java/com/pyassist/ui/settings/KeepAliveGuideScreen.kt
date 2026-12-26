package com.pyassist.ui.settings

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.pyassist.ui.theme.ContentCard
import com.pyassist.ui.theme.LiquidTopBar
import com.pyassist.ui.theme.StatusColors

/** 保活引导页：逐项展示 通知权限/电池优化/自启动 三项状态并提供跳转；首次启动自动弹出，设置页常驻入口。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KeepAliveGuideScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var notificationGranted by remember { mutableStateOf(KeepAliveChecker.isNotificationGranted(context)) }
    var batteryIgnored by remember { mutableStateOf(KeepAliveChecker.isIgnoringBatteryOptimizations(context)) }

    // 从系统设置页返回（ON_RESUME）时刷新状态
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notificationGranted = KeepAliveChecker.isNotificationGranted(context)
                batteryIgnored = KeepAliveChecker.isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 13+ 通知权限走运行时申请
    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        notificationGranted = granted || KeepAliveChecker.isNotificationGranted(context)
    }

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = "保活设置",
                onBack = onBack
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                "为保证脚本在后台稳定执行，请完成以下三项授权：",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            KeepAliveItem(
                title = "通知权限",
                description = "用于显示引擎常驻通知与脚本结果通知",
                granted = notificationGranted,
                pendingText = "未授权"
            ) {
                if (Build.VERSION.SDK_INT >= 33) {
                    notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }

            KeepAliveItem(
                title = "电池优化白名单",
                description = "加入白名单后系统不会因省电策略杀死引擎进程",
                granted = batteryIgnored,
                pendingText = "未加入"
            ) {
                try {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:${context.packageName}")
                        )
                    )
                } catch (_: Exception) {
                    // 个别 ROM 不支持该弹窗，退化到应用详情页
                    openAppDetails(context)
                }
            }

            KeepAliveItem(
                title = "自启动权限",
                description = "各厂商 ROM 自行管理，系统无法检测，请到厂商设置页手动允许后自行确认",
                granted = KeepAliveChecker.isAutoStartGranted(),
                pendingText = "请手动确认"
            ) {
                openAutoStartSettings(context)
            }
        }
    }
}

/** 单项保活状态卡片：打勾/警示图标 + 说明 + 跳转按钮（已完成的隐藏按钮）。 */
@Composable
private fun KeepAliveItem(
    title: String,
    description: String,
    granted: Boolean,
    pendingText: String,
    onAction: () -> Unit
) {
    ContentCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = if (granted) Icons.Default.CheckCircle else Icons.Default.Warning,
                contentDescription = null,
                tint = if (granted) StatusColors.success else MaterialTheme.colorScheme.error
            )
            Column(modifier = Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(
                    description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )
                Text(
                    if (granted) "已完成" else pendingText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (granted) StatusColors.success else MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
            if (!granted) {
                TextButton(onClick = onAction) { Text("去开启") }
            }
        }
    }
}

/** 厂商自启动设置页跳转：逐个 intent 尝试，全部失败退到应用详情页。 */
fun openAutoStartSettings(ctx: Context) {
    val intents = listOf(
        Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
        Intent().setComponent(ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")),
        Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
        Intent().setComponent(ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")),
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))
    )
    for (i in intents) {
        try {
            ctx.startActivity(i)
            return
        } catch (_: Exception) {
        }
    }
}

/** 应用详情页（兜底跳转）。 */
private fun openAppDetails(ctx: Context) {
    try {
        ctx.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))
        )
    } catch (_: Exception) {
    }
}

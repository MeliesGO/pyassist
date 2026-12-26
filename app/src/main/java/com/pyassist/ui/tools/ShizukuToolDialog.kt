package com.pyassist.ui.tools

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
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
import androidx.compose.ui.unit.dp
import com.pyassist.api.ShizukuBridge
import com.pyassist.ui.theme.GlassDialog

/**
 * Shizuku 工具弹窗（工具页「脚本环境」组的条目落点；不新增路由——并行任务纪律不改 PyNavHost）：
 * 状态展示（未安装/未启动/未授权/就绪）+ 授权引导 + 脚本调用开关（默认关）。
 * 状态刷新靠 ShizukuBridge 状态监听（binder 收发/死亡/授权结果回流），回调只写 snapshot state。
 */
@Composable
fun ShizukuToolDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var st by remember { mutableStateOf(ShizukuBridge.state(context)) }
    var enabled by remember { mutableStateOf(ShizukuBridge.isEnabled(context)) }
    var rationale by remember { mutableStateOf(ShizukuBridge.shouldShowRationale()) }

    DisposableEffect(Unit) {
        val listener: () -> Unit = {
            st = ShizukuBridge.state(context)
            enabled = ShizukuBridge.isEnabled(context)
            rationale = ShizukuBridge.shouldShowRationale()
        }
        ShizukuBridge.addStateListener(listener)
        onDispose { ShizukuBridge.removeStateListener(listener) }
    }

    val openShizukuApp = {
        runCatching {
            context.packageManager.getLaunchIntentForPackage(ShizukuBridge.PACKAGE)
        }.getOrNull()?.let { runCatching { context.startActivity(it) } }
        Unit
    }

    GlassDialog(onDismissRequest = onDismiss) {
        Text("Shizuku", style = MaterialTheme.typography.headlineSmall)
        // 状态行（uid 2000=adb / 0=root）
        Text(
            text = when (st) {
                ShizukuBridge.State.NOT_INSTALLED -> "未安装 Shizuku"
                ShizukuBridge.State.NOT_RUNNING -> "已安装，服务未启动"
                ShizukuBridge.State.NOT_AUTHORIZED -> "服务运行中，未授权 PyAssist"
                ShizukuBridge.State.READY -> "● 就绪（uid=${ShizukuBridge.uid()}，服务 v${ShizukuBridge.serverVersion()}）"
            },
            style = MaterialTheme.typography.bodyMedium,
            color = if (st == ShizukuBridge.State.READY) MaterialTheme.colorScheme.onSurface
            else MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(top = 8.dp)
        )
        // 引导说明
        Text(
            text = when (st) {
                ShizukuBridge.State.NOT_INSTALLED ->
                    "Shizuku 让脚本以 shell（uid 2000）身份执行 cmd/input/settings/appops/pm 等命令，无需 root。" +
                        "安装后需用 ADB 或无线调试（Android 11+）启动一次，重启手机后要在 Shizuku 里重新启动。"
                ShizukuBridge.State.NOT_RUNNING ->
                    "打开 Shizuku 应用启动服务（ADB/无线调试）。重启手机后服务会停，需重新启动。"
                ShizukuBridge.State.NOT_AUTHORIZED ->
                    if (rationale) "此前选择了「拒绝且不再询问」——请打开 Shizuku 应用，在「已授权应用」里手动允许 PyAssist。"
                    else "点「去授权」弹出 Shizuku 授权框，允许后脚本即可使用。"
                ShizukuBridge.State.READY ->
                    "授权后脚本能碰系统面，谨慎开启；每次调用都记入审计日志（filesDir/logs/shizuku_audit.log）。" +
                        "脚本用法：from pyext import shizuku → shizuku.run(\"cmd\")"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp)
        )
        // 脚本调用开关（仅就绪时可开；状态掉到非就绪时展示态跟随）
        if (st == ShizukuBridge.State.READY) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("允许脚本使用 Shizuku", style = MaterialTheme.typography.bodyMedium)
                Switch(
                    checked = enabled,
                    onCheckedChange = {
                        ShizukuBridge.setEnabled(context, it)
                        enabled = ShizukuBridge.isEnabled(context)
                    }
                )
            }
        }
        // 动作行
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.End
        ) {
            when (st) {
                ShizukuBridge.State.NOT_INSTALLED -> TextButton(onClick = {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/")))
                    }
                }) { Text("去安装") }
                ShizukuBridge.State.NOT_RUNNING -> TextButton(onClick = openShizukuApp) { Text("打开 Shizuku") }
                ShizukuBridge.State.NOT_AUTHORIZED -> TextButton(onClick = {
                    if (!ShizukuBridge.requestPermission()) openShizukuApp()
                }) { Text(if (rationale) "打开 Shizuku" else "去授权") }
                ShizukuBridge.State.READY -> TextButton(onClick = openShizukuApp) { Text("管理") }
            }
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    }
}

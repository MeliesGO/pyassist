package com.pyassist.ui.lock

import android.app.Activity
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat

/** 启动锁设置存储（SharedPreferences，默认关）。 */
object AppLock {
    private const val PREFS = "app_lock"
    private const val KEY_ENABLED = "enabled"

    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /** 框架 BiometricPrompt（android.hardware.biometrics）需 API 28+。 */
    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
}

/**
 * 锁定占位页：只显示锁图标与"点击解锁"，不渲染任何脚本内容。
 * 进入即弹框架 BiometricPrompt（API 30+ 用 setAllowedAuthenticators(BIOMETRIC_WEAK or
 * DEVICE_CREDENTIAL)，28/29 退化 setDeviceCredentialAllowed）；认证成功回调 onUnlocked，
 * 失败/取消停留在本页，可点按钮重试。
 */
@Composable
fun AppLockScreen(onUnlocked: () -> Unit) {
    val context = LocalContext.current
    val cancelSignal = remember { CancellationSignal() }

    fun authenticate() {
        val activity = context as? Activity ?: return
        val builder = BiometricPrompt.Builder(activity)
            .setTitle("PyAssist 已锁定")
            .setSubtitle("验证身份以继续")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_WEAK or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
        } else {
            @Suppress("DEPRECATION")
            builder.setDeviceCredentialAllowed(true)
        }
        builder.build().authenticate(
            cancelSignal,
            ContextCompat.getMainExecutor(context),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onUnlocked()
                }
                // 失败/取消/错误：不做处理，停留在占位页，用户点"点击解锁"重试
            }
        )
    }

    LaunchedEffect(Unit) { authenticate() }
    DisposableEffect(Unit) { onDispose { cancelSignal.cancel() } }

    // 透出全局极光底（PyAssistTheme 铺设在内容之下），解锁内容收进中央 Hero 卡（静态玻璃观感例外）
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        com.pyassist.ui.theme.ContentCard(modifier = Modifier.padding(horizontal = 40.dp)) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    Icons.Default.Lock,
                    contentDescription = "已锁定",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(52.dp)
                )
                Text(
                    "PyAssist 已锁定",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(top = 16.dp)
                )
                Button(onClick = { authenticate() }, modifier = Modifier.padding(top = 24.dp)) {
                    Text("点击解锁")
                }
            }
        }
    }
}

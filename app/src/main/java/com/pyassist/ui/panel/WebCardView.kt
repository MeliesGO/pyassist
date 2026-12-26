package com.pyassist.ui.panel

import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

/**
 * 网页卡渲染（封闭卡型 web）：CardShell + 标题行 + AndroidView(WebView)。
 * WebView 是重量级原生组件，刻意不做成组合卡原语（原语树无法管理其生命周期）。
 * 仅载 http/https；JS 与 DOM storage 开启（本地 dashboard/Home Assistant 需要）。
 * 注意：WebView 区域的手势被原生视图消费，长按菜单只能从标题行触发。
 */
@Composable
fun WebCardView(card: WebCard2, act: CardActions) {
    CardShell(onLongClick = act.menu) {
        Column(Modifier.fillMaxWidth()) {
            if (card.label.isNotBlank() || card.icon.isNotBlank()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (card.icon.isNotBlank()) {
                        IconBadge(card.icon, size = PanelBadgeSize)
                        Spacer(Modifier.size(10.dp))
                    }
                    Text(
                        card.label,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
            if (!card.url.startsWith("http://") && !card.url.startsWith("https://")) {
                Text(
                    "网页地址无效（仅支持 http/https）: ${card.url.ifBlank { "（空）" }}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            } else {
                WebViewContent(url = card.url, height = card.height.coerceIn(80, 800))
            }
        }
    }
}

/** 内嵌 WebView：顶部细进度条；url 变更触发 reload；离开组合即 destroy 防泄漏。 */
@Composable
private fun WebViewContent(url: String, height: Int) {
    var progress by remember { mutableIntStateOf(100) }
    var webView by remember { mutableStateOf<WebView?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            webView?.stopLoading()
            webView?.destroy()
            webView = null
        }
    }
    Column(Modifier.fillMaxWidth()) {
        if (progress < 100) {
            LinearProgressIndicator(
                progress = { progress / 100f },
                modifier = Modifier.fillMaxWidth().height(2.dp)
            )
        }
        AndroidView(
            factory = { ctx ->
                WebView(ctx).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    // 站内跳转留在 WebView 内（默认实现会甩给浏览器）
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = false
                    }
                    webChromeClient = object : WebChromeClient() {
                        override fun onProgressChanged(view: WebView, newProgress: Int) {
                            progress = newProgress
                        }
                    }
                    loadUrl(url)
                    webView = this
                }
            },
            update = { vw ->
                if (vw.url != url) vw.loadUrl(url)
            },
            modifier = Modifier.fillMaxWidth().height(height.dp)
        )
    }
}

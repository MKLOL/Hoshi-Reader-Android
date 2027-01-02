package moe.antimony.hoshi.features.anki

import android.annotation.SuppressLint
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.sync.http.HttpSyncSettings
import moe.antimony.hoshi.features.sync.http.HttpSyncSettingsRepository
import moe.sui.booksync.StudyBridge
import org.json.JSONObject

private const val ORIGIN = "https://study.seiun.invalid"

@Composable
internal fun StudyScreen(repository: HttpSyncSettingsRepository, onClose: () -> Unit, onSetup: () -> Unit) {
    val active: HttpSyncSettings? by repository.settings.collectAsState(initial = null)
    val account = active ?: return
    val available = remember { WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) }
    if (!available || !account.isConfigured) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(if (available) R.string.study_connect else R.string.study_update_webview))
                if (available) Button(onClick = onSetup) { Text(stringResource(R.string.study_setup)) }
                Button(onClick = onClose) { Text(stringResource(R.string.action_done)) }
            }
        }
        return
    }
    val bridge = remember(account.account) { StudyBridge(repository.transportFor(account), account.account) }
    StudyPage(bridge, onClose)
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun StudyPage(bridge: StudyBridge, onClose: () -> Unit) {
    key(bridge) {
        val scope = rememberCoroutineScope()
        AndroidView(
            modifier = Modifier.fillMaxSize().safeDrawingPadding(),
            factory = { context ->
                WebView(context).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.blockNetworkLoads = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                    }
                    WebViewCompat.addWebMessageListener(this, "SeiunCards", setOf(ORIGIN)) { _, msg, _, main, proxy ->
                        val raw = msg.data ?: return@addWebMessageListener
                        if (!main || raw.length > 12000) return@addWebMessageListener
                        val req = runCatching { JSONObject(raw) }.getOrNull() ?: return@addWebMessageListener
                        if (req.optString("op") == "close") {
                            onClose()
                            return@addWebMessageListener
                        }
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                val reply = JSONObject().put("id", req.optString("id"))
                                try {
                                    reply.put("result", bridge.run(req.getString("op"), req.optString("key"), req.optString("value")))
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    reply.put("error", true)
                                }
                                reply.toString()
                            }
                            proxy.postMessage(result)
                        }
                    }
                    val html = context.assets.open("study.html").bufferedReader().use { it.readText() }
                    loadDataWithBaseURL(ORIGIN + "/", html, "text/html", "UTF-8", null)
                }
            },
            onRelease = { it.stopLoading(); it.destroy() },
        )
    }
}

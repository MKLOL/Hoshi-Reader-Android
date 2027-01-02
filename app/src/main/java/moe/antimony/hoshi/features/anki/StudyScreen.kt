package moe.antimony.hoshi.features.anki

import android.annotation.SuppressLint
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import moe.antimony.hoshi.features.report.BugReportDialog
import moe.antimony.hoshi.features.report.ReportArea
import moe.antimony.hoshi.features.report.captureAppWindow
import moe.antimony.hoshi.features.report.encodeScreenshot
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
internal fun StudyScreen(
    repository: HttpSyncSettingsRepository, anki: AnkiRepository,
    isCurrent: () -> Boolean, onClose: () -> Unit, onSetup: () -> Unit,
) {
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
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        StudyUploadStatus(anki)
        StudyPage(bridge, isCurrent, onClose = onClose)
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun StudyPage(
    bridge: StudyBridge,
    isCurrent: () -> Boolean = { true },
    reportDialog: @Composable (ByteArray?, () -> Unit) -> Unit = { screenshot, close ->
        BugReportDialog(
            close = close, canCapture = isCurrent, initialArea = ReportArea.Anki, initialScreenshot = screenshot,
        )
    },
    onClose: () -> Unit,
) {
    key(bridge) {
        val scope = rememberCoroutineScope()
        val activity = LocalActivity.current
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val current by rememberUpdatedState(isCurrent)
        var reporting by remember { mutableStateOf(false) }
        var screenshot by remember { mutableStateOf<ByteArray?>(null) }
        var capturing by remember { mutableStateOf(false) }
        AndroidView(
            modifier = Modifier.fillMaxSize().safeDrawingPadding(),
            factory = { context ->
                WebView(context).apply {
                    // WebView derives CSS viewport height from its own LayoutParams. Compose
                    // measures the parent exactly, but leaving this child WRAP_CONTENT can
                    // collapse the entire scrollable review surface into its two toolbars.
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                    )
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
                        if (req.optString("op") == "report") {
                            fun visible() = current() && lifecycle.currentState == Lifecycle.State.RESUMED &&
                                isShown && hasWindowFocus() && windowVisibility == android.view.View.VISIBLE
                            val allowed = !capturing && !reporting && activity != null && visible()
                            proxy.postMessage(JSONObject().put("id", req.optString("id")).put("result", allowed).toString())
                            if (allowed) scope.launch {
                                capturing = true
                                try {
                                    // The web menu is closed before this message. Wait for the surface to present it.
                                    withFrameNanos { }
                                    if (!visible()) return@launch
                                    val image = try {
                                        captureAppWindow(activity.window)?.let { encodeScreenshot(it) }
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (_: Exception) {
                                        null // Keep manual capture available in the report form.
                                    }
                                    if (visible()) {
                                        screenshot = image
                                        reporting = true
                                    }
                                } finally {
                                    capturing = false
                                }
                            }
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
        if (reporting && current()) {
            reportDialog(screenshot) {
                reporting = false
                screenshot = null
            }
        }
    }
}

package moe.antimony.hoshi

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import moe.antimony.hoshi.features.reader.ReaderSettings
import moe.antimony.hoshi.features.reader.applyReaderSettingsEdit
import moe.antimony.hoshi.features.reader.usesDarkInterface
import moe.antimony.hoshi.features.reader.usesDarkSystemBarIcons
import moe.antimony.hoshi.features.update.DownloadedUpdatePrompt
import moe.antimony.hoshi.features.news.NewsSharedUrl
import moe.antimony.hoshi.features.update.UpdateConfig
import moe.antimony.hoshi.navigation.AppShell
import moe.antimony.hoshi.ui.theme.HoshiReaderTheme
import moe.antimony.hoshi.features.podcasts.PodcastKeys
import moe.antimony.hoshi.features.sync.http.HttpSyncOnboarding

class MainActivity : ComponentActivity() {
    private var pendingVideoUri by mutableStateOf<Uri?>(null)
    private var pendingImportUri by mutableStateOf<Uri?>(null)
    private var pendingPodcasts by mutableStateOf(false)
    private var pendingNewsUrl by mutableStateOf<String?>(null)
    private var readerKeyEventHandler: ((KeyEvent) -> Boolean)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            // Recents delivers the original intent again after Back closed the app. It was handled then.
            if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) {
                handleFileIntent(intent)
                pendingNewsUrl = intent.sharedNewsUrl()
                pendingPodcasts = intent.getBooleanExtra(PodcastKeys.OPEN_EXTRA, false)
            }
        } else {
            pendingVideoUri = savedInstanceState.getString("pendingVideoUri")?.let(Uri::parse)
            pendingImportUri = savedInstanceState.getString("pendingImportUri")?.let(Uri::parse)
            pendingNewsUrl = savedInstanceState.getString("pendingNewsUrl")
            pendingPodcasts = savedInstanceState.getBoolean("pendingPodcasts")
        }
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        setContent {
            val appContainer = remember { (application as HoshiApplication).appContainer }
            val readerSettingsRepository = appContainer.readerSettingsRepository
            val scope = rememberCoroutineScope()
            var readerSettings by remember { mutableStateOf<ReaderSettings?>(null) }
            LaunchedEffect(readerSettingsRepository) {
                readerSettingsRepository.settings.collect { settings ->
                    readerSettings = settings
                }
            }
            val systemDark = isSystemInDarkTheme()
            val loadedReaderSettings = readerSettings
            val darkTheme = loadedReaderSettings?.usesDarkInterface(systemDark) ?: systemDark
            val useDarkSystemBarIcons = loadedReaderSettings?.usesDarkSystemBarIcons(systemDark) ?: !systemDark
            CompositionLocalProvider(LocalHoshiAppContainer provides appContainer) {
                HoshiReaderTheme(
                    darkTheme = darkTheme,
                    eInkMode = loadedReaderSettings?.eInkMode ?: false,
                    useDarkSystemBarIcons = useDarkSystemBarIcons,
                ) {
                    val loadedReaderSettings = readerSettings ?: return@HoshiReaderTheme
                    AppShell(
                        pendingPodcasts = pendingPodcasts,
                        onPendingPodcastsConsumed = { pendingPodcasts = false },
                        pendingVideoUri = pendingVideoUri,
                        onPendingVideoConsumed = { pendingVideoUri = null },
                        pendingImportUri = pendingImportUri,
                        onPendingImportConsumed = { pendingImportUri = null },
                        pendingNewsUrl = pendingNewsUrl,
                        onPendingNewsUrlConsumed = { pendingNewsUrl = null },
                        readerSettings = loadedReaderSettings,
                        onReaderSettingsChange = { settings ->
                            readerSettings = applyReaderSettingsEdit(
                                readerSettings ?: loadedReaderSettings, loadedReaderSettings, settings,
                            )
                            scope.launch {
                                readerSettingsRepository.update { current ->
                                    applyReaderSettingsEdit(current, loadedReaderSettings, settings)
                                }
                            }
                        },
                        onReaderKeyEventHandlerChange = { handler ->
                            readerKeyEventHandler = handler
                        }
                    )
                    HttpSyncOnboarding()
                    if (UpdateConfig.AUTO_UPDATE_ENABLED) {
                        DownloadedUpdatePrompt()
                    }
                }
            }
        }
    }

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (readerKeyEventHandler?.invoke(event) == true) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("pendingVideoUri", pendingVideoUri?.toString())
        outState.putString("pendingImportUri", pendingImportUri?.toString())
        outState.putString("pendingNewsUrl", pendingNewsUrl)
        outState.putBoolean("pendingPodcasts", pendingPodcasts)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(PodcastKeys.OPEN_EXTRA, false)) pendingPodcasts = true
        handleFileIntent(intent)
        intent.sharedNewsUrl()?.let { pendingNewsUrl = it }
    }

    private fun handleFileIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        val video = intent.type?.startsWith("video/") == true || intent.component?.className == "$packageName.OpenVideo"
        if (video) {
            if (BuildConfig.VIDEO_PLAYER && uri.scheme == "content") pendingVideoUri = uri
        } else pendingImportUri = uri
    }

    /** A link shared from a browser ("Save as article" share target). */
    private fun Intent?.sharedNewsUrl(): String? =
        this?.takeIf { action == Intent.ACTION_SEND }?.let { NewsSharedUrl.extract(it.getStringExtra(Intent.EXTRA_TEXT)) }
}

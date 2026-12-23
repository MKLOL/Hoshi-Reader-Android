package moe.antimony.hoshi.features.dictionary

import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.future.await
import kotlinx.serialization.json.JsonPrimitive
import moe.antimony.hoshi.features.reader.ReaderSelectionData

internal data class MangaTapLookup(
    val selection: ReaderSelectionData,
    val popup: LookupPopupItem?,
    val generation: Long,
    val arguments: String,
)

// A blocked native query can finish in the background. Queue at most one active word query
// for this lane, and skip work already cancelled by another tap.
private val tapLookupExecutor = Dispatchers.IO.limitedParallelism(1).asExecutor()

/** Installed before the reader navigates. Each actual page binds its own dictionary callbacks. */
internal class MangaPopupBridge {
    // Generation numbers stay unique for the lifetime of this WebView, across pages and settings.
    val callbacks = PopupWebViewCallbackHolder(PopupWebViewCallbacks())
    @Volatile private var active: PopupWebViewBridge? = null
    @Volatile private var resources: PopupMessageWebViewClient? = null

    @Volatile var lookupAtTap: ((ReaderSelectionData) -> MangaTapLookup?)? = null
    private var cachedLookupAtTap: ((ReaderSelectionData) -> MangaTapLookup?)? = null

    @Synchronized fun installTapLookups(
        cached: (ReaderSelectionData) -> MangaTapLookup?,
        lookup: (ReaderSelectionData) -> MangaTapLookup?,
    ) {
        cachedLookupAtTap = cached
        lookupAtTap = lookup
    }

    private class Tap(val result: CompletableFuture<MangaTapLookup?>) {
        var presented: MangaTapLookup? = null
    }
    private var latestSelection: ReaderSelectionData? = null
    private var tapDismissed = false
    private var currentTap: Tap? = null

    suspend fun resolved(selection: ReaderSelectionData): MangaTapLookup? {
        val tap = synchronized(this) {
            // A newer WebView tap or an explicit dismissal can already be queued while Android
            // handles the older message. Returning a cache miss here would repeat a superseded query.
            if (tapDismissed || (latestSelection != null && latestSelection != selection)) {
                throw CancellationException("Selection changed")
            }
            currentTap ?: return null
        }
        val result = try {
            tap.result.await()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            synchronized(this) {
                if (tapDismissed || currentTap !== tap) throw CancellationException("Selection changed")
                currentTap = null
            }
            return null
        }
        synchronized(this) {
            if (tapDismissed || currentTap !== tap) throw CancellationException("Selection changed")
            if (tap.presented?.popup == null) currentTap = null
        }
        return result
    }

    // Only the matching native popup may bind actions to what the tap already drew.
    @Synchronized fun claimTap(popup: LookupPopupItem): MangaTapLookup? {
        if (tapDismissed) return null
        val tap = currentTap?.presented?.takeIf { it.popup?.id == popup.id && it.selection == popup.state.selection }
            ?: return null
        currentTap = null
        return tap
    }

    // Give a warm result part of one frame to arrive. A dictionary rebuild or a media read
    // can hold the native lock much longer. The reader then awaits the same lookup off the tap path.
    fun resolveWord(selection: ReaderSelectionData): String? {
        val tap = synchronized(this) {
            latestSelection = selection
            tapDismissed = false
            currentTap?.result?.cancel(false)
            currentTap = null
            val lookup = lookupAtTap ?: return null
            val cached = cachedLookupAtTap?.invoke(selection)
            val result = if (cached != null) CompletableFuture.completedFuture<MangaTapLookup?>(cached)
                else CompletableFuture.supplyAsync({ lookup(selection) }, tapLookupExecutor)
            Tap(result).also { currentTap = it }
        }
        val result = try {
            tap.result.get(8, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            return null
        } catch (_: CancellationException) {
            return null
        } catch (_: ExecutionException) {
            synchronized(this) { if (currentTap === tap) currentTap = null }
            return null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        } ?: return null
        return synchronized(this) {
            if (tapDismissed || currentTap !== tap) return@synchronized null
            tap.presented = result
            result.arguments
        }
    }

    fun bind(bridge: PopupWebViewBridge, resources: PopupMessageWebViewClient) {
        reset()
        this.resources = resources
        active = bridge
    }

    /** Invalidates any in-flight or just-completed tap without uninstalling [lookupAtTap]. */
    @Synchronized fun discardPendingTap() {
        if (latestSelection != null) tapDismissed = true
        currentTap?.result?.cancel(false)
        currentTap = null
    }

    @Synchronized fun clearTapLookup() {
        lookupAtTap = null
        cachedLookupAtTap = null
        latestSelection = null
        tapDismissed = false
        currentTap?.result?.cancel(false)
        currentTap = null
    }

    fun reset() {
        clearTapLookup()
        val previous = active
        active = null
        resources = null
        previous?.release()
    }

    fun owns(bridge: PopupWebViewBridge): Boolean = active === bridge

    fun intercept(view: WebView, request: WebResourceRequest): WebResourceResponse? =
        resources?.shouldInterceptRequest(view, request)

    @JavascriptInterface fun postMessage(message: String) { active?.postMessage(message) }
    @JavascriptInterface fun getEntry(index: Int, generation: Long): String? = active?.getEntry(index, generation)
    @JavascriptInterface fun lookupRedirect(query: String, generation: Long): Int =
        active?.lookupRedirect(query, generation) ?: 0
}

internal data class MangaPopupPage(val webView: WebView, val sequence: Long, val bridge: MangaPopupBridge) {
    fun command(script: String) {
        webView.evaluateJavascript("if (window.hoshiMangaLoadSequence === $sequence) { $script }", null)
    }

    fun evaluate(generation: Long, script: String, reply: ValueCallback<String>?) {
        val source = """(() => {
            if (window.hoshiMangaLoadSequence !== $sequence) return null;
            const w = document.getElementById('hoshi-manga-dictionary')?.contentWindow;
            if (w?.hoshiPopupGeneration === $generation) return w.eval(${JsonPrimitive(script)});
        })()""".trimIndent()
        webView.evaluateJavascript(source, reply)
    }
}

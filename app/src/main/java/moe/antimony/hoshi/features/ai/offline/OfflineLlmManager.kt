package moe.antimony.hoshi.features.ai.offline

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CoroutineStart
import java.io.IOException
import android.content.Context
import moe.antimony.hoshi.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext
import kotlin.math.min

/**
 * App-wide controller for on-device translation: downloads GGUF models, tracks download
 * progress, and owns a single cached [LlamaInference] that it lazily (re)loads when the
 * active model changes.
 *
 * It is an `object` because the loaded native model is a heavyweight, process-global resource
 * — only one should ever be resident. Downloads run on an internal IO-bound scope so they
 * survive screen rotations and navigation; progress is observed via [downloadState].
 */
object OfflineLlmManager {
    /** Subdirectory under `filesDir` that holds the downloaded `.gguf` files. */
    private const val MODELS_DIR = "offline-llm"

    private val downloadMutex = Mutex()
    private val modelFiles = LlmModelCatalog.ALL.associate { it.id to Mutex() }

    /** Progress-emit throttle: emit at most this often, or every [PROGRESS_BYTES] bytes. */
    private const val PROGRESS_INTERVAL_MS = 250L
    private const val PROGRESS_BYTES = 1_024L * 1_024L // ~1 MB

    /** HTTP 416 — a resume range past the end of the file means it's already fully downloaded. */
    private const val HTTP_RANGE_NOT_SATISFIABLE = 416

    /** Long-lived scope for short housekeeping coroutines (model delete). */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _downloadState = MutableStateFlow<ModelDownloadState>(ModelDownloadState.Idle)
    val downloadState: StateFlow<ModelDownloadState> = _downloadState.asStateFlow()

    /**
     * Bumped whenever the set of on-disk models changes (download completed / model deleted).
     * The settings UI keys its `isDownloaded` disk checks on this so they re-run even when
     * [downloadState] lands back on the same value (e.g. Idle → Idle after a delete).
     */
    private val _downloadedRevision = MutableStateFlow(0)
    val downloadedRevision: StateFlow<Int> = _downloadedRevision.asStateFlow()

    /** Live token count + tok/s of the in-flight on-device generation; null when idle. */
    data class GenerationProgress(val tokens: Int, val tokensPerSecond: Double)
    private val _generationProgress = MutableStateFlow<GenerationProgress?>(null)
    val generationProgress: StateFlow<GenerationProgress?> = _generationProgress.asStateFlow()

    /** The single resident model and its id, guarded by [inferenceMutex]. */
    private val inferenceMutex = Mutex()
    private var loaded: LlamaInference? = null
    private var loadedModelId: String? = null

    /** Progress / outcome of the current (or most recent) download. */
    sealed interface ModelDownloadState {
        object Idle : ModelDownloadState
        data class Downloading(
            val model: LlmModel,
            val downloadedBytes: Long,
            val totalBytes: Long,
        ) : ModelDownloadState

        data class Completed(val model: LlmModel) : ModelDownloadState
        data class Failed(val model: LlmModel, val message: String) : ModelDownloadState
    }

    /** Active model path, also used by the opt-in device inference fixture. */
    fun modelFile(context: Context, model: LlmModel): File = File(modelsDir(context), model.fileName)

    private fun modelStorage(context: Context, model: LlmModel) = PinnedModelFiles(
        model, modelFile(context, model), File(File(context.filesDir, MODELS_DIR), model.fileName),
        File(context.noBackupFilesDir, "model-verification"),
        identity = { file ->
            val stat = android.system.Os.stat(file.path)
            listOf(file.absolutePath, stat.st_dev, stat.st_ino, stat.st_size, stat.st_mtim.tv_sec,
                stat.st_mtim.tv_nsec, stat.st_ctim.tv_sec, stat.st_ctim.tv_nsec).joinToString("|")
        },
    )

    private suspend fun availableFile(context: Context, model: LlmModel): File? =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            val storage = modelStorage(context, model)
            // A missing model being downloaded can take hours. Continue to a usable fallback.
            if ((_downloadState.value as? ModelDownloadState.Downloading)?.model == model &&
                !storage.hasInstalledCandidate()) return@withContext null
            modelFiles.getValue(model.id).withLock {
                try {
                    storage.available()
                } catch (_: IOException) {
                    null
                } catch (_: android.system.ErrnoException) {
                    null
                }
            }
        }

    suspend fun isDownloaded(appContext: Context, model: LlmModel): Boolean =
        availableFile(appContext, model) != null

    /** Only migrate recognized catalog files. Preserve other user or future-version files. */
    suspend fun cleanupLegacyInternalModels(context: Context) {
        val legacy = File(context.filesDir, MODELS_DIR)
        if (legacy == modelsDir(context) || !legacy.isDirectory) return
        for (model in LlmModelCatalog.ALL) {
            if (File(legacy, model.fileName).isFile) availableFile(context, model)
        }
    }

    /**
     * Starts (or resumes) downloading [model] via [ModelDownloadService] — a foreground service,
     * so the multi-GB transfer keeps running with the screen off and the app backgrounded. No-op
     * if a download is already in flight.
     */
    fun startDownload(appContext: Context, model: LlmModel) {
        if (_downloadState.value is ModelDownloadState.Downloading) return
        try {
            ModelDownloadService.start(appContext.applicationContext, model.id)
        } catch (e: RuntimeException) {
            downloadFailed(appContext, model)
        }
    }

    internal fun downloadFailed(context: Context, model: LlmModel) {
        _downloadState.value = ModelDownloadState.Failed(model, context.getString(R.string.offline_error_download_failed_generic))
    }

    /**
     * Stops the in-flight download. The `.part` file is intentionally **kept** so the next
     * [startDownload] resumes from where it left off instead of restarting.
     */
    fun cancelDownload(appContext: Context) {
        ModelDownloadService.cancel(appContext.applicationContext)
    }

    /**
     * The actual download work, driven by [ModelDownloadService] (which owns the foreground
     * lifecycle + wake lock). Streams [model] to its `.part` file with range-resume, reporting
     * progress through [onProgress] (notification) and [downloadState] (UI), then atomically
     * renames to the final file on success. On error or cancellation the `.part` file is **kept**
     * so a later attempt resumes; a network/IO error surfaces as [ModelDownloadState.Failed].
     */
    suspend fun runDownload(appContext: Context, model: LlmModel, onProgress: (Long, Long) -> Unit) = downloadMutex.withLock {
        modelFiles.getValue(model.id).withLock { downloadAndVerify(appContext, model, onProgress) }
    }

    private suspend fun downloadAndVerify(appContext: Context, model: LlmModel, onProgress: (Long, Long) -> Unit) {
        val context = appContext.applicationContext
        modelsDir(context).mkdirs()
        val files = modelStorage(context, model)
        val partFile = files.partial
        try {
            if (files.available() != null) {
                _downloadState.value = ModelDownloadState.Completed(model)
                _downloadedRevision.value++
                return
            }
            // Explicit redownload: reclaim a known invalid final file before checking free space.
            files.prepareForDownload()
            val resumeFrom = if (partFile.exists()) partFile.length() else 0L
            _downloadState.value =
                ModelDownloadState.Downloading(model, resumeFrom, model.sizeBytes)
            downloadTo(context, model, partFile, onProgress)
            if (!files.publish(partFile)) {
                partFile.delete()
                throw IOException(context.getString(R.string.offline_error_integrity))
            }
            _downloadState.value = ModelDownloadState.Completed(model)
            _downloadedRevision.value++
        } catch (e: CancellationException) {
            // Stopped by the user: keep the .part file so the next start resumes.
            _downloadState.value = ModelDownloadState.Idle
            throw e
        } catch (e: Exception) {
            // Network/IO failure: keep the .part file so Retry resumes from here.
            _downloadState.value = ModelDownloadState.Failed(model, friendlyMessage(context, e))
        }
    }

    /**
     * Deletes [model] from disk. If that model is the one currently loaded for inference, it is
     * closed first so the native handle (and its mmap of the file) is released before the delete.
     */
    fun deleteDownloadedModel(appContext: Context, model: LlmModel) {
        scope.launch {
            modelFiles.getValue(model.id).withLock {
                inferenceMutex.withLock {
                    if (loadedModelId == model.id) {
                        closeLoadedModel()
                    }
                    modelStorage(appContext, model).remove()
                }
                _downloadedRevision.value++
                val state = _downloadState.value
                if ((state is ModelDownloadState.Completed && state.model == model) ||
                    (state is ModelDownloadState.Failed && state.model == model)) _downloadState.value = ModelDownloadState.Idle
            }
        }
    }

    /**
     * Translates [japaneseText] with the active on-device model, loading it on first use.
     *
     * Model selection: the settings' `activeModelId`, falling back to the first downloaded model
     * if that one isn't present, and throwing [LlamaModelException] if nothing is downloaded.
     *
     * The user content mirrors [moe.antimony.hoshi.features.ai.OpenAiChatClient.buildRequestBody]:
     * `japaneseText` alone when [instruction] is blank, otherwise `"<instruction>\n\n<text>"`.
     */
    suspend fun translate(
        appContext: Context,
        instruction: String,
        japaneseText: String,
        // Headroom for an explanation (translation + grammar/vocab breakdown) AND for a reasoning
        // model (Qwen3.5) to spend tokens on its <think> monologue before the answer — that block
        // is stripped out in LlamaInference, but the budget must cover it or the real answer never
        // gets generated. A translate-only / non-reasoning model still stops at EOG after the short
        // translation, so this larger cap doesn't slow it down.
        maxTokens: Int = 1024,
    ): OfflineTranslationResult {
        val context = appContext.applicationContext
        val (model, file) = resolveActiveModel(context)
        val userContent = if (instruction.isBlank()) {
            japaneseText
        } else {
            "${instruction.trim()}\n\n$japaneseText"
        }
        // Hold [inferenceMutex] across BOTH the (re)load and the generation, so a concurrent
        // deleteDownloadedModel()/model-swap cannot free the native handle mid-translation.
        return inferenceMutex.withLock {
            if (loadedModelId != model.id || loaded == null) {
                // Active model changed (or first load): swap the resident model.
                closeLoadedModel()
                loaded = LlamaInference.load(
                    modelPath = file.path,
                    modelId = model.id,
                    // Use the performance cores, not every core: on a big.LITTLE SoC dragging the
                    // slow efficiency cores into the threadpool makes inference *slower* (the pool
                    // waits on them). Leave ~2 out and cap at 6.
                    nThreads = (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 6),
                    nCtx = min(model.contextLength, 2048),
                )
                loadedModelId = model.id
            }
            _generationProgress.value = null
            try {
                loaded!!.translate(
                    userContent,
                    maxTokens,
                    onProgress = { tokens, tps ->
                        _generationProgress.value = GenerationProgress(tokens, tps)
                    },
                )
            } catch (_: ModelContextLimitExceeded) {
                throw LlamaModelException(context.getString(R.string.offline_context_exceeded))
            } finally {
                _generationProgress.value = null
            }
        }
    }

    /**
     * Resolves which model to translate with: the settings choice if downloaded, else the first
     * downloaded catalog model.
     *
     * @throws LlamaModelException if no model is downloaded.
     */
    private suspend fun resolveActiveModel(context: Context): Pair<LlmModel, File> {
        val activeId = context.offlineTranslationSettingsRepository().settings.first().activeModelId
        val candidates = LlmModelCatalog.ALL.sortedBy { it.id != activeId }
        for (model in candidates) {
            availableFile(context, model)?.let { return model to it }
        }
        throw LlamaModelException(context.getString(R.string.offline_error_no_model_downloaded))
    }

    /** Under inferenceMutex, relinquish the cache reference before a cancellable dispatcher return. */
    private suspend fun closeLoadedModel() {
        val previous = loaded
        loaded = null
        loadedModelId = null
        previous?.close()
    }

    private fun modelsDir(appContext: Context): File {
        val context = appContext.applicationContext
        // Multi-GB model files live in app-specific EXTERNAL storage (getExternalFilesDir): no
        // runtime permission needed, removed on uninstall, and it doesn't eat into the limited
        // internal data partition. Falls back to internal storage if external is unavailable.
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        return File(base, MODELS_DIR)
    }

    /**
     * Streams [model] to [partFile], **resuming** from any existing bytes via an HTTP `Range`
     * request: 206 → append to the partial file; 200 → server ignored the range, so restart;
     * 416 → the partial file already holds everything, so it's complete. Follows redirects to the
     * CDN, emits throttled progress (UI + [onProgress]), and honors cancellation between chunks.
     */
    private suspend fun downloadTo(
        context: Context,
        model: LlmModel,
        partFile: File,
        onProgress: (Long, Long) -> Unit,
    ) {
        if (partFile.length() > model.sizeBytes) check(partFile.delete())
        val existing = partFile.length()
        if (existing == model.sizeBytes) return
        if (partFile.parentFile!!.usableSpace < model.sizeBytes - existing) {
            throw IOException(context.getString(R.string.offline_error_space))
        }
        val connection = (URL(model.downloadUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = 30_000
            readTimeout = 60_000
            if (existing > 0L) setRequestProperty("Range", "bytes=$existing-")
        }
        coroutineScope {
            val cancelConnection = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { connection.disconnect() }
            }
            try {
                val code = connection.responseCode
                val resuming = code == HttpURLConnection.HTTP_PARTIAL
                if (code != HttpURLConnection.HTTP_OK && !resuming) {
                    if (code == HTTP_RANGE_NOT_SATISFIABLE) partFile.delete()
                    throw IOException(context.getString(R.string.offline_error_download_failed_http_format, code))
                }
                val totalBytes = model.sizeBytes
                val start = if (resuming) existing else 0L
                if (!matchesModelResponse(totalBytes, start, resuming, connection.contentLengthLong, connection.getHeaderField("Content-Range"))) {
                    throw IOException(context.getString(R.string.offline_error_integrity))
                }
                if (!resuming && partFile.parentFile!!.usableSpace + existing < totalBytes) {
                    throw IOException(context.getString(R.string.offline_error_space))
                }

                var downloaded = if (resuming) existing else 0L
                var lastEmitBytes = downloaded
                var lastEmitTime = System.currentTimeMillis()
                _downloadState.value = ModelDownloadState.Downloading(model, downloaded, totalBytes)
                onProgress(downloaded, totalBytes)
                connection.inputStream.use { input ->
                    // Append when resuming (206); overwrite when the server ignored the range (200).
                    FileOutputStream(partFile, /* append = */ resuming).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            coroutineContext.ensureActive() // honor cancellation between chunks
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read > totalBytes - downloaded) {
                                throw IOException(context.getString(R.string.offline_error_integrity))
                            }
                            output.write(buffer, 0, read)
                            downloaded += read

                            val now = System.currentTimeMillis()
                            if (downloaded - lastEmitBytes >= PROGRESS_BYTES ||
                                now - lastEmitTime >= PROGRESS_INTERVAL_MS
                            ) {
                                _downloadState.value =
                                    ModelDownloadState.Downloading(model, downloaded, totalBytes)
                                onProgress(downloaded, totalBytes)
                                lastEmitBytes = downloaded
                                lastEmitTime = now
                            }
                        }
                    }
                }
                if (downloaded != totalBytes) throw IOException(context.getString(R.string.offline_error_integrity))
                // Final progress tick so the UI lands on 100% before Completed.
                _downloadState.value = ModelDownloadState.Downloading(model, downloaded, totalBytes)
                onProgress(downloaded, totalBytes)
            } finally {
                cancelConnection.cancel()
            }
        }
    }

    /** Maps a thrown exception to a short, user-facing message. */
    private fun friendlyMessage(context: Context, e: Exception): String =
        e.message?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.offline_error_download_failed_generic)
}

internal fun matchesModelResponse(total: Long, start: Long, partial: Boolean, length: Long, range: String?): Boolean =
    start in 0 until total && (length == -1L || length == total - start) &&
        (!partial || range == "bytes $start-${total - 1}/$total")

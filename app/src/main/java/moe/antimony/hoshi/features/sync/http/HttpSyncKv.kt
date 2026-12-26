package moe.antimony.hoshi.features.sync.http

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.Serializable
import moe.antimony.hoshi.R
import moe.antimony.hoshi.core.shared.HoshiCore
import moe.antimony.hoshi.network.HttpEndpoints
import moe.antimony.hoshi.storage.writeSidecarAtomically
import moe.sui.booksync.CoroutineBookSyncClient
import moe.sui.booksync.BookSyncRuntime
import moe.sui.booksync.DEFAULT_MULTIPART_PART_SIZE_BYTES
import moe.sui.booksync.DEFAULT_MULTIPART_UPLOAD_THRESHOLD_BYTES

typealias HttpSyncKvKeyMeta = moe.sui.booksync.HttpSyncKvKeyMeta
typealias HttpSyncKvList = moe.sui.booksync.HttpSyncKvList
typealias HttpSyncKvWriteResponse = moe.sui.booksync.HttpSyncKvWriteResponse
typealias HttpSyncKvFetched = moe.sui.booksync.HttpSyncKvFetched
typealias HttpSyncKvRange = moe.sui.booksync.HttpSyncKvRange
typealias HttpSyncKvFileFetched = moe.sui.booksync.HttpSyncKvFileFetched
typealias HttpSyncKvTransport = moe.sui.booksync.HttpSyncKvTransport
typealias HttpSyncException = moe.sui.booksync.HttpSyncException
typealias HttpSyncTooLargeException = moe.sui.booksync.HttpSyncTooLargeException
typealias HttpSyncRequestGate = moe.sui.booksync.HttpSyncRequestGate

@Serializable
data class HttpSyncBookmarkMapEntry(
    val etag: String,
    val lastModified: String,
    val value: HttpSyncBookmarkBlob? = null,
)

internal fun httpSyncCacheIdentity(baseUrl: String, bearerToken: String): String =
    moe.sui.booksync.httpSyncCacheIdentity(baseUrl, bearerToken)

private val runtime = BookSyncRuntime(
    call = HoshiCore::call,
    configured = HttpEndpoints::configured,
    sameOrigin = HttpEndpoints::sameOrigin,
    writeCheckpoint = { file, json -> writeSidecarAtomically(file, json) },
    downloadFailure = { code ->
        HttpSyncException(R.string.http_sync_download_failed, "Download failed (HTTP $code).", code)
    },
)

/** Binds Seiun's native bridge, endpoint policy and current account to the shared client. */
class HttpSyncKvClient(
    baseUrl: String,
    bearerToken: String,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    multipartPartSizeBytes: Long = DEFAULT_MULTIPART_PART_SIZE_BYTES,
    multipartThresholdBytes: Long = DEFAULT_MULTIPART_UPLOAD_THRESHOLD_BYTES,
    gate: HttpSyncRequestGate = HttpSyncRequestGate.of(baseUrl),
    requireCurrentAccount: suspend () -> Unit = {},
) : CoroutineBookSyncClient(
    runtime, baseUrl, bearerToken, ioDispatcher, multipartPartSizeBytes,
    multipartThresholdBytes, gate, requireCurrentAccount,
)

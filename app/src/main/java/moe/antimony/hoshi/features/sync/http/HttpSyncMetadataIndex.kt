package moe.antimony.hoshi.features.sync.http

import java.io.File
import moe.antimony.hoshi.R
import moe.antimony.hoshi.storage.writeSidecarAtomically
import moe.sui.booksync.BookSyncMetadataIndex

private const val SNAPSHOT_FILE = ".http_sync_metadata_index.json"

internal class HttpSyncMetadataIndex(booksRoot: File, now: () -> Long = System::currentTimeMillis) :
    BookSyncMetadataIndex(
        readSnapshot = { booksRoot.resolve(SNAPSHOT_FILE).readText() },
        writeSnapshot = { snapshot ->
            booksRoot.mkdirs()
            writeSidecarAtomically(booksRoot.resolve(SNAPSHOT_FILE), snapshot)
        },
        invalidPagination = { HttpSyncException(R.string.http_sync_invalid_pagination) },
        now = now,
    )

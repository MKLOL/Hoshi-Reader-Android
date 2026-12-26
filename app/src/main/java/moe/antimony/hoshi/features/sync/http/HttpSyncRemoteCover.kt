package moe.antimony.hoshi.features.sync.http

internal const val MAX_COVER_BYTES = moe.sui.booksync.MAX_COVER_BYTES

internal suspend fun fetchRemoteMangaCover(transport: HttpSyncKvTransport, zipKey: String, archiveSize: Long) =
    moe.sui.booksync.fetchRemoteMangaCover(transport, zipKey, archiveSize)

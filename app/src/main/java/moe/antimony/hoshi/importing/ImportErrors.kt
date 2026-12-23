package moe.antimony.hoshi.importing

import android.content.Context

internal class ArchiveLimitException : IllegalArgumentException()
internal class RestoreWhileReadingException : IllegalStateException()

internal val Throwable.importMessageResource: Int? get() = when (this) {
    is UnsupportedImportFileTypeException -> messageRes
    is ArchiveLimitException -> moe.antimony.hoshi.R.string.import_archive_limit
    is moe.antimony.hoshi.storage.IncompleteDocumentException -> moe.antimony.hoshi.R.string.document_not_saved_completely
    is moe.antimony.hoshi.epub.BookUnavailableException -> moe.antimony.hoshi.R.string.bookshelf_book_unavailable
    is moe.antimony.hoshi.features.backup.CorruptBackupException -> moe.antimony.hoshi.R.string.backup_unusable
    is moe.antimony.hoshi.features.backup.NothingToBackUpException -> moe.antimony.hoshi.R.string.backup_nothing_to_save
    is RestoreWhileReadingException -> moe.antimony.hoshi.R.string.backup_close_reader_first
    else -> null
}

fun Throwable.localizedImportMessage(context: Context, fallback: String): String =
    importMessageResource?.let { context.getString(it) } ?: localizedMessage ?: fallback

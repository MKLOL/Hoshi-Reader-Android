package moe.antimony.hoshi.features.bookshelf

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.R
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.ContentType
import moe.antimony.hoshi.epub.bookContentType
import moe.antimony.hoshi.features.ai.EPUB_TRANSLATIONS_FILENAME
import moe.antimony.hoshi.features.sync.http.MangaLayer

internal data class BookFileInfo(val modifiedAt: Long, val revision: Int? = null)

internal data class BookUpdateInfo(
    val ocr: BookFileInfo?,
    val translations: BookFileInfo?,
)

// Read the same edition-bound overlays as the reader. A copied or stale file by itself
// is not proof of installation. The file date describes this device, not server publication.
internal fun BookEntry.readUpdateInfo(): BookUpdateInfo {
    fun installed(layer: MangaLayer): BookFileInfo {
        val update = layer.read(root)
        val file = root.resolve(if (update != null) layer.filename else layer.baseName)
        return BookFileInfo(file.lastModified(), update?.revision)
    }

    val manga = bookContentType(root) == ContentType.Mokuro
    return BookUpdateInfo(
        ocr = if (manga) installed(MangaLayer.OCR) else null,
        translations = when {
            !BookTranslationAvailability.hasTranslations(this) -> null
            manga -> installed(MangaLayer.LESSONS)
            else -> BookFileInfo(root.resolve(EPUB_TRANSLATIONS_FILENAME).lastModified())
        },
    )
}

@Composable
internal fun BookUpdateDialog(entry: BookEntry, onDismiss: () -> Unit) {
    val info by produceState<BookUpdateInfo?>(null, entry) {
        value = withContext(Dispatchers.IO) { entry.readUpdateInfo() }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.book_update_info)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(entry.displayTitle, style = MaterialTheme.typography.titleMedium)
                val book = info
                if (book == null) {
                    Text(stringResource(R.string.loading))
                } else {
                    book.ocr?.let {
                        HorizontalDivider()
                        BookFileRow(stringResource(R.string.book_update_ocr), it, manga = true)
                    }
                    HorizontalDivider()
                    BookFileRow(stringResource(R.string.book_update_translations), book.translations, manga = book.ocr != null)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_done)) }
        },
    )
}

@Composable
internal fun BookFileRow(label: String, file: BookFileInfo?, manga: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        Text(when {
            file == null -> stringResource(R.string.book_update_unavailable)
            file.revision != null -> stringResource(R.string.book_update_revision, file.revision)
            manga -> stringResource(R.string.book_update_original)
            else -> stringResource(R.string.book_update_installed)
        })
        if (file != null && file.modifiedAt > 0L) {
            val format = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM)
            Text(
                stringResource(R.string.book_update_date, format.format(Date(file.modifiedAt))),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

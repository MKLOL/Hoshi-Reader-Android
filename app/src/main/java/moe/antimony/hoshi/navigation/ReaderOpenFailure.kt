package moe.antimony.hoshi.navigation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.io.File
import moe.antimony.hoshi.R
import moe.antimony.hoshi.importing.importMessageResource
import moe.antimony.hoshi.ui.UiText
import moe.antimony.hoshi.ui.asString

/**
 * What a reader says instead of showing a book. When the folder has gone, whatever failed on the
 * way (a missing file, usually) is not worth telling: sync removed the book while it was opening.
 */
internal fun readerOpenFailure(error: Throwable, bookRoot: File? = null): UiText = when {
    bookRoot?.isDirectory == false -> UiText.Resource(R.string.bookshelf_book_unavailable)
    else -> error.importMessageResource?.let { UiText.Resource(it) }
        ?: error.localizedMessage?.let(UiText::Literal)
        ?: UiText.Resource(R.string.bookshelf_open_failed)
}

@Composable
internal fun ReaderOpenFailure(message: UiText, color: Color, onClose: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier = modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(message.asString(), color = color, textAlign = TextAlign.Center)
        TextButton(onClick = onClose) { Text(stringResource(R.string.action_close)) }
    }
}

package moe.antimony.hoshi.features.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import moe.antimony.hoshi.features.dictionary.openPopupExternalLink

/** Fixed destinations. No account credentials or custom server addresses go to the browser. */
internal enum class SeiunWebsite(val url: String) {
    Account("https://seiun.moe/book-sync?tab=sync"),
    Support("https://seiun.moe/support"),
    Privacy("https://seiun.moe/privacy");

    @Composable
    fun Link(@StringRes label: Int) {
        val context = LocalContext.current
        TextButton(onClick = { context.openPopupExternalLink(url) }) {
            Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
            Text(stringResource(label))
        }
    }
}

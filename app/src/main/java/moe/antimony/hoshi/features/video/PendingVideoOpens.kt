package moe.antimony.hoshi.features.video

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.compose.runtime.mutableStateListOf

internal val subtitleOpenTypes = setOf(
    "application/x-subrip", "application/srt", "text/srt", "text/x-srt", "text/vtt",
    "application/x-ssa", "application/x-ass", "text/x-ssa", "text/x-ass",
)

/** Files can open a movie, a Japanese track and its notes while the first copy is still in flight. */
internal class PendingVideoOpens {
    private val files = mutableStateListOf<Uri>()
    val next get() = files.firstOrNull()

    fun recognizes(intent: Intent, packageName: String): Boolean {
        // The provider can supply its type to Android without ever setting Intent.type.
        if (intent.component?.className == "$packageName.OpenVideo") return true
        val type = intent.type?.substringBefore(';')?.trim()?.lowercase() ?: return false
        return type.startsWith("video/") || type in subtitleOpenTypes
    }

    fun enqueue(uri: Uri) {
        // One outstanding request per consecutive duplicate. A later reopen is intentional.
        if (uri.scheme == "content" && files.lastOrNull() != uri) files.add(uri)
    }

    fun consume() {
        if (files.isNotEmpty()) files.removeAt(0)
    }

    fun save(state: Bundle) {
        if (files.isNotEmpty()) state.putStringArrayList("pendingVideoUris", files.mapTo(ArrayList()) { it.toString() })
    }

    fun restore(state: Bundle) {
        val saved = state.getStringArrayList("pendingVideoUris") ?: listOfNotNull(state.getString("pendingVideoUri"))
        saved.forEach { enqueue(Uri.parse(it)) }
    }
}

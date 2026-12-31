package moe.antimony.hoshi.features.ai

import android.content.Context
import androidx.annotation.StringRes

/** Show an explicitly truncated reply in the retry UI only. Never save it as a translation. */
internal class InterruptedTranslation(@param:StringRes val reason: Int, val partial: String? = null) : Exception() {
    fun display(context: Context): String {
        val warning = context.getString(reason)
        return if (partial.isNullOrBlank()) warning else "$warning\n\n$partial"
    }
}

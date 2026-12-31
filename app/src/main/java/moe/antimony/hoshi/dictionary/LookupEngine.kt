package moe.antimony.hoshi.dictionary

import de.manhhao.hoshi.HoshiDicts
import de.manhhao.hoshi.LookupResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

object LookupEngine {
    fun lookup(text: String, maxResults: Int = 16, scanLength: Int = 16): List<LookupResult> =
        HoshiDicts.lookup(HoshiDicts.lookupObject, text.asNativeLookupText(), maxResults, scanLength).toList()

    // All repositories use the same native session. Its styles only change on a rebuild.
    private val revision = MutableStateFlow(0L)
    internal val queryRevisions = revision.asStateFlow()
    internal val queryRevision: Long get() = revision.value
    @Volatile private var cachedStyles: Map<String, String>? = null

    internal fun rebuildQuery(termPaths: Array<String>, freqPaths: Array<String>, pitchPaths: Array<String>) {
        synchronized(HoshiDicts) {
            cachedStyles = null
            HoshiDicts.rebuildQuery(HoshiDicts.lookupObject, termPaths, freqPaths, pitchPaths)
            revision.value++
        }
    }

    fun dictionaryStyles(): Map<String, String> = cachedStyles ?: synchronized(HoshiDicts) {
        cachedStyles ?: HoshiDicts.getStyles(HoshiDicts.lookupObject).associate { it.dictName to it.styles }
            .also { cachedStyles = it }
    }
}

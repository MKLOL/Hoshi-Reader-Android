package moe.antimony.hoshi.dictionary

import de.manhhao.hoshi.HoshiDicts
import de.manhhao.hoshi.LookupResult

object LookupEngine {
    fun lookup(text: String, maxResults: Int = 16, scanLength: Int = 16): List<LookupResult> =
        HoshiDicts.lookup(HoshiDicts.lookupObject, text.withUnpairedSurrogatesReplaced(), maxResults, scanLength).toList()

    // All repositories use the same native session. Its styles only change on a rebuild.
    @Volatile internal var queryRevision: Long = 0
        private set
    @Volatile private var cachedStyles: Map<String, String>? = null

    internal fun rebuildQuery(termPaths: Array<String>, freqPaths: Array<String>, pitchPaths: Array<String>) {
        synchronized(HoshiDicts) {
            queryRevision++
            cachedStyles = null
            HoshiDicts.rebuildQuery(HoshiDicts.lookupObject, termPaths, freqPaths, pitchPaths)
        }
    }

    fun dictionaryStyles(): Map<String, String> = cachedStyles ?: synchronized(HoshiDicts) {
        cachedStyles ?: HoshiDicts.getStyles(HoshiDicts.lookupObject).associate { it.dictName to it.styles }
            .also { cachedStyles = it }
    }
}

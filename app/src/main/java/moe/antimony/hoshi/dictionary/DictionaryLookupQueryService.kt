package moe.antimony.hoshi.dictionary

import java.io.File

internal class DictionaryLookupQueryService(
    private val nativeBridge: DictionaryNativeBridge = HoshiDictionaryNativeBridge,
    prepareTapModel: () -> Unit = {},
) {
    // Rebuilds run on the dictionary I/O worker. Load the bundled model once,
    // before publishing the first native query to readers.
    private val tapModel = lazy(prepareTapModel)

    fun rebuild(
        termDictionaries: List<File>,
        frequencyDictionaries: List<File>,
        pitchDictionaries: List<File>,
    ) {
        tapModel.value
        nativeBridge.rebuildQuery(
            termPaths = termDictionaries.toAbsolutePathArray(),
            freqPaths = frequencyDictionaries.toAbsolutePathArray(),
            pitchPaths = pitchDictionaries.toAbsolutePathArray(),
        )
    }

    private fun List<File>.toAbsolutePathArray(): Array<String> =
        map { it.absolutePath }.toTypedArray()
}

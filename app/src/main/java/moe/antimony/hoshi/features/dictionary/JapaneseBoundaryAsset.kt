package moe.antimony.hoshi.features.dictionary

import android.util.Log
import moe.sui.dictionary.JapaneseBoundary
import java.io.IOException
import java.io.InputStream

internal fun loadJapaneseBoundaryAsset(
    open: (String) -> InputStream,
    warn: (IOException) -> Unit = { Log.w("JapaneseBoundary", "Using dictionary rules without the boundary model", it) },
) {
    try {
        open("JapaneseBoundary.bin").use { JapaneseBoundary.load(it) }
    } catch (error: IOException) {
        warn(error)
    }
}

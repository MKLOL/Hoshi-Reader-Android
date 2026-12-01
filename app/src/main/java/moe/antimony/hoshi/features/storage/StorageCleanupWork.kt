package moe.antimony.hoshi.features.storage

import java.io.File
import java.nio.file.Path

/** An idle timestamp cannot distinguish an interrupted import from a paused SAF/network read. */
internal object StorageCleanupWork {
    private val owners = mutableMapOf<Path, Int>()

    fun hold(vararg files: File): AutoCloseable {
        val paths = files.map { it.toPath().toAbsolutePath().normalize() }
        synchronized(owners) { paths.forEach { owners[it] = owners.getOrDefault(it, 0) + 1 } }
        return AutoCloseable {
            synchronized(owners) {
                for (path in paths) {
                    val remaining = owners.getValue(path) - 1
                    if (remaining == 0) owners.remove(path) else owners[path] = remaining
                }
            }
        }
    }

    fun isIdle(file: File): Boolean = synchronized(owners) {
        val path = file.toPath().toAbsolutePath().normalize()
        owners.keys.none { it.startsWith(path) || path.startsWith(it) }
    }

    /** Check and unlink under one monitor so a new owner cannot start during cleanup. */
    fun ifIdle(file: File, action: () -> Unit) = synchronized(owners) {
        if (isIdle(file)) action()
    }
}

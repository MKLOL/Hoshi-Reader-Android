package moe.antimony.hoshi.features.ai.offline

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import moe.antimony.hoshi.storage.writeSidecarAtomically

/** A transfer owns its partial file. Readers only need to serialize inspection and publication. */
internal class PinnedModelAccess {
    private val transfer = Mutex()
    private val installed = Mutex()

    suspend fun available(files: PinnedModelFiles): File? = installed.withLock { files.available() }

    suspend fun download(files: PinnedModelFiles, fetch: suspend (File) -> Unit): Boolean =
        transfer.withLock transaction@{
            installed.withLock {
                if (files.available() != null) return@transaction true
                files.prepareForDownload()
            }
            fetch(files.partial)
            installed.withLock {
                val valid = files.publish(files.partial)
                if (!valid) files.partial.delete()
                valid
            }
        }

    suspend fun remove(action: suspend () -> Unit) = transfer.withLock { installed.withLock { action() } }
}

/** Called under the catalog model's file lock, including at startup and before native loading. */
internal class PinnedModelFiles(
    private val model: LlmModel,
    val live: File,
    private val legacy: File,
    private val receipts: File,
    private val identity: (File) -> String,
    private val digest: suspend (File) -> String = ::modelDigest,
) {
    val partial = File(live.path + ".part")

    suspend fun available(): File? {
        if (verified(live, "live")) {
            if (legacy != live && verified(legacy, "legacy")) legacy.delete()
            return live
        }
        if (legacy == live || !verified(legacy, "legacy")) return null
        // If the volumes differ, keep the original usable until the copy is verified and published.
        live.parentFile?.mkdirs()
        if (legacy.renameTo(live)) {
            remember(live, "live", true)
            return live
        }
        if (live.parentFile!!.usableSpace < model.sizeBytes) return legacy
        val staged = File(live.path + ".migrating")
        try {
            copyToStage(legacy, staged)
            if (!publish(staged)) return legacy
            legacy.delete()
            return live
        } catch (_: IOException) {
            return legacy
        } finally {
            staged.delete()
        }
    }

    /** Old versions also kept resumable .part files in internal storage. Never replace an active partial. */
    suspend fun prepareForDownload() {
        if (live.exists() && !live.delete()) throw IOException("Could not replace the damaged model")
        val oldPartial = File(legacy.path + ".part")
        if (legacy == live || partial.exists() || !oldPartial.isFile || oldPartial.length() !in 1..model.sizeBytes) return
        if (oldPartial.renameTo(partial)) return
        val staged = File(live.path + ".migrating")
        try {
            copyToStage(oldPartial, staged)
            if (staged.length() == oldPartial.length() && staged.renameTo(partial)) oldPartial.delete()
        } finally {
            staged.delete()
        }
    }

    private suspend fun copyToStage(source: File, staged: File) {
        val job = currentCoroutineContext()
        source.inputStream().use { input ->
            staged.outputStream().use { output ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    job.ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                }
                output.fd.sync()
            }
        }
    }

    /** A failed check leaves the previous install and the caller's input intact. */
    suspend fun publish(staged: File): Boolean {
        if (!staged.isFile || staged.length() != model.sizeBytes || digest(staged) != model.sha256) return false
        currentCoroutineContext().ensureActive()
        if (!staged.renameTo(live)) throw IOException("Could not publish model")
        remember(live, "live", true)
        return true
    }

    fun remove() {
        for (file in setOf(live, legacy)) {
            file.delete()
            File(file.path + ".part").delete()
        }
        receipt("legacy").delete()
        receipt("live").delete()
    }

    private suspend fun verified(file: File, slot: String): Boolean {
        if (!file.isFile || file.length() != model.sizeBytes) return false
        val before = identity(file)
        val stamp = "${model.sha256}:$before"
        when (runCatching { receipt(slot).readText() }.getOrNull()) {
            "valid:$stamp" -> return true
            "invalid:$stamp" -> return false
        }
        val valid = digest(file) == model.sha256
        if (before != identity(file)) return false
        remember(file, slot, valid, before)
        return valid
    }

    private fun remember(file: File, slot: String, valid: Boolean, stamp: String? = null) {
        // Cache loss only causes a fresh verification.
        runCatching {
            receipts.mkdirs()
            val status = if (valid) "valid" else "invalid"
            writeSidecarAtomically(receipt(slot), "$status:${model.sha256}:${stamp ?: identity(file)}")
        }
    }

    private fun receipt(slot: String) = File(receipts, "${model.id}.$slot")
}

internal suspend fun modelDigest(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val job = currentCoroutineContext()
    file.inputStream().use { input ->
        val buffer = ByteArray(256 * 1024)
        while (true) {
            job.ensureActive()
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

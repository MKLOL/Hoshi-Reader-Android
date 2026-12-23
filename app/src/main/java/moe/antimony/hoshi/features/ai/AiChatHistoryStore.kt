package moe.antimony.hoshi.features.ai

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import moe.antimony.hoshi.storage.writeSidecarAtomically
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.io.File

/**
 * Reads and writes the per-manga ChatGPT history (`ai_chat_log.json`, stored in the book's
 * directory alongside `bookmark.json` etc.).
 *
 * Deliberately standalone rather than a method on the shared `BookRepository`: the ChatGPT
 * feature is a fork addition, so keeping its storage self-contained here means it never
 * touches upstream files and stays easy to merge around. It mirrors the tiny load/save-JSON
 * pattern `BookSidecarDataSource` uses for the other per-book sidecar files.
 */
class AiChatHistoryStore(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    suspend fun load(bookRoot: File): AiChatLog = withContext(ioDispatcher) {
        try {
            read(bookRoot.resolve(FILE_NAME), preserveDamage = false)
        } catch (_: java.io.IOException) {
            AiChatLog(incomplete = true)
        }
    }

    private fun read(file: File, preserveDamage: Boolean): AiChatLog {
        // Only an absent file means an empty log. A transient read failure must abort an append.
        if (Files.notExists(file.toPath())) return AiChatLog()
        val text = file.readText()
        try {
            return json.decodeFromString(AiChatLog.serializer(), text)
        } catch (_: IllegalArgumentException) {
            // One malformed reply must not hide every other conversation. Keep the exact bytes
            // outside the book payload before writing a repaired history, even for truncated JSON.
            if (preserveDamage) {
                val book = requireNotNull(file.parentFile)
                val recovery = File(book.parentFile, ".ai-chat-recovery")
                recovery.mkdirs()
                file.copyTo(recovery.resolve("${UUID.randomUUID()}.json"))
            }
            val parsed = runCatching { json.parseToJsonElement(text) }.getOrNull() as? JsonObject
            val entries = parsed?.get("entries") as? JsonArray ?: return AiChatLog(incomplete = true)
            val recovered = entries.mapNotNull {
                runCatching { json.decodeFromJsonElement(AiChatEntry.serializer(), it) }.getOrNull()
            }
            return AiChatLog(recovered, incomplete = true)
        }
    }

    /** Fails when the book is gone: creating its folder again would put an untitled book on the shelf. */
    suspend fun save(bookRoot: File, log: AiChatLog) = withContext(ioDispatcher) {
        if (!bookRoot.isDirectory) throw java.io.FileNotFoundException(bookRoot.path)
        writeSidecarAtomically(bookRoot.resolve(FILE_NAME), json.encodeToString(AiChatLog.serializer(), log))
    }

    /**
     * The reader and sync serialize their entire load-modify-write against folder retirement. A
     * book deleted meanwhile keeps no conversation, and that is no error.
     */
    suspend fun append(bookRoot: File, entry: AiChatEntry): AiChatLog = appendMutex.withLock {
        appendLocked(bookRoot, entry)
    }

    internal suspend fun appendIfCurrent(request: AiChatRequest, entry: AiChatEntry): Boolean =
        appendMutex.withLock {
            val root = request.bookRoot ?: return@withLock false
            if (!request.belongsTo(root) || !withContext(ioDispatcher) { root.isDirectory }) return@withLock false
            appendLocked(root, entry)
            true
        }

    private suspend fun appendLocked(bookRoot: File, entry: AiChatEntry) = withContext(ioDispatcher) {
        if (!bookRoot.isDirectory) return@withContext AiChatLog()
        val previous = read(bookRoot.resolve(FILE_NAME), preserveDamage = true)
        val updated = previous.copy(entries = previous.entries + entry)
        save(bookRoot, updated)
        updated
    }

    internal companion object {
        private const val FILE_NAME = "ai_chat_log.json"
        private val appendMutex = Mutex()

        // Requests are process-local. A fresh folder at the same path must never inherit
        // either an outstanding reply or a reusable in-memory result from the previous book.
        private val books = ConcurrentHashMap<String, Any>()
        fun owner(root: File?): Any? = root?.let { books.computeIfAbsent(it.absolutePath) { Any() } }

        suspend fun retiring(root: File, move: suspend () -> File?): File? = appendMutex.withLock {
            move()?.also { books.remove(root.absolutePath) }
        }
    }
}

package moe.antimony.hoshi.epub

import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.features.ai.AiChatHistoryStore
import moe.antimony.hoshi.features.sync.http.BOOKMARKS_MAP_PREFIX
import moe.antimony.hoshi.features.sync.http.ContentAddressedKv
import moe.antimony.hoshi.features.sync.http.HttpSyncBatchState
import moe.antimony.hoshi.features.sync.http.deriveSyncId
import moe.antimony.hoshi.features.sync.v3.V3LocalState
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BookIdentityRecoveryTest {
    @get:Rule val temp = TemporaryFolder()

    private suspend fun BookRepository.install(title: String, previous: String? = null, legacyFolder: Boolean = false): File {
        val root = if (legacyFolder) createBookDirectory(title) else createBookDirectoryForImportedTitle(title)
        saveMetadata(root, BookMetadata(UUID.randomUUID().toString(), title, null, root.name, 0.0,
            syncId = previous ?: deriveSyncId(title, root.name)))
        return root
    }

    @Test fun numberedBooksKeepIndependentLocalPagesAndMatchIOSKeys() = runBlocking {
        val repo = BookRepository(temp.newFolder())
        val a = repo.install("青い空 1")
        val b = repo.install("赤い海 1")
        val expected = setOf("1_f3102cb9547218bf", "1_ca560d0e7d0b248b")
        assertEquals(expected, setOf(repo.readingPositions.bookId(a), repo.readingPositions.bookId(b)))
        assertEquals("1_67a4787534db2102", deriveSyncId("が 1", "が 1"))
        assertEquals("volume_1", deriveSyncId("Volume 1", "Volume 1"))
        assertNotEquals(deriveSyncId("青い空 1", "青い空 1"), deriveSyncId("青い空 1", "青い空 1-1"))
        repo.recordReadingPosition(a, repo.openReadingPosition(a).navigate(Bookmark(35, 0.0, 36, 800_000_000.0))!!)
        assertNull(repo.openReadingPosition(b).initialBookmark)
        assertNull(repo.loadBookmark(b))
        assertEquals(35, repo.openReadingPosition(a).initialBookmark?.chapterIndex)
        assertEquals(expected, V3LocalState(repo, AiChatHistoryStore(), null).read("account").books.map { it.syncId }.toSet())
    }

    @Test fun upgradeSplitsOnlyCollidingLegacySlugsAndLeavesTheMixedJournalBehind() = runBlocking {
        val files = temp.newFolder()
        val repo = BookRepository(files)
        val a = repo.install("青い空 1", previous = "1")
        repo.recordReadingPosition(a, repo.openReadingPosition(a).navigate(Bookmark(35, 0.0, 36, 800_000_000.0))!!)
        val server = ContentAddressedKv()
        HttpSyncBatchState(repo).publishMaps(server)
        val shard = server.keys().single { it.startsWith(BOOKMARKS_MAP_PREFIX) }
        assertTrue(server.body(shard).decodeToString().contains("\"1\":"))
        HttpSyncBatchState(repo).queueBookmark(a, "青い空 1", "1")
        val b = repo.install("赤い海 1", previous = "1")
        val assigned = repo.install("猫 2", previous = "server-id")
        val single = repo.install("青い空 3", previous = "3")
        val next = BookRepository(files)
        assertEquals("1_ca560d0e7d0b248b", next.loadBookEntry(repo.loadMetadata(b)!!.id)?.metadata?.syncId)
        assertNull(next.openReadingPosition(b).initialBookmark)
        assertEquals(35, next.openReadingPosition(a).initialBookmark?.chapterIndex)
        assertEquals("server-id", next.readingPositions.bookId(assigned))
        assertEquals("3", next.readingPositions.bookId(single))
        assertEquals(4, next.loadBookEntries().map { it.metadata.syncId }.toSet().size)
        val reopened = BookRepository(files)
        assertEquals("1_f3102cb9547218bf", reopened.loadMetadata(a)?.syncId)
        assertFalse(next.readingPositions.ownHistories().containsKey("1"))
        assertFalse(reopened.readingPositions.ownHistories().containsKey("1"))
        val sync = HttpSyncBatchState(reopened)
        sync.syncMaps(server)
        assertFalse(server.body(shard).decodeToString().contains("\"1\":"))
        sync.publishMaps(server)
        assertTrue(server.keys().none { it.startsWith("sync/maps/positions/v1/1/") })
        assertFalse(server.body(shard).decodeToString().contains("\"1\":"))
    }

    @Test fun interruptedSplitFinishesOnlyWhenAQuarantinedSiblingIsPresent() = runBlocking {
        val files = temp.newFolder()
        val repo = BookRepository(files)
        val b = repo.install("赤い海 1", previous = "1")
        repo.readingPositions.quarantineCollision("1")
        assertEquals("1", BookRepository(files).loadBookEntries().single().metadata.syncId)
        repo.recordReadingPosition(b, repo.openReadingPosition(b).navigate(Bookmark(21, 0.0, 22, 800_000_000.0))!!)
        assertTrue(repo.readingPositions.ownHistories().containsKey("1"))
        repo.install("青い空 1")
        val afterRestart = BookRepository(files)
        assertEquals(2, afterRestart.loadBookEntries().size)
        assertEquals("1_ca560d0e7d0b248b", afterRestart.loadMetadata(b)?.syncId)
        val fresh = BookRepository(files)
        assertFalse(fresh.readingPositions.ownHistories().containsKey("1"))
        assertEquals(setOf("1"), fresh.readingPositions.quarantinedKeys)
        assertEquals(21, fresh.openReadingPosition(b).initialBookmark?.chapterIndex)
    }

    @Test fun dotTitlesSurviveLibraryScanAndRecoveryIncludingOldInstalls() = runBlocking {
        val files = temp.newFolder()
        val repo = BookRepository(files)
        val a = repo.install(".hack")
        val b = repo.install(".deleting-story")
        val c = repo.install(".deleting-legacy", legacyFolder = true)
        assertEquals("_hack", a.name)
        assertEquals("_deleting-story", b.name)
        val damaged = repo.createBookDirectory(".deleting-story")
        damaged.resolve("metadata.json").writeText("unreadable")
        val restarted = BookRepository(files)
        restarted.loadStatisticsHistory()
        assertTrue(c.isDirectory)
        assertTrue(damaged.isDirectory)
        assertEquals(setOf(a, b, c), restarted.loadAllBooks().map { it.canonicalFile }.toSet())
    }
}

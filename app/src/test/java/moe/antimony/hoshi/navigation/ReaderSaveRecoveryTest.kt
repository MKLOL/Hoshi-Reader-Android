package moe.antimony.hoshi.navigation

import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.Bookmark
import moe.antimony.hoshi.epub.ReadingStatistics
import moe.antimony.hoshi.mokuro.MangaTextStatistic
import moe.antimony.hoshi.epub.EpubBook
import moe.antimony.hoshi.epub.EpubChapter
import moe.antimony.hoshi.storage.BookCollectionAccess
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReaderSaveRecoveryTest {
    @get:Rule val temp = TemporaryFolder()

    private val metadata = BookMetadata("id", "Example", null, "Example", 0.0, syncId = "example")

    @Test
    fun failedJournalOrProjectionRetriesTheOriginalEventAndOnlyThenSignalsSync() = runBlocking {
        for (failJournal in listOf(true, false)) {
            val files = temp.newFolder()
            val directory = files.resolve("positions")
            val repo = BookRepository(files, positionDirectory = directory)
            val root = repo.createBookDirectory("Example")
            repo.saveMetadata(root, metadata)
            val session = repo.openReadingPosition(root)
            val original = requireNotNull(session.navigate(Bookmark(0, 0.5, 5, 100.0), "sentenceTurn"))
            val recovery = ReaderSaveRecovery()
            var queued = 0
            val holder = ReaderRouteStateHolder(
                repo, onBookmarkPersisted = { _, _, _ -> queued++ }, saveRecovery = recovery,
            )
            val book = EpubBook("Example", listOf(EpubChapter("one", "one.xhtml", "application/xhtml+xml", "0123456789")))
            val state = ReaderRouteLoadState.Ready(BookEntry(root, metadata), root, book, null, session)
            val projection = root.resolve("bookmark.json")
            val saved = files.resolve("saved")
            if (failJournal) {
                check(directory.renameTo(saved))
                directory.writeText("no directory available")
            } else {
                check(projection.mkdir()) // Reject the temporary file rename.
            }
            holder.saveBookmark(state, 0, 0.5, onBookmarkSaved = {}, event = original, captureAlreadyDone = true)
            assertTrue(recovery.hasFailures.value)
            assertEquals(0, queued)
            recovery.retry()
            assertTrue(recovery.hasFailures.value)
            if (failJournal) {
                check(directory.delete())
                check(saved.renameTo(directory))
            } else {
                check(projection.delete())
            }
            recovery.retry()
            assertFalse(recovery.hasFailures.value)
            assertEquals(1, queued)
            assertEquals(original.bookmark(), repo.loadBookmark(root))
            val snapshot = repo.readingPositions.snapshot(root)
            assertEquals(original, snapshot.winner())
            assertEquals(listOf(original.id), snapshot.events.map { it.id })
            assertTrue(original.id in snapshot.pending)
        }
    }

    @Test
    fun missingTemporaryFileOnAnExistingRootMustNotMasqueradeAsADeletedBook() = runBlocking {
        val repo = BookRepository(temp.root)
        val root = repo.createBookDirectory("Example")
        repo.saveMetadata(root, metadata)
        val event = repo.openReadingPosition(root).navigate(Bookmark(2, 0.0, 3, 100.0))!!
        // Simulate a live folder whose temporary file cannot be opened by the filesystem.
        val live = object : File(temp.root, "unavailable") {
            override fun isDirectory() = true
        }
        val failure = runCatching { repo.recordReadingPosition(live, event) }
        assertTrue(failure.exceptionOrNull() is FileNotFoundException)
        val removed = temp.root.resolve("removed")
        repo.recordReadingPosition(removed, event)
        assertFalse(removed.exists())
    }

    @Test
    fun failedSidecarWritesOnLiveBooksStayPendingUntilBothFilesAreWritable() = runBlocking {
        val repo = BookRepository(temp.root)
        val root = repo.createBookDirectory("Example")
        repo.saveMetadata(root, metadata)
        val stats = listOf(ReadingStatistics("Example", "2026-12-12", readingTime = 43.0))
        val manga = listOf(MangaTextStatistic("2026-12-12", charactersRead = 76))
        val recovery = ReaderSaveRecovery()
        val times = root.resolve("statistics.json")
        val text = root.resolve("manga_statistics.json")
        check(times.mkdir() && text.mkdir())
        assertFalse(recovery.save(root, metadata.id, ReaderSaveRecovery.Kind.Statistics) {
            repo.saveStatistics(root, stats)
        })
        assertFalse(recovery.save(root, metadata.id, ReaderSaveRecovery.Kind.MangaText) {
            repo.saveMangaTextStatistics(root, manga)
        })
        check(times.delete())
        recovery.retry()
        assertEquals(stats, repo.loadStatistics(root))
        assertTrue(recovery.hasFailures.value)
        check(text.delete())
        recovery.retry()
        assertEquals(manga, repo.loadMangaTextStatistics(root))
        assertFalse(recovery.hasFailures.value)
    }

    @Test
    fun aNewerSaveSupersedesOnlyItsOwnFailedWrite() = runBlocking {
        val recovery = ReaderSaveRecovery()
        val root = temp.newFolder()
        moe.antimony.hoshi.epub.BookSidecarDataSource().saveMetadata(root, metadata)
        val saved = mutableListOf<String>()
        var offline = true
        for (kind in ReaderSaveRecovery.Kind.entries) {
            assertFalse(recovery.save(root, metadata.id, kind) {
                if (offline) throw IOException("Full")
                saved += kind.name
            })
        }
        offline = false
        assertTrue(recovery.save(root, metadata.id, ReaderSaveRecovery.Kind.Position) { saved += "latest" })
        assertTrue(recovery.hasFailures.value)
        recovery.retry()
        assertEquals(listOf("latest", "Statistics", "MangaText", "Highlights"), saved)
        assertFalse(recovery.hasFailures.value)
    }

    @Test
    fun noRetryCanWriteIntoAReusedOrRestoredBookFolder() = runBlocking {
        val store = moe.antimony.hoshi.epub.BookSidecarDataSource()
        for (restored in listOf(false, true)) {
            val root = temp.newFolder()
            store.saveMetadata(root, metadata)
            val recovery = ReaderSaveRecovery()
            var attempts = 0
            recovery.save(root, metadata.id, ReaderSaveRecovery.Kind.Position) {
                attempts++
                throw IOException("Full")
            }
            if (restored) BookCollectionAccess.restore {} else store.saveMetadata(root, metadata.copy(id = "new"))
            recovery.retry()
            assertEquals(1, attempts)
            assertFalse(recovery.hasFailures.value)
        }
    }
}

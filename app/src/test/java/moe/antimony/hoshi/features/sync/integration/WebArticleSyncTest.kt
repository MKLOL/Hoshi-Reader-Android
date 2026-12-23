package moe.antimony.hoshi.features.sync.integration

import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.ContentType
import moe.antimony.hoshi.epub.EpubBookParser
import moe.antimony.hoshi.features.sync.http.deriveSyncId
import moe.antimony.hoshi.features.web.saveWebArticle
import moe.antimony.hoshi.features.web.webReaderArticle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A page saved to Books on two devices is one book, however it reached each of them. */
class WebArticleSyncTest {
    companion object {
        @JvmField @ClassRule val serverRule = SyncTestServerRule()
        private const val PAGE = "https://novel.example.org/1"
    }

    @get:Rule val temp = TemporaryFolder()
    private val devices = mutableListOf<SyncDevice>()
    private val directories = mutableMapOf<SyncDevice, File>()

    @Before fun reset() = serverRule.server.reset()
    @After fun close() = devices.forEach(SyncDevice::close)

    private fun device(name: String): SyncDevice {
        val files = temp.newFolder(name)
        return SyncDevice(name, SyncEngine.V3, files, serverRule.server).also { devices += it; directories[it] = files }
    }

    /** Reader Mode's save, then what the bookshelf does with an article the app wrote itself. */
    private suspend fun SyncDevice.savePage(title: String = "第1話", text: String = "東京で雨が降った。\n次の朝。"): String {
        val article = webReaderArticle(PAGE, "", Json.encodeToString("$title\n$text"))
        return saveWebArticle(article, repo, directories.getValue(this).resolve("ImportTemp")) { staged, folder ->
            val book = EpubBookParser().parse(staged)
            val root = repo.createBookDirectory(folder)
            check(root.list().isNullOrEmpty())
            root.delete()
            check(staged.renameTo(root))
            val now = Instant.now().toString()
            val metadata = BookMetadata(
                id = UUID.randomUUID().toString(), title = book.title, folder = root.name,
                lastAccess = repo.currentAppleReferenceDateSeconds(), syncId = deriveSyncId(book.title, root.name), importedAt = now,
            )
            repo.saveMetadata(root, metadata)
            repo.saveBookInfo(root, book.bookInfo)
            autoPush.onBookImported(root, book.title, ContentType.Epub, now, metadata.syncId)
            awaitPushes()
            metadata.id
        }
    }

    @Test fun savingAnArticleThatSyncAlreadyBroughtOpensThatCopy() = runBlocking {
        val phone = device("phone")
        val tablet = device("tablet")
        phone.savePage()
        assertTrue(phone.sync().errors.isEmpty())
        assertTrue(tablet.sync().errors.isEmpty())
        val synced = tablet.books().single()
        assertTrue("Sync names the folder itself", synced.root.name.startsWith("http-sync-"))

        assertEquals(synced.metadata.id, tablet.savePage())
        // The page's headline is not part of what makes it the same article.
        assertEquals(synced.metadata.id, tablet.savePage(title = "第1話 - 更新"))
        assertEquals(1, tablet.books().size)

        tablet.sync()
        phone.sync()
        assertEquals(1, phone.books().size)
        assertEquals(phone.books().single().metadata.syncId, tablet.books().single().metadata.syncId)

        assertNotEquals(synced.metadata.id, tablet.savePage(text = "別の話。"))
        assertEquals(2, tablet.books().size)
    }

    @Test fun savingTheSamePageOnBothDevicesBeforeTheySyncIsStillOneBook() = runBlocking {
        val phone = device("phone")
        val tablet = device("tablet")
        phone.savePage()
        tablet.savePage()
        repeat(2) { phone.sync(); tablet.sync() }
        assertEquals(1, phone.books().size)
        assertEquals(1, tablet.books().size)
        assertEquals(phone.books().single().metadata.syncId, tablet.books().single().metadata.syncId)
    }

    @Test fun savingAgainKeepsABookThatAnotherDeviceDeletedMeanwhile() = runBlocking {
        val phone = device("phone")
        val tablet = device("tablet")
        phone.savePage()
        phone.sync()
        tablet.sync()
        phone.deleteBook(phone.books().single())
        val kept = tablet.savePage()
        tablet.sync()
        assertEquals(kept, tablet.books().single().metadata.id)
    }

    @Test fun aLibraryThatAlreadyHasTwoCopiesDoesNotGetAThird() = runBlocking {
        val tablet = device("tablet")
        tablet.savePage()
        val first = tablet.books().single()
        // What 1.2.1 to 1.2.5 left behind: the same article under a folder that sync had named.
        val older = first.root.resolveSibling("http-sync-${UUID.randomUUID()}")
        first.root.copyRecursively(older)
        val recent = first.metadata.copy(id = UUID.randomUUID().toString(), folder = older.name, lastAccess = first.metadata.lastAccess + 60)
        tablet.repo.saveMetadata(older, recent)
        assertEquals(recent.id, tablet.savePage())
        assertEquals(2, tablet.books().size)
    }
}

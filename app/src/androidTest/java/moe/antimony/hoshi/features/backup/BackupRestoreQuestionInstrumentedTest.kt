package moe.antimony.hoshi.features.backup

import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.R
import moe.antimony.hoshi.storage.BookCollectionAccess
import moe.antimony.hoshi.ui.theme.HoshiReaderTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Picking a file used to replace the whole library at once. */
@RunWith(AndroidJUnit4::class)
class BackupRestoreQuestionInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val files = File(context.cacheDir, "restore-question-${UUID.randomUUID()}")
    private val picked = File(context.cacheDir, "diagnostics-exports/Old library ${UUID.randomUUID()}.hoshi")
    private var restored = 0

    private fun library(root: File, name: String) = HoshiBackupRepository(root).also {
        val book = root.resolve("Books/$name").apply { mkdirs() }
        book.resolve("metadata.json").writeText("""{"id":"$name","title":"$name","folder":"$name","lastAccess":1.0}""")
        book.resolve("META-INF").mkdirs()
        book.resolve("META-INF/container.xml").writeText(
            """<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
            <rootfiles><rootfile full-path="book.opf" media-type="application/oebps-package+xml"/></rootfiles>
            </container>""",
        )
        book.resolve("book.opf").writeText(
            """<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
            <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
            <dc:identifier id="uid">fixture</dc:identifier><dc:title>$name</dc:title><dc:language>ja</dc:language></metadata>
            <manifest><item id="page" href="page.xhtml" media-type="application/xhtml+xml"/></manifest>
            <spine><itemref idref="page"/></spine></package>""",
        )
        book.resolve("page.xhtml").writeText("""<html xmlns="http://www.w3.org/1999/xhtml"><body><p>本</p></body></html>""")
    }

    private fun titles() = files.resolve("device/Books").listFiles().orEmpty().filter { it.isDirectory && !it.name.startsWith(".") }.map { it.name }

    @Before fun prepare() {
        files.mkdirs()
        picked.parentFile!!.mkdirs()
    }

    @After fun clean() {
        files.deleteRecursively()
        picked.delete()
    }

    /** The screen with a file picker that answers with [picked] at once. */
    private fun show(tester: StateRestorationTester = StateRestorationTester(compose)) {
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                @Suppress("UNCHECKED_CAST")
                dispatchResult(requestCode, FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", picked) as O)
            }
        }
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = registry
        }
        val repository = library(files.resolve("device"), "On this device")
        tester.setContent {
            HoshiReaderTheme {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    BackupSettingsView(onClose = {}, onBooksRestored = { restored += 1 }, repository = repository)
                }
            }
        }
    }

    private fun text(id: Int, vararg args: Any) = context.getString(id, *args)
    private fun pickForBooks() = compose.onAllNodesWithText(text(R.string.backup_action_restore))[0].performClick()
    private fun waitFor(text: String) = compose.waitUntil(10_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    /** The restore waits for whatever is writing to the library, however long that takes. */
    @Test
    fun aRestoreCanBeCancelledWhileItWaitsAndSaysNothing() {
        val source = files.resolve("source")
        runBlocking { picked.outputStream().use { library(source, "From the backup").exportBooks(it) } }
        show()
        val done = CompletableDeferred<Unit>()
        val importing = CoroutineScope(Dispatchers.IO).launch { BookCollectionAccess.use { done.await() } }
        try {
            fun agree() {
                pickForBooks()
                waitFor(text(R.string.backup_replace_books_title))
                compose.onAllNodesWithText(text(R.string.backup_action_restore)).let { nodes -> nodes[nodes.fetchSemanticsNodes().lastIndex].performClick() }
                waitFor(text(R.string.backup_restoring))
            }
            agree()
            compose.onNodeWithText(text(R.string.action_cancel)).performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText(text(R.string.backup_restoring)).fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithText(text(R.string.backup_books_restore_failed)).assertDoesNotExist()
            assertEquals(listOf("On this device"), titles())
            assertEquals("nothing is left behind", listOf("Books"), files.resolve("device").list()!!.toList())
            assertEquals(0, restored)

            // The next one is not in its way.
            agree()
            done.complete(Unit)
            waitFor(text(R.string.backup_books_restored))
            assertEquals(listOf("From the backup"), titles())
        } finally {
            done.complete(Unit)
            runBlocking { importing.join() }
        }
    }

    @Test
    fun theLibraryIsReplacedOnlyAfterTheUserAgreesToTheNamedFile() {
        val source = files.resolve("source")
        kotlinx.coroutines.runBlocking { picked.outputStream().use { library(source, "From the backup").exportBooks(it) } }
        val tester = StateRestorationTester(compose)
        show(tester)

        pickForBooks()
        waitFor(text(R.string.backup_replace_books_title))
        compose.onNodeWithText(text(R.string.backup_replace_books_message, picked.name)).assertExists()
        assertEquals(listOf("On this device"), titles())
        tester.emulateSavedInstanceStateRestore()
        compose.onNodeWithText(text(R.string.backup_replace_books_message, picked.name)).assertExists()

        compose.onNodeWithText(text(R.string.action_cancel)).performClick()
        compose.onNodeWithText(text(R.string.backup_replace_books_title)).assertDoesNotExist()
        assertEquals(listOf("On this device"), titles())
        assertEquals(0, restored)

        pickForBooks()
        waitFor(text(R.string.backup_replace_books_title))
        // The dialog's own button, above the two on the screen.
        compose.onAllNodesWithText(text(R.string.backup_action_restore)).let { nodes -> nodes[nodes.fetchSemanticsNodes().lastIndex].performClick() }
        waitFor(text(R.string.backup_books_restored))
        assertEquals(listOf("From the backup"), titles())
        assertEquals(1, restored)
    }

    @Test
    fun aReadableRecordWithoutItsOnlyChapterCannotReplaceTheLibrary() {
        val root = files.resolve("source")
        val source = library(root, "Damaged")
        assertTrue(root.resolve("Books/Damaged/page.xhtml").delete())
        runBlocking { picked.outputStream().use { source.exportBooks(it) } }
        show()
        pickForBooks()
        waitFor(text(R.string.backup_replace_books_title))
        compose.onAllNodesWithText(text(R.string.backup_action_restore)).let { it[it.fetchSemanticsNodes().lastIndex].performClick() }
        waitFor(text(R.string.backup_unusable))
        assertEquals(listOf("On this device"), titles())
        assertEquals(0, restored)
    }

    @Test
    fun aDamagedFileIsRefusedInPlainWords() {
        picked.writeBytes(ByteArray(0))
        show()
        pickForBooks()
        waitFor(text(R.string.backup_replace_books_title))
        compose.onAllNodesWithText(text(R.string.backup_action_restore)).let { nodes -> nodes[nodes.fetchSemanticsNodes().lastIndex].performClick() }
        waitFor(text(R.string.backup_unusable))
        assertEquals(listOf("On this device"), titles())
        assertTrue(restored == 0)
    }
}

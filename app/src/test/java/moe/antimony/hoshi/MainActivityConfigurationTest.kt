package moe.antimony.hoshi

import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import moe.antimony.hoshi.features.video.subtitleOpenTypes

class MainActivityConfigurationTest {
    @Test
    fun appLabelsComeFromBuildVariantPlaceholder() {
        val expectedLabel = "\${appLabel}"

        assertTrue(
            "The application label must come from the build variant so localized app_name resources cannot override the debug label.",
            applicationManifestElement().getAttribute("android:label") == expectedLabel,
        )
        assertTrue(
            "MainActivity must use the same build variant label as the application.",
            mainActivityManifestElement().getAttribute("android:label") == expectedLabel,
        )
        assertTrue(
            "ProcessTextLookupActivity must use the same build variant label as the application.",
            processTextLookupActivityManifestElement().getAttribute("android:label") == expectedLabel,
        )
    }

    @Test
    fun mainActivityHandlesReaderOrientationChangesInPlace() {
        val activity = mainActivityManifestElement()
        val configChanges = activity
            .getAttribute("android:configChanges")
            .split('|')
            .filter { it.isNotBlank() }
            .toSet()

        assertTrue("MainActivity must keep the reader host alive on rotation.", "orientation" in configChanges)
        assertTrue("MainActivity must also handle the screen size change emitted with rotation.", "screenSize" in configChanges)
    }

    @Test
    fun mainActivityKeepsExternalOpensAndMediaReturnsInTheExistingTask() {
        val activity = mainActivityManifestElement()

        assertTrue(
            "MainActivity must receive new EPUB ACTION_VIEW intents in the existing task.",
            activity.getAttribute("android:launchMode") == "singleTop",
        )
        assertTrue(
            "External EPUB senders must not be able to split Hoshi into document tasks.",
            activity.getAttribute("android:documentLaunchMode") == "never",
        )
    }

    @Test
    fun mainActivityRestoresHistoricalEpubOpenWithCoverage() {
        assertTrue(
            "MainActivity must accept content/file EPUB opens, including browser-dispatched intents.",
            mainActivityManifestElement().hasIntentFilter(
                actionName = "android.intent.action.VIEW",
                mimeType = "application/epub+zip",
                requiredSchemes = setOf("content", "file"),
                requiredCategories = setOf(
                    "android.intent.category.DEFAULT",
                    "android.intent.category.BROWSABLE",
                ),
            ),
        )
    }

    @Test
    fun theOpenWithEntryForVideosAndTheDeclaredEditionFollowTheBuild() {
        val alias = applicationManifestElement().getElementsByTagName("activity-alias").item(0) as Element
        assertTrue(alias.getAttribute("android:name").endsWith(".OpenVideo"))
        assertTrue(alias.hasIntentFilter("android.intent.action.VIEW", "video/*", setOf("content")))
        assertTrue(subtitleOpenTypes.containsAll(setOf("application/x-subrip", "text/vtt", "text/x-ass", "text/x-ssa")))
        for (type in subtitleOpenTypes) {
            assertTrue(type, alias.hasIntentFilter("android.intent.action.VIEW", type, setOf("content")))
        }
        for (type in listOf("text/plain", "text/*", "application/epub+zip", "application/octet-stream", "*/*")) {
            assertFalse(type, alias.hasIntentFilter("android.intent.action.VIEW", type))
        }
        assertTrue(alias.getAttribute("android:enabled") == "\${videoPlayer}")
        val declared = applicationManifestElement().getElementsByTagName("meta-data").let { items ->
            (0 until items.length).map { items.item(it) as Element }
        }.single { it.getAttribute("android:name") == "moe.antimony.hoshi.VIDEO_PLAYER" }
        assertTrue(declared.getAttribute("android:value") == "\${videoPlayer}")
    }

    @Test
    fun processTextLookupActivityAppearsInAndroidSelectedTextProcessMenu() {
        val activity = processTextLookupActivityManifestElement()

        assertTrue(
            "The overlay lookup activity must be offered in Android's selected-text PROCESS_TEXT menu for plain text.",
            activity.hasIntentFilter(
                actionName = "android.intent.action.PROCESS_TEXT",
                mimeType = "text/plain",
            ),
        )
        assertTrue(
            "The selected-text lookup entry must render as an overlay instead of opening the main app shell.",
            activity.getAttribute("android:theme") == "@style/Theme.HoshiReader.ProcessTextOverlay",
        )
        assertTrue(
            "External lookup actions must not reuse Hoshi's main task, otherwise SEND/TRANSLATE can show MainActivity behind the popup.",
            activity.getAttribute("android:taskAffinity").isEmpty(),
        )
    }

    @Test
    fun processTextLookupActivityHandlesTranslateAndSendWithSeparateFilters() {
        val activity = processTextLookupActivityManifestElement()

        assertTrue(
            "ACTION_TRANSLATE must be handled without a MIME type so Android can offer Hoshi as a Translate target.",
            activity.hasIntentFilter(
                actionName = "android.intent.action.TRANSLATE",
                mimeType = null,
            ),
        )
        assertTrue(
            "ACTION_SEND must be handled for shared plain text.",
            activity.hasIntentFilter(
                actionName = "android.intent.action.SEND",
                mimeType = "text/plain",
            ),
        )
        assertFalse(
            "PROCESS_TEXT, TRANSLATE, and SEND actions must stay in separate intent filters.",
            activity.hasIntentFilterWithMultipleActions(),
        )
    }

    private fun mainActivityManifestElement(): Element {
        return activityManifestElement(".MainActivity")
    }

    private fun processTextLookupActivityManifestElement(): Element {
        return activityManifestElement(".features.dictionary.ProcessTextLookupActivity")
    }

    private fun applicationManifestElement(): Element {
        return manifestDocument().documentElement
            .getElementsByTagName("application")
            .item(0) as Element
    }

    private fun Element.hasIntentFilter(
        actionName: String,
        mimeType: String? = null,
        requiredSchemes: Set<String> = emptySet(),
        requiredCategories: Set<String> = emptySet(),
    ): Boolean {
        val filters = getElementsByTagName("intent-filter")
        for (filterIndex in 0 until filters.length) {
            val filter = filters.item(filterIndex) as Element
            val actions = filter.getElementsByTagName("action")
            val data = filter.getElementsByTagName("data")
            val actionNames = (0 until actions.length).map { index ->
                val action = actions.item(index) as Element
                action.getAttribute("android:name")
            }
            val categories = filter.getElementsByTagName("category")
            val categoryNames = (0 until categories.length).map { index ->
                val category = categories.item(index) as Element
                category.getAttribute("android:name")
            }.toSet()
            val mimeTypes = (0 until data.length).map { index ->
                val item = data.item(index) as Element
                item.getAttribute("android:mimeType")
            }
            val schemes = (0 until data.length).map { index ->
                val item = data.item(index) as Element
                item.getAttribute("android:scheme")
            }
            if (actionNames != listOf(actionName)) continue
            if (mimeType == null && mimeTypes.isNotEmpty()) continue
            if (mimeType != null && mimeType !in mimeTypes) continue
            if (!schemes.containsAll(requiredSchemes)) continue
            if (!categoryNames.containsAll(requiredCategories)) continue
            return true
        }
        return false
    }

    private fun Element.hasIntentFilterWithMultipleActions(): Boolean {
        val filters = getElementsByTagName("intent-filter")
        for (filterIndex in 0 until filters.length) {
            val filter = filters.item(filterIndex) as Element
            val actionCount = filter.getElementsByTagName("action").length
            if (actionCount > 1) return true
        }
        return false
    }

    private fun activityManifestElement(name: String): Element {
        val document = manifestDocument()
        val activities = document.getElementsByTagName("activity")
        for (index in 0 until activities.length) {
            val element = activities.item(index) as Element
            if (element.getAttribute("android:name") == name) {
                return element
            }
        }
        error("$name not found in AndroidManifest.xml")
    }

    private fun manifestDocument() = DocumentBuilderFactory.newInstance()
        .newDocumentBuilder()
        .parse(File("src/main/AndroidManifest.xml"))

}

package moe.antimony.hoshi.features.backup

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class PortableSettingsBackupTest {
    private val rules = File("src/main/res/xml")
    private val parser = DocumentBuilderFactory.newInstance().newDocumentBuilder()
    private val legacy = parser.parse(File(rules, "backup_rules.xml")).documentElement
    private val modern = parser.parse(File(rules, "data_extraction_rules.xml")).documentElement

    @Test
    fun allBackupModesPreserveAnkiDecksAndFieldMappingsWhileExcludingCredentials() {
        for ((section, transfer) in listOf(
            legacy to false, legacy to true,
            modern.section("cloud-backup") to false, modern.section("device-transfer") to true,
        )) {
            assertTrue(section.includes("file", "datastore/anki_settings.preferences_pb", transfer))
            assertFalse(section.includes("file", "datastore/http-sync-settings.preferences_pb", transfer))
            assertFalse(section.includes("file", "datastore/ai-chat-settings.preferences_pb", transfer))
            assertFalse(section.includes("sharedpref", "google-drive-device-code-auth.xml", transfer))
            assertFalse(section.includes("file", "datastore/anonymous-stats-settings.preferences_pb", transfer))
            // Holds this device's choice of the edition with or without the video player.
            assertFalse(section.includes("file", "datastore/update-downloads.preferences_pb", transfer))
        }
    }

    @Test
    fun deviceTransfersKeepTheLibraryOnBothRuleFormatsAndCloudBackupsStaySmall() {
        val deviceOnly = listOf(
            "file" to "Books/example/page.png",
            "file" to "Dictionaries/example/index.json",
            "file" to "Audio/android.db",
            "file" to "Fonts/custom.ttf",
            "file" to "News/feed.json",
            "file" to "ReadingPositions/position.json",
            "file" to "sentence_reader_positions.json",
            "file" to "sentence_mode_positions.json",
            "file" to "offline-llm/model.gguf",
            "external" to "offline-llm/model.gguf",
        )
        for ((domain, path) in deviceOnly) {
            assertTrue("legacy transfer: $path", legacy.includes(domain, path, true))
            assertFalse("legacy cloud: $path", legacy.includes(domain, path, false))
            assertTrue("modern transfer: $path", modern.section("device-transfer").includes(domain, path, true))
            assertFalse("modern cloud: $path", modern.section("cloud-backup").includes(domain, path, false))
        }
    }

    private fun Element.section(name: String): Element = getElementsByTagName(name).item(0) as Element

    private fun Element.includes(domain: String, path: String, transfer: Boolean): Boolean {
        fun rules(tag: String): List<Element> {
            val elements = getElementsByTagName(tag)
            return (0 until elements.length).map { elements.item(it) as Element }
        }
        fun covers(rule: Element): Boolean {
            if (rule.getAttribute("domain") != domain) return false
            val flags = rule.getAttribute("requireFlags")
            if (flags.isNotEmpty() && !(transfer && flags == "deviceToDeviceTransfer")) return false
            val prefix = rule.getAttribute("path").trimEnd('/')
            return prefix == "." || path == prefix || path.startsWith("$prefix/")
        }
        val included = rules("include")
        return (included.isEmpty() || included.any(::covers)) && rules("exclude").none(::covers)
    }
}

package moe.antimony.hoshi.features.anki

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Serializable
data class AnkiDeck(
    val id: Long,
    val name: String,
)

@Serializable
data class AnkiNoteType(
    val id: Long,
    val name: String,
    val fields: List<String>,
)

@Serializable
data class AnkiNoteMappings(
    val id: Long?,
    val name: String?,
    val fields: Map<String, String>,
)

@Serializable
enum class AnkiBackendKind {
    AnkiDroid,
    AnkiConnect,
}

@Serializable
enum class AnkiDuplicateScope {
    Collection,
    Deck,
    DeckRoot,
}

@Serializable
data class AnkiSavedCatalog(
    // Null identifies AnkiDroid. Don't retain a previous server address after an edit.
    val connectId: Long?,
    val decks: List<AnkiDeck>,
    val noteTypes: List<AnkiNoteType>,
)

@Serializable
data class AnkiSettings(
    val backendKind: AnkiBackendKind = AnkiBackendKind.AnkiDroid,
    val selectedDeckId: Long? = null,
    val selectedDeckName: String? = null,
    val selectedNoteTypeId: Long? = null,
    val selectedNoteTypeName: String? = null,
    val availableDecks: List<AnkiDeck> = emptyList(),
    val availableNoteTypes: List<AnkiNoteType> = emptyList(),
    val fieldMappings: Map<String, String> = emptyMap(),
    val tags: String = "",
    val allowDupes: Boolean = false,
    val checkDuplicatesAcrossAllModels: Boolean = false,
    val duplicateScope: AnkiDuplicateScope = AnkiDuplicateScope.Collection,
    val compactGlossaries: Boolean = false,
    val embedMedia: Boolean = true,
    val ankiDroidForceSync: Boolean = false,
    val ankiConnectUrl: String = "",
    val ankiConnectForceSync: Boolean = false,
    // The active mapping stays in fieldMappings for compatibility with existing installs.
    val inactiveNoteMappings: List<AnkiNoteMappings> = emptyList(),
    val automaticNoteType: Boolean = false,
    val needsNoteTypeConfirmation: Boolean = false,
    val needsDeckSelection: Boolean = false,
    // Keep these out of exports and media requests until this note type exposes them again.
    val unavailableFieldMappings: Map<String, String> = emptyMap(),
    val catalogBeforeSwitch: AnkiSavedCatalog? = null,
)

internal fun AnkiSettings.sameProviderAs(other: AnkiSettings): Boolean =
    backendKind == other.backendKind &&
        (backendKind != AnkiBackendKind.AnkiConnect || ankiConnectUrl == other.ankiConnectUrl)

private val AnkiSettings.connectId: Long?
    get() = if (backendKind == AnkiBackendKind.AnkiConnect) ankiConnectStableId("provider", ankiConnectUrl) else null

// Keep a provider change reversible until the user fetches from the new collection.
internal fun AnkiSettings.withProvider(kind: AnkiBackendKind, url: String = ankiConnectUrl): AnkiSettings {
    val next = copy(backendKind = kind, ankiConnectUrl = url)
    if (sameProviderAs(next)) return next
    val saved = catalogBeforeSwitch ?: AnkiSavedCatalog(connectId, availableDecks, availableNoteTypes)
    return if (next.connectId == saved.connectId) {
        next.copy(availableDecks = saved.decks, availableNoteTypes = saved.noteTypes, catalogBeforeSwitch = null)
    } else {
        next.copy(availableDecks = emptyList(), availableNoteTypes = emptyList(), catalogBeforeSwitch = saved)
    }
}

internal fun AnkiSettings.findSelectedDeck(decks: List<AnkiDeck>): AnkiDeck? =
    decks.firstOrNull { it.id == selectedDeckId }
        ?: selectedDeckName?.let { name -> decks.firstOrNull { it.name == name } }

internal fun AnkiSettings.findSelectedNoteType(noteTypes: List<AnkiNoteType>): AnkiNoteType? =
    noteTypes.firstOrNull { it.id == selectedNoteTypeId }
        ?: selectedNoteTypeName?.let { name -> noteTypes.firstOrNull { it.name == name } }

data class AnkiPopupSettings(
    val isConfigured: Boolean = false,
    val useAnkiConnect: Boolean = false,
    val needsAudio: Boolean = false,
    val needsSasayakiAudio: Boolean = false,
    val allowDupes: Boolean = false,
    val compactGlossaries: Boolean = false,
    val useBookSync: Boolean = false,
) {
    val embedMedia: Boolean
        get() = isConfigured
}

internal fun Map<String, String>.referencesAnkiHandlebar(handlebar: String): Boolean =
    values.any { template -> handlebar in template }

@Serializable
data class DictionaryMedia(
    val dictionary: String,
    val path: String,
    val filename: String,
)

@Serializable
data class AnkiMiningPayload(
    val expression: String,
    val reading: String = "",
    val matched: String = "",
    val furiganaPlain: String = "",
    val frequenciesHtml: String = "",
    val freqHarmonicRank: String = "",
    val glossary: String = "",
    val glossaryFirst: String = "",
    val singleGlossaries: Map<String, String> = emptyMap(),
    val pitchPositions: String = "",
    val pitchCategories: String = "",
    val popupSelectionText: String = "",
    val audio: String = "",
    val selectedDictionary: String = "",
    val dictionaryMedia: List<DictionaryMedia> = emptyList(),
) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun fromJson(rawJson: String): AnkiMiningPayload {
            val root = json.parseToJsonElement(rawJson).jsonObject
            val singleGlossaries = root.string("singleGlossaries")
                .takeIf { it.isNotBlank() }
                ?.let { runCatching { json.decodeFromString<Map<String, String>>(it) }.getOrNull() }
                .orEmpty()
            val dictionaryMedia = root.string("dictionaryMedia")
                .takeIf { it.isNotBlank() }
                ?.let { runCatching { json.decodeFromString<List<DictionaryMedia>>(it) }.getOrNull() }
                .orEmpty()
            return AnkiMiningPayload(
                expression = root.string("expression"),
                reading = root.string("reading"),
                matched = root.string("matched"),
                furiganaPlain = root.string("furiganaPlain"),
                frequenciesHtml = root.string("frequenciesHtml"),
                freqHarmonicRank = root.string("freqHarmonicRank"),
                glossary = root.string("glossary"),
                glossaryFirst = root.string("glossaryFirst"),
                singleGlossaries = singleGlossaries,
                pitchPositions = root.string("pitchPositions"),
                pitchCategories = root.string("pitchCategories"),
                popupSelectionText = root.string("popupSelectionText"),
                audio = root.string("audio"),
                selectedDictionary = root.string("selectedDictionary"),
                dictionaryMedia = dictionaryMedia,
            )
        }

        private fun JsonObject.string(key: String): String =
            this[key]?.jsonPrimitive?.contentOrNull.orEmpty()
    }
}

data class AnkiMiningContext(
    val sentence: String,
    val documentTitle: String? = null,
    val coverPath: String? = null,
    val sasayakiAudioPath: String? = null,
    val sentenceOffset: Int? = null,
    val videoMining: AnkiVideoSource? = null,
    val videoFields: AnkiVideoFields? = null,
    /** A matched audiobook cue can fail to export before it has a file path. */
    val sasayakiAudioRequested: Boolean = false,
    /** Resolved from immutable native page metadata only when Add is pressed. */
    val mangaBubble: (() -> ByteArray?)? = null,
)

object AnkiHandlebarRenderer {
    private val handlebarRegex = Regex("""\[sound:(\{(?:sasayaki-)?audio\})\]|\{[^}]*\}""")
    private const val SingleGlossaryPrefix = "{single-glossary-"

    fun render(
        template: String,
        payload: AnkiMiningPayload,
        context: AnkiMiningContext,
    ): String = handlebarRegex.replace(template) { match ->
        // Backends can return either a filename or an already wrapped Anki sound tag.
        val wrapped = match.groups[1]?.value
        val value = handlebarToValue(wrapped ?: match.value, payload, context)
        if (wrapped == null || value.isBlank() || value.startsWith("[sound:")) value else "[sound:$value]"
    }

    private fun handlebarToValue(
        handlebar: String,
        payload: AnkiMiningPayload,
        context: AnkiMiningContext,
    ): String {
        if (handlebar.startsWith(SingleGlossaryPrefix)) {
            val dictionary = handlebar.removePrefix(SingleGlossaryPrefix).removeSuffix("}")
            return payload.singleGlossaryForDictionary(dictionary)
        }
        return when (handlebar) {
            "{expression}" -> payload.expression
            "{reading}" -> payload.reading
            "{furigana-plain}" -> payload.furiganaPlain
            "{audio}" -> payload.audio
            "{glossary}" -> payload.glossary
            "{glossary-first}" -> payload.glossaryFirst
            "{selected-glossary}" -> payload.singleGlossaryForDictionary(payload.selectedDictionary)
            "{popup-selection-text}" -> payload.popupSelectionText.ankiText()
            "{sentence}" -> context.videoFields?.highlight(payload.matched, context.sentenceOffset) ?: sentenceValue(payload, context)
            "{sentence-furigana}" -> context.videoFields?.readings ?: context.sentence.ankiText()
            "{sentence-translation}" -> context.videoFields?.translation.orEmpty()
            "{video-screenshot}" -> context.videoFields?.picture.orEmpty()
            "{frequencies}" -> payload.frequenciesHtml
            "{frequency-harmonic-rank}" -> payload.freqHarmonicRank
            "{pitch-accent-positions}" -> payload.pitchPositions
            "{pitch-accent-categories}" -> payload.pitchCategories
            "{document-title}" -> context.documentTitle.orEmpty().let { if (context.videoFields == null) it.ankiText() else it }
            "{book-cover}" -> context.coverPath.orEmpty()
            "{sasayaki-audio}" -> context.sasayakiAudioPath.orEmpty()
            else -> ""
        }
    }

    private fun AnkiMiningPayload.singleGlossaryForDictionary(dictionary: String): String {
        if (dictionary.isBlank()) return ""
        singleGlossaries[dictionary]?.let { return it }
        val normalizedDictionary = dictionary.normalizedDictionaryName()
        return singleGlossaries.entries.firstOrNull { (name, _) ->
            name.normalizedDictionaryName() == normalizedDictionary
        }?.value.orEmpty()
    }

    private fun String.normalizedDictionaryName(): String =
        trim().replace(Regex("""\s*\[[^\]]+\]\s*$"""), "")

    private fun sentenceValue(payload: AnkiMiningPayload, context: AnkiMiningContext): String {
        val sentence = context.sentence
        val matched = payload.matched.takeIf { it.isNotBlank() } ?: return sentence.ankiText()
        val start = context.sentenceOffset?.takeIf { it >= 0 && sentence.startsWith(matched, it) } ?: sentence.indexOf(matched)
        if (start < 0) return sentence.ankiText()
        return sentence.take(start).ankiText() + "<b>${matched.ankiText()}</b>" + sentence.drop(start + matched.length).ankiText()
    }

    /** Anki fields are HTML. In a book or on a page, `<` and `&` are only characters. */
    private fun String.ankiText(): String =
        replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}

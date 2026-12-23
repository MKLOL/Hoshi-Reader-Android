package moe.antimony.hoshi.features.reader

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import moe.antimony.hoshi.core.shared.HoshiCore

/** Each preference has its own logical clock, so independent offline edits can both survive. */
@Serializable
data class ReaderSettingRecord(val value: JsonElement, val editedAt: Long, val deviceId: String)

data class ReaderSettingsSyncSnapshot(val deviceId: String, val records: Map<String, ReaderSettingRecord>)

interface ReaderSettingsSyncStore {
    suspend fun snapshot(): ReaderSettingsSyncSnapshot
    suspend fun merge(remote: Map<String, ReaderSettingRecord>): Boolean

    /** Recheck the account after queued storage work, immediately before applying remote values. */
    suspend fun merge(
        remote: Map<String, ReaderSettingRecord>,
        stillCurrent: suspend () -> Boolean,
    ): Boolean = if (stillCurrent()) merge(remote) else false

    /** The server's latest settings write: the time is at least that, whatever this device's clock says. */
    suspend fun noteServerTime(millis: Long) {}
}

/** Explicit wire allowlist: never serialize an entire settings/repository object. */
internal object ReaderSettingsSyncCodec {
    const val MANGA_TEXT_ENLARGEMENT_KEY = "mangaTextEnlargement.android"
    const val MAX_RECORDS = 256
    const val MAX_TIMESTAMP = 253402300799999L
    /** The shared validation rejects a record stamped further ahead than this. */
    private const val CLOCK_SKEW_MILLIS = 86_400_000L
    private val json = Json { ignoreUnknownKeys = true }

    private class Field(
        val name: String,
        val read: (ReaderSettings) -> JsonElement,
        val apply: (ReaderSettings, JsonElement) -> ReaderSettings?,
    )

    private val fields = listOf(
        boolean("disablePageTurnAnimation", { it.disablePageTurnAnimation }) { settings, value -> settings.copy(disablePageTurnAnimation = value) },
        boolean("systemLightSepia", { it.systemLightSepia }) { settings, value -> settings.copy(systemLightSepia = value) },
        boolean("sepiaInvertInDark", { it.sepiaInvertInDark }) { settings, value -> settings.copy(sepiaInvertInDark = value) },
        boolean("verticalWriting", { it.verticalWriting }) { settings, value -> settings.copy(verticalWriting = value) },
        boolean("hideFurigana", { it.hideFurigana }) { settings, value -> settings.copy(hideFurigana = value) },
        boolean("showSentenceTranslations", { it.showSentenceTranslations }) { settings, value -> settings.copy(showSentenceTranslations = value) },
        boolean("continuousMode", { it.continuousMode }) { settings, value -> settings.copy(continuousMode = value) },
        boolean("showStatisticsToggle", { it.showStatisticsToggle }) { settings, value -> settings.copy(showStatisticsToggle = value) },
        boolean("showReadingSpeed", { it.showReadingSpeed }) { settings, value -> settings.copy(showReadingSpeed = value) },
        boolean("showReadingTime", { it.showReadingTime }) { settings, value -> settings.copy(showReadingTime = value) },
        boolean("avoidPageBreak", { it.avoidPageBreak }) { settings, value -> settings.copy(avoidPageBreak = value) },
        boolean("justifyText", { it.justifyText }) { settings, value -> settings.copy(justifyText = value) },
        boolean("blurImages", { it.blurImages }) { settings, value -> settings.copy(blurImages = value) },
        boolean("layoutAdvanced", { it.layoutAdvanced }) { settings, value -> settings.copy(layoutAdvanced = value) },
        boolean("showTitle", { it.showTitle }) { settings, value -> settings.copy(showTitle = value) },
        boolean("showCharacters", { it.showCharacters }) { settings, value -> settings.copy(showCharacters = value) },
        boolean("showPercentage", { it.showPercentage }) { settings, value -> settings.copy(showPercentage = value) },
        boolean("alwaysShowProgress", { it.alwaysShowProgress }) { settings, value -> settings.copy(alwaysShowProgress = value) },
        boolean("showProgressTop", { it.showProgressTop }) { settings, value -> settings.copy(showProgressTop = value) },
        boolean("showReaderBackButton", { it.showReaderBackButton }) { settings, value -> settings.copy(showReaderBackButton = value) },
        boolean("popupActionBar", { it.popupActionBar }) { settings, value -> settings.copy(popupActionBar = value) },
        boolean("popupFullWidth", { it.popupFullWidth }) { settings, value -> settings.copy(popupFullWidth = value) },
        boolean("popupSwipeToDismiss", { it.popupSwipeToDismiss }) { settings, value -> settings.copy(popupSwipeToDismiss = value) },
        boolean("popupReducedMotionScrolling", { it.popupReducedMotionScrolling }) { settings, value -> settings.copy(popupReducedMotionScrolling = value) },
        boolean("volumeKeysTurnPages", { it.volumeKeysTurnPages }) { settings, value -> settings.copy(volumeKeysTurnPages = value) },
        boolean("volumeKeysSeekSasayaki", { it.volumeKeysSeekSasayaki }) { settings, value -> settings.copy(volumeKeysSeekSasayaki = value) },
        boolean("reverseVolumeKeyDirection", { it.reverseVolumeKeyDirection }) { settings, value -> settings.copy(reverseVolumeKeyDirection = value) },
        boolean("keepScreenOnWhileReading", { it.keepScreenOnWhileReading }) { settings, value -> settings.copy(keepScreenOnWhileReading = value) },
        boolean("mangaSingleTapLookup", { it.mangaSingleTapLookup }) { settings, value -> settings.copy(mangaSingleTapLookup = value) },
        boolean("mangaUseNotoSansJp", { it.mangaUseNotoSansJp }) { settings, value -> settings.copy(mangaUseNotoSansJp = value) },
        boolean("mangaShowCopyButton", { it.mangaShowCopyButton }) { settings, value -> settings.copy(mangaShowCopyButton = value) },
        Field(MANGA_TEXT_ENLARGEMENT_KEY, { settings ->
            JsonObject(mapOf(
                "enabled" to JsonPrimitive(settings.mangaEnlargeSmallText),
                "amount" to JsonPrimitive(settings.mangaSmallTextAmount),
                "threshold" to JsonPrimitive(settings.mangaSmallTextThreshold),
            ))
        }, { settings, element ->
            mangaEnlargement(element)?.let { (enabled, amount, threshold) -> settings.copy(
                mangaEnlargeSmallText = enabled, mangaSmallTextAmount = amount, mangaSmallTextThreshold = threshold,
            ) }
        }),
        boolean("mangaShowFurigana", { it.mangaShowFurigana }) { settings, value -> settings.copy(mangaShowFurigana = value) },
        integer("fontSize", { it.fontSize }) { settings, value -> settings.copy(fontSize = value) },
        integer("chapterSwipeDistance", { it.chapterSwipeDistance }) { settings, value -> settings.copy(chapterSwipeDistance = value) },
        integer("horizontalPadding", { it.horizontalPadding }) { settings, value -> settings.copy(horizontalPadding = value) },
        integer("verticalPadding", { it.verticalPadding }) { settings, value -> settings.copy(verticalPadding = value) },
        integer("popupWidth", { it.popupWidth }) { settings, value -> settings.copy(popupWidth = value) },
        integer("popupHeight", { it.popupHeight }) { settings, value -> settings.copy(popupHeight = value) },
        integer("popupSwipeThreshold", { it.popupSwipeThreshold }) { settings, value -> settings.copy(popupSwipeThreshold = value) },
        integer("popupReducedMotionScrollPercent", { it.popupReducedMotionScrollPercent }) { settings, value -> settings.copy(popupReducedMotionScrollPercent = value) },
        integer("popupReducedMotionSwipeThreshold", { it.popupReducedMotionSwipeThreshold }) { settings, value -> settings.copy(popupReducedMotionSwipeThreshold = value) },
        decimal("lineHeight", { it.lineHeight }) { settings, value -> settings.copy(lineHeight = value) },
        decimal("characterSpacing", { it.characterSpacing }) { settings, value -> settings.copy(characterSpacing = value) },
        decimal("paragraphSpacing", { it.paragraphSpacing }) { settings, value -> settings.copy(paragraphSpacing = value) },
        decimal("popupScale", { it.popupScale }) { settings, value -> settings.copy(popupScale = value) },
        color("customBackgroundColor", { it.customBackgroundColor }) { settings, value -> settings.copy(customBackgroundColor = value) },
        color("customTextColor", { it.customTextColor }) { settings, value -> settings.copy(customTextColor = value) },
        color("customInfoColor", { it.customInfoColor }) { settings, value -> settings.copy(customInfoColor = value) },
        enumField("theme", ReaderTheme.entries, { it.theme }, { it.name }) { settings, value -> settings.copy(theme = value) },
        enumField("uiTheme", ReaderInterfaceTheme.entries, { it.uiTheme }, { it.name }) { settings, value -> settings.copy(uiTheme = value) },
        field("selectedFont", { it.selectedFont }, { JsonPrimitive(it) }, { value ->
            value.stringValue()?.let(ReaderFontManager::normalizeDefaultFont)
        }) { settings, value -> settings.copy(selectedFont = value) },
        nullableDecimal("dictionaryCard.width", { it.dictionaryCard.width }) { settings, value -> settings.copy(dictionaryCard = settings.dictionaryCard.copy(width = value)) },
        nullableDecimal("dictionaryCard.height", { it.dictionaryCard.height }) { settings, value -> settings.copy(dictionaryCard = settings.dictionaryCard.copy(height = value)) },
        nullableDecimal("dictionaryCard.scale", { it.dictionaryCard.scale }) { settings, value -> settings.copy(dictionaryCard = settings.dictionaryCard.copy(scale = value)) },
        nullableDecimal("dictionaryCard.fontScale", { it.dictionaryCard.fontScale }) { settings, value -> settings.copy(dictionaryCard = settings.dictionaryCard.copy(fontScale = value)) },
        nullableDecimal("translationCard.width", { it.translationCard.width }) { settings, value -> settings.copy(translationCard = settings.translationCard.copy(width = value)) },
        nullableDecimal("translationCard.height", { it.translationCard.height }) { settings, value -> settings.copy(translationCard = settings.translationCard.copy(height = value)) },
        nullableDecimal("translationCard.scale", { it.translationCard.scale }) { settings, value -> settings.copy(translationCard = settings.translationCard.copy(scale = value)) },
        nullableDecimal("translationCard.fontScale", { it.translationCard.fontScale }) { settings, value -> settings.copy(translationCard = settings.translationCard.copy(fontScale = value)) },
    ).associateBy { it.name }

    fun values(settings: ReaderSettings): Map<String, JsonElement> = fields.mapValues { it.value.read(settings) }

    fun apply(settings: ReaderSettings, name: String, value: JsonElement): ReaderSettings =
        fields[name]?.takeIf { isValidValue(name, value) }?.apply?.invoke(settings, value) ?: settings

    fun isValidDeviceId(value: String): Boolean =
        HoshiCore.call("conflicts.settings-device", buildJsonObject { put("id", value) }).jsonPrimitive.booleanOrNull == true

    fun isValidRecord(name: String, record: ReaderSettingRecord): Boolean =
        areValidRecords(mapOf(name to record))

    fun areValidRecords(records: Map<String, ReaderSettingRecord>): Boolean =
        validation(records) == "valid"

    // Older builds journaled E-ink mode. Retain unknown fields for other clients, but
    // never let this retired field participate in merges, clocks or outgoing mirrors.
    fun withoutLegacyDeviceSettings(records: Map<String, ReaderSettingRecord>): Map<String, ReaderSettingRecord> =
        records - "eInkMode"

    fun validatedRecords(records: Map<String, ReaderSettingRecord>): Map<String, ReaderSettingRecord> {
        require(areValidRecords(records)) { "Invalid reader settings sync records" }
        return withoutLegacyDeviceSettings(records)
    }

    fun validateIncomingRecords(records: Map<String, ReaderSettingRecord>, nowMillis: Long): Map<String, ReaderSettingRecord> {
        val status = validation(records, nowMillis = nowMillis)
        require(status != "invalid") { "Invalid reader settings sync records" }
        require(status == "valid") { "Reader settings sync clock is too far ahead" }
        return withoutLegacyDeviceSettings(records)
    }

    /**
     * A device whose clock was wrong stamps its changes in the future, where they outrank every
     * later choice. They are left out, and the rest of that device's choices still count.
     */
    fun withoutFutureRecords(records: Map<String, ReaderSettingRecord>, nowMillis: Long): Map<String, ReaderSettingRecord> =
        records.filterValues { it.editedAt <= nowMillis + CLOCK_SKEW_MILLIS }

    /**
     * Once the clock is right again, this device's own future choices count as made now. Another
     * device's are dropped: the setting keeps its value here until that device sends it with a
     * real time. A clock that is behind makes true dates look like that, which is why [nowMillis]
     * must include [ReaderSettingsSyncStore.noteServerTime].
     */
    fun correctFutureRecords(
        records: Map<String, ReaderSettingRecord>,
        deviceId: String,
        nowMillis: Long,
    ): Map<String, ReaderSettingRecord> {
        val kept = withoutFutureRecords(records, nowMillis)
        if (kept.size == records.size) return records
        val editedAt = nextTimestamp(nowMillis, kept)
        return kept + (records - kept.keys).filterValues { it.deviceId == deviceId }.mapValues { it.value.copy(editedAt = editedAt) }
    }

    fun nextTimestamp(nowMillis: Long, records: Map<String, ReaderSettingRecord>): Long =
        requireNotNull(HoshiCore.call("conflicts.settings-next-clock", buildJsonObject {
            put("now", nowMillis)
            put("previous", records.values.maxOfOrNull { it.editedAt } ?: 0L)
        }).jsonPrimitive.longOrNull) { "Reader settings sync clock exhausted" }

    fun areValidSasayakiRecords(records: Map<String, ReaderSettingRecord>): Boolean =
        validation(records, onlySasayaki = true) == "valid"

    fun isValidValue(name: String, value: JsonElement, sasayaki: Boolean = false): Boolean =
        HoshiCore.call("conflicts.settings-value", buildJsonObject {
            put("name", name)
            put("value", value.validationValue(name))
            if (sasayaki) put("sasayaki", true)
        }).jsonPrimitive.booleanOrNull == true

    private fun validation(
        records: Map<String, ReaderSettingRecord>,
        nowMillis: Long? = null,
        onlySasayaki: Boolean = false,
    ): String? {
        if (records.isEmpty()) return "valid"
        // Leave the original JSON in its journal. The compact input preserves Kotlin's
        // integer-versus-decimal parsing and original serialized UTF-16 length.
        val payload = buildJsonObject {
            put("records", JsonArray(records.map { (name, record) ->
                buildJsonObject {
                    put("name", name)
                    put("editedAt", record.editedAt)
                    put("deviceId", record.deviceId)
                    put("value", record.value.validationValue(name))
                    put("encodedLength", record.value.toString().length)
                }
            }))
            if (nowMillis != null) put("now", nowMillis)
            if (onlySasayaki) {
                put("sasayaki", true)
                put("onlySasayaki", true)
            }
        }
        return HoshiCore.call("conflicts.settings-records", payload).jsonPrimitive.contentOrNull
    }

    fun encode(records: Map<String, ReaderSettingRecord>): String = json.encodeToString(records)

    // Corrupt sync metadata must not be silently replaced by an unversioned snapshot.
    fun decode(value: String?): Map<String, ReaderSettingRecord> = value?.let {
        validatedRecords(json.decodeFromString<Map<String, ReaderSettingRecord>>(it))
    }.orEmpty()

    fun isNewer(candidate: ReaderSettingRecord, current: ReaderSettingRecord?): Boolean =
        winningFields(mapOf("value" to candidate), current?.let { mapOf("value" to it) }.orEmpty()).isNotEmpty()

    fun winningFields(candidates: Map<String, ReaderSettingRecord>, current: Map<String, ReaderSettingRecord>): List<String> {
        if (candidates.isEmpty()) return emptyList()
        return json.decodeFromJsonElement(HoshiCore.call("conflicts.settings-winners", buildJsonObject {
            put("candidates", JsonArray(candidates.map { (name, record) -> record.revision(name) }))
            put("current", JsonObject(current.filterKeys(candidates::containsKey).mapValues { it.value.revision() }))
        }))
    }

    private fun ReaderSettingRecord.revision(name: String? = null): JsonObject = buildJsonObject {
        if (name != null) put("name", name)
        put("editedAt", editedAt)
        put("deviceId", deviceId)
    }

    private fun JsonElement.validationValue(name: String): JsonElement =
        if (name in setOf(MANGA_TEXT_ENLARGEMENT_KEY, "mangaTextEnlargement.ios") && this is JsonObject) {
            JsonObject(listOf("enabled", "amount", "threshold").mapNotNull { key ->
                this[key]?.let { key to it.validationPrimitive() }
            }.toMap())
        } else validationPrimitive()

    private fun JsonElement.validationPrimitive(): JsonElement {
        if (this == JsonNull || this is JsonPrimitive && isString) return this
        val value = this as? JsonPrimitive ?: return JsonArray(emptyList())
        return value.longOrNull?.let(::JsonPrimitive)
            ?: value.doubleOrNull?.takeIf(Double::isFinite)?.let(::JsonPrimitive)
            ?: value.booleanOrNull?.let(::JsonPrimitive)
            ?: JsonArray(emptyList())
    }

    private fun <T : Any> field(
        name: String,
        get: (ReaderSettings) -> T,
        encode: (T) -> JsonElement,
        decode: (JsonElement) -> T?,
        set: (ReaderSettings, T) -> ReaderSettings,
    ) = Field(name, { encode(get(it)) }, { settings, element -> decode(element)?.let { set(settings, it) } })

    private fun boolean(name: String, get: (ReaderSettings) -> Boolean, set: (ReaderSettings, Boolean) -> ReaderSettings) =
        field(name, get, { JsonPrimitive(it) }, { it.typedPrimitive()?.booleanOrNull }, set)

    private fun integer(name: String, get: (ReaderSettings) -> Int, set: (ReaderSettings, Int) -> ReaderSettings) =
        field(name, get, { JsonPrimitive(it) }, { it.typedPrimitive()?.intOrNull }, set)

    // Match DataStore's Float precision, including in the defaults used for first-run seeding.
    private fun decimal(name: String, get: (ReaderSettings) -> Double, set: (ReaderSettings, Double) -> ReaderSettings) =
        field(name, get, { JsonPrimitive(it.toFloat().toDouble()) }, {
            it.typedPrimitive()?.doubleOrNull
        }, set)

    private fun color(name: String, get: (ReaderSettings) -> Long, set: (ReaderSettings, Long) -> ReaderSettings) =
        field(name, get, { JsonPrimitive(it) }, { it.typedPrimitive()?.longOrNull }, set)

    private fun <T : Any> enumField(name: String, entries: List<T>, get: (ReaderSettings) -> T, raw: (T) -> String, set: (ReaderSettings, T) -> ReaderSettings) =
        field(name, get, { JsonPrimitive(raw(it)) }, { value -> entries.firstOrNull { raw(it) == value.stringValue() } }, set)

    private fun nullableDecimal(
        name: String,
        get: (ReaderSettings) -> Double?,
        set: (ReaderSettings, Double?) -> ReaderSettings,
    ) = Field(name, { get(it)?.let(::JsonPrimitive) ?: JsonNull }, { settings, element ->
        if (element == JsonNull) set(settings, null) else element.typedPrimitive()?.doubleOrNull?.let { set(settings, it) }
    })

    private fun JsonElement.typedPrimitive(): JsonPrimitive? = (this as? JsonPrimitive)?.takeUnless { it.isString }
    private fun JsonElement.stringValue(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun mangaEnlargement(element: JsonElement): Triple<Boolean, Int, Int>? {
        val value = element as? JsonObject ?: return null
        val enabled = value["enabled"]?.typedPrimitive()?.booleanOrNull ?: return null
        val amount = value["amount"]?.typedPrimitive()?.intOrNull ?: return null
        val threshold = value["threshold"]?.typedPrimitive()?.intOrNull ?: return null
        return Triple(enabled, amount, threshold)
    }
}

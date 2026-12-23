package moe.antimony.hoshi.features.reader

import android.content.Context
import androidx.annotation.StringRes
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.sync.StatisticsSyncMode
import java.util.Locale
import java.util.UUID

/** Streak goals the settings keep, in minutes. */
val STATISTICS_STREAK_MINIMUM_MINUTES_RANGE: IntRange = 1..600

/** Hours a reading day may start at. */
val STATISTICS_DAY_RESET_HOUR_RANGE: IntRange = 0..23

data class ReaderSettings(
    val theme: ReaderTheme = ReaderTheme.System,
    val eInkMode: Boolean = false,
    val disablePageTurnAnimation: Boolean = false,
    val uiTheme: ReaderInterfaceTheme = ReaderInterfaceTheme.System,
    val systemLightSepia: Boolean = false,
    val sepiaInvertInDark: Boolean = false,
    val customBackgroundColor: Long = 0xFFFFFFFF,
    val customTextColor: Long = 0xFF000000,
    val customInfoColor: Long = 0xFF999999,
    val verticalWriting: Boolean = true,
    val selectedFont: String = ReaderFontManager.defaultMinchoFont,
    val fontSize: Int = 22,
    val hideFurigana: Boolean = false,
    val showSentenceTranslations: Boolean = true,
    val continuousMode: Boolean = false,
    val statisticsSyncEnabled: Boolean = false,
    val statisticsSyncMode: StatisticsSyncMode = StatisticsSyncMode.Merge,
    /** Minutes read in a day for it to count towards the reading streak. */
    val statisticsStreakMinimumMinutes: Int = 10,
    /** Local wall-clock hour at which a new streak day begins. */
    val statisticsDayResetHour: Int = 3,
    /**
     * Epoch milliseconds when the streak goal or day reset was last chosen (0: never). HTTP
     * sync applies the newest goal and reset choice on every device.
     */
    val statisticsSettingsUpdatedAt: Long = 0L,
    /**
     * The previous shared statistics zone. Preserved for older sync clients.
     */
    val statisticsTimeZone: String? = null,
    val showStatisticsToggle: Boolean = false,
    val showReadingSpeed: Boolean = false,
    val showReadingTime: Boolean = false,
    val chapterSwipeDistance: Int = 20,
    val horizontalPadding: Int = 5,
    val verticalPadding: Int = 0,
    val avoidPageBreak: Boolean = false,
    val justifyText: Boolean = false,
    val blurImages: Boolean = false,
    val layoutAdvanced: Boolean = false,
    val lineHeight: Double = 1.65,
    val characterSpacing: Double = 0.0,
    val paragraphSpacing: Double = 0.0,
    val showTitle: Boolean = true,
    val showCharacters: Boolean = true,
    val showPercentage: Boolean = true,
    val alwaysShowProgress: Boolean = true,
    val showProgressTop: Boolean = true,
    val showReaderBackButton: Boolean = true,
    val popupWidth: Int = 320,
    val popupHeight: Int = 250,
    val popupScale: Double = 1.0,
    val dictionaryCard: PopupCardStyle = PopupCardStyle(),
    val translationCard: PopupCardStyle = PopupCardStyle(),
    val popupActionBar: Boolean = false,
    val popupFullWidth: Boolean = false,
    val popupSwipeToDismiss: Boolean = true,
    val popupSwipeThreshold: Int = 30,
    val popupReducedMotionScrolling: Boolean = false,
    val popupReducedMotionScrollPercent: Int = 100,
    val popupReducedMotionSwipeThreshold: Int = 40,
    val volumeKeysTurnPages: Boolean = false,
    val volumeKeysSeekSasayaki: Boolean = false,
    val reverseVolumeKeyDirection: Boolean = false,
    val keepScreenOnWhileReading: Boolean = false,
    /**
     * When `true`, a first tap on a manga OCR bubble both reveals it *and* runs the
     * dictionary lookup immediately. When `false` (the default), the first tap only
     * reveals — a second tap on the revealed bubble is required to look the word up.
     * The two-tap default exists so the lookup popup can't open on top of (and cover)
     * the bubble's ChatGPT / Copy action buttons; see MangaPageHtml's tap-handler.
     */
    val mangaSingleTapLookup: Boolean = false,
    /**
     * When `true`, the manga OCR overlay sets `font-family: 'Noto Sans JP', sans-serif`
     * on every text box, matching the Gnathonic mokuro-reader web app. When `false` (the
     * default), the WebView falls back to the platform's system sans-serif (which on
     * Android typically resolves to Noto Sans CJK JP anyway, so the visual change is
     * usually subtle — the explicit family is mostly a consistency knob).
     */
    val mangaUseNotoSansJp: Boolean = false,
    /**
     * When `true`, a revealed manga OCR bubble shows a Copy button next to its ChatGPT
     * translate button, both at the compact size. When `false` (the default), Copy is
     * hidden and the translate button is drawn larger so it is easier to hit.
     */
    val mangaShowCopyButton: Boolean = false,
    /** Keep the current reveal-size boost by default; off uses the original OCR glyph size. */
    val mangaEnlargeSmallText: Boolean = true,
    /** Percentage of the remaining room to the image-pixel cutoff. */
    val mangaSmallTextAmount: Int = 50,
    val mangaSmallTextThreshold: Int = 30,
    /** Generate readings for recognized manga text when revealing a bubble. */
    val mangaShowFurigana: Boolean = true,
    /** Dated goals, including the saved minimum before the first edit. */
    val statisticsGoalHistory: String = "",
) {
    val bottomOverlapPx: Int
        get() = if (verticalWriting) fontSize else 0

    val writingModeCss: String
        get() = if (verticalWriting) "vertical-rl" else "horizontal-tb"

    val imageWidthViewportRatio: Double
        get() = (100 - horizontalPadding).coerceAtLeast(1) / 100.0

    val continuousViewportHorizontalPaddingRatio: Double
        get() = if (continuousMode && verticalWriting) {
            horizontalPadding.coerceAtLeast(0) / 200.0
        } else {
            0.0
        }

    val continuousViewportVerticalPaddingRatio: Double
        get() = if (continuousMode && !verticalWriting) {
            verticalPadding.coerceAtLeast(0) / 200.0
        } else {
            0.0
        }

    val columnGapCss: String
        get() {
            if (verticalWriting) {
                return "calc(var(--hoshi-vertical-padding-gap, ${verticalPadding}vh) + ${bottomOverlapPx}px)"
            }
            return "${horizontalPadding}vw"
        }

    val pagePaddingCss: String
        get() = "var(--hoshi-vertical-padding-block, ${(verticalPadding / 2.0).cssNumber()}vh) ${(horizontalPadding / 2.0).cssNumber()}vw"

    val bottomPaddingCss: String
        get() = if (verticalWriting && bottomOverlapPx > 0) {
            "calc(var(--hoshi-vertical-padding-block, ${(verticalPadding / 2.0).cssNumber()}vh) + ${bottomOverlapPx}px)"
        } else {
            "var(--hoshi-vertical-padding-block, ${(verticalPadding / 2.0).cssNumber()}vh)"
        }

    val imageMaxWidthFallbackCss: String
        get() = "${100 - horizontalPadding}vw"

    val imageMaxHeightFallbackCss: String
        get() = "calc(var(--page-height, 100vh) - ${bottomOverlapPx}px)"

    val trailingSpacerHeightCss: String
        get() = if (verticalWriting) bottomPaddingCss else "0"

    val trailingSpacerWidthCss: String
        get() = if (verticalWriting) "0" else "${(horizontalPadding / 2.0).cssNumber()}vw"

    fun backgroundColor(systemDark: Boolean): Long {
        if (eInkMode) {
            return if (usesDarkInterface(systemDark)) 0xFF000000 else 0xFFFFFFFF
        }
        return when (theme) {
            ReaderTheme.System -> if (systemDark) 0xFF000000 else if (systemLightSepia) 0xFFF2E2C9 else 0xFFFFFFFF
            ReaderTheme.Dark -> 0xFF000000
            ReaderTheme.Sepia -> if (sepiaInvertInDark && systemDark) 0xFF17150F else 0xFFF2E2C9
            ReaderTheme.Light -> 0xFFFFFFFF
            ReaderTheme.Custom -> customBackgroundColor
        }
    }

    fun backgroundColorCss(systemDark: Boolean): String =
        backgroundColor(systemDark).toReaderCssColor(includeAlpha = !eInkMode && theme == ReaderTheme.Custom)

    /** The reading text color as ARGB, the native counterpart of [textColorCss]. */
    fun textColor(systemDark: Boolean): Long {
        if (eInkMode) {
            return if (usesDarkInterface(systemDark)) 0xFFFFFFFF else 0xFF000000
        }
        return when (theme) {
            ReaderTheme.System -> if (systemDark) 0xFFFFFFFF else if (systemLightSepia) 0xFF332A1B else 0xFF000000
            ReaderTheme.Light -> 0xFF000000
            ReaderTheme.Dark -> 0xFFFFFFFF
            ReaderTheme.Sepia -> if (sepiaInvertInDark && systemDark) 0xFFF2E2C9 else 0xFF332A1B
            ReaderTheme.Custom -> customTextColor
        }
    }

    fun textColorCss(systemDark: Boolean): String {
        if (eInkMode) {
            return if (usesDarkInterface(systemDark)) "#fff" else "#000"
        }
        return when (theme) {
            ReaderTheme.System -> if (systemDark) "#fff" else if (systemLightSepia) "#332A1B" else "#000"
            ReaderTheme.Light -> "#000"
            ReaderTheme.Dark -> "#fff"
            ReaderTheme.Sepia -> if (sepiaInvertInDark && systemDark) "#F2E2C9" else "#332A1B"
            ReaderTheme.Custom -> customTextColor.toReaderCssColor(includeAlpha = true)
        }
    }
}

enum class ReaderTheme(val label: String) {
    System("System"),
    Light("Light"),
    Dark("Dark"),
    Sepia("Sepia"),
    Custom("Custom"),
}

enum class ReaderInterfaceTheme(val label: String) {
    System("System"),
    Light("Light"),
    Dark("Dark");

    fun usesDarkInterface(systemDark: Boolean): Boolean = when (this) {
        System -> systemDark
        Light -> false
        Dark -> true
    }

    companion object {
        fun fromStorage(value: String?): ReaderInterfaceTheme =
            entries.firstOrNull { it.label == value || it.name == value } ?: System
    }
}

fun ReaderSettings.usesDarkInterface(systemDark: Boolean): Boolean = when (theme) {
    ReaderTheme.System -> systemDark
    ReaderTheme.Light -> false
    ReaderTheme.Dark -> true
    ReaderTheme.Sepia -> sepiaInvertInDark && systemDark
    ReaderTheme.Custom -> uiTheme.usesDarkInterface(systemDark)
}

fun ReaderSettings.usesDarkSystemBarIcons(systemDark: Boolean): Boolean =
    !usesDarkInterface(systemDark)

fun ReaderSettings.usesSepiaLightContent(systemDark: Boolean): Boolean =
    !eInkMode && (
        theme == ReaderTheme.Sepia && !(sepiaInvertInDark && systemDark) ||
            theme == ReaderTheme.System && systemLightSepia && !systemDark
        )

interface ReaderSettingsLegacySource {
    fun load(): ReaderSettings
}

class ReaderSettingsStore(context: Context) : ReaderSettingsLegacySource {
    private val preferences = context.getSharedPreferences("reader-settings", Context.MODE_PRIVATE)

    override fun load(): ReaderSettings = ReaderSettings(
        theme = preferences.getString("theme", null)
            ?.let { saved -> ReaderTheme.entries.firstOrNull { it.label == saved } }
            ?: ReaderTheme.System,
        eInkMode = preferences.getBoolean("eInkMode", false),
        disablePageTurnAnimation = preferences.getBoolean("disablePageTurnAnimation", false),
        uiTheme = ReaderInterfaceTheme.fromStorage(preferences.getString("uiTheme", null)),
        systemLightSepia = preferences.getBoolean("systemLightSepia", false),
        sepiaInvertInDark = preferences.getBoolean("sepiaInvertInDark", false),
        customBackgroundColor = preferences.getLong("customBackgroundColor", 0xFFFFFFFF),
        customTextColor = preferences.getLong("customTextColor", 0xFF000000),
        customInfoColor = preferences.getLong("customInfoColor", 0xFF999999),
        verticalWriting = preferences.getBoolean("verticalWriting", true),
        selectedFont = ReaderFontManager.normalizeDefaultFont(
            preferences.getString("selectedFont", null) ?: ReaderFontManager.defaultMinchoFont,
        ),
        fontSize = preferences.getInt("fontSize", 22),
        hideFurigana = preferences.getBoolean("readerHideFurigana", false),
        showSentenceTranslations = preferences.getBoolean("readerShowSentenceTranslations", true),
        continuousMode = preferences.getBoolean("continuousMode", false),
        statisticsSyncEnabled = preferences.getBoolean("statisticsEnableSync", false),
        statisticsSyncMode = StatisticsSyncMode.fromRawValue(preferences.getString("statisticsSyncMode", null)),
        showStatisticsToggle = preferences.getBoolean("readerShowStatisticsToggle", false),
        showReadingSpeed = preferences.getBoolean("readerShowReadingSpeed", false),
        showReadingTime = preferences.getBoolean("readerShowReadingTime", false),
        chapterSwipeDistance = preferences.getInt("chapterSwipeDistance", 20).coerceIn(10, 60),
        horizontalPadding = preferences.getInt("layoutHorizontalPadding", 5),
        verticalPadding = preferences.getInt("layoutVerticalPadding", 0),
        avoidPageBreak = preferences.getBoolean("avoidPageBreak", false),
        justifyText = preferences.getBoolean("justifyText", false),
        blurImages = preferences.getBoolean("blurImages", false),
        layoutAdvanced = preferences.getBoolean("layoutAdvanced", false),
        lineHeight = preferences.getFloat("lineHeight", 1.65f).toDouble(),
        characterSpacing = preferences.getFloat("characterSpacing", 0f).toDouble(),
        paragraphSpacing = preferences.getFloat("paragraphSpacing", 0f).toDouble(),
        showTitle = preferences.getBoolean("readerShowTitle", true),
        showCharacters = preferences.getBoolean("readerShowCharacters", true),
        showPercentage = preferences.getBoolean("readerShowPercentage", true),
        alwaysShowProgress = preferences.getBoolean("readerAlwaysShowProgress", true),
        showProgressTop = preferences.getBoolean("readerShowProgressTop", true),
        showReaderBackButton = preferences.getBoolean("readerShowBackButton", true),
        popupWidth = preferences.getInt("popupWidth", 320),
        popupHeight = preferences.getInt("popupHeight", 250),
        popupScale = preferences.getFloat("popupScale", 1.0f).toDouble().coerceIn(0.8, 1.5),
        dictionaryCard = PopupCardStyle.decode(preferences.getString("dictionaryCard", null)),
        translationCard = PopupCardStyle.decode(preferences.getString("translationCard", null)),
        popupActionBar = preferences.getBoolean("popupActionBar", false),
        popupFullWidth = preferences.getBoolean("popupFullWidth", false),
        popupSwipeToDismiss = preferences.getBoolean("popupSwipeToDismiss", true),
        popupSwipeThreshold = preferences.getInt("popupSwipeThreshold", 30).coerceIn(20, 60),
        popupReducedMotionScrolling = preferences.getBoolean("popupReducedMotionScrolling", false),
        popupReducedMotionScrollPercent = preferences.getInt("popupReducedMotionScrollPercent", 100).coerceIn(40, 100),
        popupReducedMotionSwipeThreshold = preferences.getInt("popupReducedMotionSwipeThreshold", 40).coerceIn(0, 100),
        volumeKeysTurnPages = preferences.getBoolean("volumeKeysTurnPages", false),
        volumeKeysSeekSasayaki = preferences.getBoolean("volumeKeysSeekSasayaki", false),
        reverseVolumeKeyDirection = preferences.getBoolean("reverseVolumeKeyDirection", false),
        keepScreenOnWhileReading = preferences.getBoolean("keepScreenOnWhileReading", false),
        mangaSingleTapLookup = preferences.getBoolean("mangaSingleTapLookup", false),
        mangaUseNotoSansJp = preferences.getBoolean("mangaUseNotoSansJp", false),
        mangaShowCopyButton = preferences.getBoolean("mangaShowCopyButton", false),
        mangaEnlargeSmallText = preferences.getBoolean("mangaEnlargeSmallText", true),
        mangaSmallTextAmount = preferences.getInt("mangaSmallTextAmount", 50).coerceIn(0, 100),
        mangaSmallTextThreshold = preferences.getInt("mangaSmallTextThreshold", 30).coerceIn(10, 60),
        mangaShowFurigana = preferences.getBoolean("mangaShowFurigana", true),
    )

    fun save(settings: ReaderSettings) {
        preferences.edit()
            .putString("theme", settings.theme.label)
            .putBoolean("eInkMode", settings.eInkMode)
            .putBoolean("disablePageTurnAnimation", settings.disablePageTurnAnimation)
            .putString("uiTheme", settings.uiTheme.label)
            .putBoolean("systemLightSepia", settings.systemLightSepia)
            .putBoolean("sepiaInvertInDark", settings.sepiaInvertInDark)
            .putLong("customBackgroundColor", settings.customBackgroundColor)
            .putLong("customTextColor", settings.customTextColor)
            .putLong("customInfoColor", settings.customInfoColor)
            .putBoolean("verticalWriting", settings.verticalWriting)
            .putString("selectedFont", settings.selectedFont)
            .putInt("fontSize", settings.fontSize)
            .putBoolean("readerHideFurigana", settings.hideFurigana)
            .putBoolean("readerShowSentenceTranslations", settings.showSentenceTranslations)
            .putBoolean("continuousMode", settings.continuousMode)
            .putBoolean("statisticsEnableSync", settings.statisticsSyncEnabled)
            .putString("statisticsSyncMode", settings.statisticsSyncMode.rawValue)
            .putBoolean("readerShowStatisticsToggle", settings.showStatisticsToggle)
            .putBoolean("readerShowReadingSpeed", settings.showReadingSpeed)
            .putBoolean("readerShowReadingTime", settings.showReadingTime)
            .putInt("chapterSwipeDistance", settings.chapterSwipeDistance)
            .putInt("layoutHorizontalPadding", settings.horizontalPadding)
            .putInt("layoutVerticalPadding", settings.verticalPadding)
            .putBoolean("avoidPageBreak", settings.avoidPageBreak)
            .putBoolean("justifyText", settings.justifyText)
            .putBoolean("blurImages", settings.blurImages)
            .putBoolean("layoutAdvanced", settings.layoutAdvanced)
            .putFloat("lineHeight", settings.lineHeight.toFloat())
            .putFloat("characterSpacing", settings.characterSpacing.toFloat())
            .putFloat("paragraphSpacing", settings.paragraphSpacing.toFloat())
            .putBoolean("readerShowTitle", settings.showTitle)
            .putBoolean("readerShowCharacters", settings.showCharacters)
            .putBoolean("readerShowPercentage", settings.showPercentage)
            .putBoolean("readerAlwaysShowProgress", settings.alwaysShowProgress)
            .putBoolean("readerShowProgressTop", settings.showProgressTop)
            .putBoolean("readerShowBackButton", settings.showReaderBackButton)
            .putInt("popupWidth", settings.popupWidth)
            .putInt("popupHeight", settings.popupHeight)
            .putFloat("popupScale", settings.popupScale.coerceIn(0.8, 1.5).toFloat())
            .putString("dictionaryCard", settings.dictionaryCard.encode())
            .putString("translationCard", settings.translationCard.encode())
            .putBoolean("popupActionBar", settings.popupActionBar)
            .putBoolean("popupFullWidth", settings.popupFullWidth)
            .putBoolean("popupSwipeToDismiss", settings.popupSwipeToDismiss)
            .putInt("popupSwipeThreshold", settings.popupSwipeThreshold)
            .putBoolean("popupReducedMotionScrolling", settings.popupReducedMotionScrolling)
            .putInt("popupReducedMotionScrollPercent", settings.popupReducedMotionScrollPercent)
            .putInt("popupReducedMotionSwipeThreshold", settings.popupReducedMotionSwipeThreshold)
            .putBoolean("volumeKeysTurnPages", settings.volumeKeysTurnPages)
            .putBoolean("volumeKeysSeekSasayaki", settings.volumeKeysSeekSasayaki)
            .putBoolean("reverseVolumeKeyDirection", settings.reverseVolumeKeyDirection)
            .putBoolean("keepScreenOnWhileReading", settings.keepScreenOnWhileReading)
            .putBoolean("mangaSingleTapLookup", settings.mangaSingleTapLookup)
            .putBoolean("mangaUseNotoSansJp", settings.mangaUseNotoSansJp)
            .putBoolean("mangaShowCopyButton", settings.mangaShowCopyButton)
            .putBoolean("mangaEnlargeSmallText", settings.mangaEnlargeSmallText)
            .putInt("mangaSmallTextAmount", settings.mangaSmallTextAmount.coerceIn(0, 100))
            .putInt("mangaSmallTextThreshold", settings.mangaSmallTextThreshold.coerceIn(10, 60))
            .putBoolean("mangaShowFurigana", settings.mangaShowFurigana)
            .apply()
    }
}

private val Context.readerSettingsDataStore by preferencesDataStore(name = ReaderSettingsRepository.DataStoreName)

fun Context.readerSettingsRepository(syncDeviceId: String = ""): ReaderSettingsRepository =
    ReaderSettingsRepository(
        dataStore = readerSettingsDataStore,
        legacySource = ReaderSettingsStore(this),
        syncDeviceId = syncDeviceId,
    )

class ReaderSettingsRepository(
    private val dataStore: DataStore<Preferences>,
    private val legacySource: ReaderSettingsLegacySource? = null,
    private val syncDeviceId: String = "",
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : ReaderSettingsSyncStore {
    /** Invoked after an actual local edit commits; remote merges never enqueue an echo. */
    var onSyncRelevantEdit: (() -> Unit)? = null

    val settings: Flow<ReaderSettings> = dataStore.data
        .onStart { migrateLegacySettingsIfNeeded() }
        .map { preferences -> preferences.toReaderSettings() }

    suspend fun update(transform: (ReaderSettings) -> ReaderSettings) {
        migrateLegacySettingsIfNeeded()
        var syncChanged = false
        dataStore.edit { preferences ->
            val current = preferences.toReaderSettings()
            val before = ReaderSettingsSyncCodec.values(current)
            preferences.writeReaderSettings(transform(current))
            val after = ReaderSettingsSyncCodec.values(preferences.toReaderSettings())
            val changes = after.filter { (name, value) -> value != before[name] }
            if (changes.isNotEmpty()) {
                preferences.correctFutureRecords()
                val records = ReaderSettingsSyncCodec.decode(preferences[KEY_SYNC_JOURNAL]).toMutableMap()
                val editedAt = ReaderSettingsSyncCodec.nextTimestamp(preferences.now(), records)
                val deviceId = requireNotNull(preferences[KEY_SYNC_DEVICE_ID])
                changes.forEach { (name, value) ->
                    val record = ReaderSettingRecord(value, editedAt, deviceId)
                    require(ReaderSettingsSyncCodec.isValidRecord(name, record)) { "Invalid local reader preference" }
                    records[name] = record
                    syncChanged = true
                }
                if (syncChanged) preferences[KEY_SYNC_JOURNAL] = ReaderSettingsSyncCodec.encode(
                    ReaderSettingsSyncCodec.validatedRecords(records),
                )
            }
            preferences[KEY_MIGRATED_FROM_SHARED_PREFERENCES] = true
        }
        if (syncChanged) onSyncRelevantEdit?.invoke()
    }

    private fun Preferences.now(): Long = maxOf(nowMillis(), this[KEY_SYNC_SERVER_TIME] ?: 0L)

    private fun MutablePreferences.correctFutureRecords() {
        val records = ReaderSettingsSyncCodec.decode(this[KEY_SYNC_JOURNAL])
        val corrected = ReaderSettingsSyncCodec.correctFutureRecords(records, this[KEY_SYNC_DEVICE_ID].orEmpty(), now())
        if (corrected != records) this[KEY_SYNC_JOURNAL] = ReaderSettingsSyncCodec.encode(corrected)
    }

    override suspend fun noteServerTime(millis: Long) {
        if ((dataStore.data.first()[KEY_SYNC_SERVER_TIME] ?: 0L) != millis) dataStore.edit { it[KEY_SYNC_SERVER_TIME] = millis }
    }

    override suspend fun snapshot(): ReaderSettingsSyncSnapshot {
        migrateLegacySettingsIfNeeded()
        val preferences = dataStore.edit { it.correctFutureRecords() }
        return ReaderSettingsSyncSnapshot(
            deviceId = requireNotNull(preferences[KEY_SYNC_DEVICE_ID]),
            records = ReaderSettingsSyncCodec.decode(preferences[KEY_SYNC_JOURNAL]),
        )
    }

    override suspend fun merge(remote: Map<String, ReaderSettingRecord>): Boolean = merge(remote) { true }

    override suspend fun merge(
        remote: Map<String, ReaderSettingRecord>,
        stillCurrent: suspend () -> Boolean,
    ): Boolean {
        migrateLegacySettingsIfNeeded()
        val accepted = ReaderSettingsSyncCodec.validateIncomingRecords(remote, dataStore.data.first().now())
            .filterKeys { !it.startsWith("sasayaki.") }
        var changed = false
        dataStore.edit { preferences ->
            // A transaction can wait behind local writes after the HTTP layer checked its
            // account. Check again here; no suspension follows before the values are changed.
            if (!stillCurrent()) return@edit
            val records = ReaderSettingsSyncCodec.decode(preferences[KEY_SYNC_JOURNAL]).toMutableMap()
            require((records.keys + accepted.keys).size <= ReaderSettingsSyncCodec.MAX_RECORDS) {
                "Reader settings sync field limit exceeded"
            }
            var settings = preferences.toReaderSettings()
            for (name in ReaderSettingsSyncCodec.winningFields(accepted, records)) {
                val record = accepted.getValue(name)
                records[name] = record
                settings = ReaderSettingsSyncCodec.apply(settings, name, record.value)
                changed = true
            }
            if (changed) {
                preferences.writeReaderSettings(settings)
                preferences[KEY_SYNC_JOURNAL] = ReaderSettingsSyncCodec.encode(records)
            }
        }
        return changed
    }

    private suspend fun migrateLegacySettingsIfNeeded() {
        dataStore.edit { preferences ->
            if (preferences[KEY_MIGRATED_FROM_SHARED_PREFERENCES] != true) {
                preferences.writeReaderSettings(legacySource?.load() ?: ReaderSettings())
                preferences[KEY_MIGRATED_FROM_SHARED_PREFERENCES] = true
            }
            val suppliedId = syncDeviceId.takeIf(ReaderSettingsSyncCodec::isValidDeviceId)
            if (suppliedId != null) {
                val previousId = preferences[KEY_SYNC_DEVICE_ID]
                // Android can restore the entire DataStore onto a different display.
                if (previousId != null && previousId != suppliedId && ReaderSettingsSyncCodec.isValidDeviceId(previousId)) {
                    preferences.remove(KEY_E_INK_MODE)
                }
                preferences[KEY_SYNC_DEVICE_ID] = suppliedId
            }
            if (!ReaderSettingsSyncCodec.isValidDeviceId(preferences[KEY_SYNC_DEVICE_ID].orEmpty())) {
                preferences[KEY_SYNC_DEVICE_ID] = UUID.randomUUID().toString()
            }
            if (preferences[KEY_SYNC_JOURNAL] == null) {
                val deviceId = requireNotNull(preferences[KEY_SYNC_DEVICE_ID])
                val defaults = ReaderSettingsSyncCodec.values(DEFAULTS)
                // Existing explicit choices enter at a baseline, below any subsequently edited preference.
                // An untouched new installation contributes no defaults that could replace another device.
                val records = ReaderSettingsSyncCodec.values(preferences.toReaderSettings())
                    .filter { (name, value) -> value != defaults[name] }
                    .mapValues { (_, value) -> ReaderSettingRecord(value, 0L, deviceId) }
                    .filter { (name, record) -> ReaderSettingsSyncCodec.isValidRecord(name, record) }
                preferences[KEY_SYNC_JOURNAL] = ReaderSettingsSyncCodec.encode(
                    ReaderSettingsSyncCodec.validatedRecords(records),
                )
            }
            if (preferences[KEY_MANGA_TEXT_ENLARGEMENT_MIGRATED] != true) {
                val records = ReaderSettingsSyncCodec.decode(preferences[KEY_SYNC_JOURNAL]).toMutableMap()
                val name = ReaderSettingsSyncCodec.MANGA_TEXT_ENLARGEMENT_KEY
                val value = ReaderSettingsSyncCodec.values(preferences.toReaderSettings()).getValue(name)
                val old = records["mangaEnlargeSmallText"]
                if (name !in records && (old != null || value != ReaderSettingsSyncCodec.values(DEFAULTS)[name])) {
                    records[name] = ReaderSettingRecord(value, 0L, requireNotNull(preferences[KEY_SYNC_DEVICE_ID]))
                    preferences[KEY_SYNC_JOURNAL] = ReaderSettingsSyncCodec.encode(ReaderSettingsSyncCodec.validatedRecords(records))
                }
                preferences[KEY_MANGA_TEXT_ENLARGEMENT_MIGRATED] = true
            }
        }
    }

    private fun Preferences.toReaderSettings(): ReaderSettings =
        ReaderSettings(
            theme = this[KEY_THEME]
                ?.let { saved -> ReaderTheme.entries.firstOrNull { it.label == saved } }
                ?: ReaderTheme.System,
            eInkMode = this[KEY_E_INK_MODE] ?: false,
            disablePageTurnAnimation = this[KEY_DISABLE_PAGE_TURN_ANIMATION] ?: false,
            uiTheme = ReaderInterfaceTheme.fromStorage(this[KEY_UI_THEME]),
            systemLightSepia = this[KEY_SYSTEM_LIGHT_SEPIA] ?: false,
            sepiaInvertInDark = this[KEY_SEPIA_INVERT_IN_DARK] ?: false,
            customBackgroundColor = this[KEY_CUSTOM_BACKGROUND_COLOR] ?: 0xFFFFFFFF,
            customTextColor = this[KEY_CUSTOM_TEXT_COLOR] ?: 0xFF000000,
            customInfoColor = this[KEY_CUSTOM_INFO_COLOR] ?: 0xFF999999,
            verticalWriting = this[KEY_VERTICAL_WRITING] ?: true,
            selectedFont = ReaderFontManager.normalizeDefaultFont(
                this[KEY_SELECTED_FONT] ?: ReaderFontManager.defaultMinchoFont,
            ),
            fontSize = this[KEY_FONT_SIZE] ?: 22,
            hideFurigana = this[KEY_HIDE_FURIGANA] ?: false,
            showSentenceTranslations = this[KEY_SHOW_SENTENCE_TRANSLATIONS] ?: true,
            continuousMode = this[KEY_CONTINUOUS_MODE] ?: false,
            statisticsSyncEnabled = this[KEY_STATISTICS_SYNC_ENABLED] ?: false,
            statisticsSyncMode = StatisticsSyncMode.fromRawValue(this[KEY_STATISTICS_SYNC_MODE]),
            statisticsStreakMinimumMinutes = (this[KEY_STATISTICS_STREAK_MINIMUM_MINUTES] ?: DEFAULTS.statisticsStreakMinimumMinutes)
                .coerceIn(STATISTICS_STREAK_MINIMUM_MINUTES_RANGE),
            statisticsGoalHistory = this[KEY_STATISTICS_GOAL_HISTORY].orEmpty(),
            statisticsDayResetHour = (this[KEY_STATISTICS_DAY_RESET_HOUR] ?: DEFAULTS.statisticsDayResetHour)
                .coerceIn(STATISTICS_DAY_RESET_HOUR_RANGE),
            statisticsSettingsUpdatedAt = (this[KEY_STATISTICS_SETTINGS_UPDATED_AT] ?: 0L).coerceAtLeast(0L),
            statisticsTimeZone = this[KEY_STATISTICS_TIME_ZONE]?.takeIf { it.isNotBlank() },
            showStatisticsToggle = this[KEY_SHOW_STATISTICS_TOGGLE] ?: false,
            showReadingSpeed = this[KEY_SHOW_READING_SPEED] ?: false,
            showReadingTime = this[KEY_SHOW_READING_TIME] ?: false,
            chapterSwipeDistance = (this[KEY_CHAPTER_SWIPE_DISTANCE] ?: 20).coerceIn(10, 60),
            horizontalPadding = this[KEY_HORIZONTAL_PADDING] ?: 5,
            verticalPadding = this[KEY_VERTICAL_PADDING] ?: 0,
            avoidPageBreak = this[KEY_AVOID_PAGE_BREAK] ?: false,
            justifyText = this[KEY_JUSTIFY_TEXT] ?: false,
            blurImages = this[KEY_BLUR_IMAGES] ?: false,
            layoutAdvanced = this[KEY_LAYOUT_ADVANCED] ?: false,
            lineHeight = (this[KEY_LINE_HEIGHT] ?: 1.65f).toDouble(),
            characterSpacing = (this[KEY_CHARACTER_SPACING] ?: 0f).toDouble(),
            paragraphSpacing = (this[KEY_PARAGRAPH_SPACING] ?: 0f).toDouble(),
            showTitle = this[KEY_SHOW_TITLE] ?: true,
            showCharacters = this[KEY_SHOW_CHARACTERS] ?: true,
            showPercentage = this[KEY_SHOW_PERCENTAGE] ?: true,
            alwaysShowProgress = this[KEY_ALWAYS_SHOW_PROGRESS] ?: true,
            showProgressTop = this[KEY_SHOW_PROGRESS_TOP] ?: true,
            showReaderBackButton = this[KEY_SHOW_READER_BACK_BUTTON] ?: true,
            popupWidth = this[KEY_POPUP_WIDTH] ?: 320,
            popupHeight = this[KEY_POPUP_HEIGHT] ?: 250,
            popupScale = (this[KEY_POPUP_SCALE] ?: 1.0f).toDouble().coerceIn(0.8, 1.5),
            dictionaryCard = PopupCardStyle.decode(this[KEY_DICTIONARY_CARD]),
            translationCard = PopupCardStyle.decode(this[KEY_TRANSLATION_CARD]),
            popupActionBar = this[KEY_POPUP_ACTION_BAR] ?: false,
            popupFullWidth = this[KEY_POPUP_FULL_WIDTH] ?: false,
            popupSwipeToDismiss = this[KEY_POPUP_SWIPE_TO_DISMISS] ?: true,
            popupSwipeThreshold = (this[KEY_POPUP_SWIPE_THRESHOLD] ?: 30).coerceIn(20, 60),
            popupReducedMotionScrolling = this[KEY_POPUP_REDUCED_MOTION_SCROLLING] ?: false,
            popupReducedMotionScrollPercent = (this[KEY_POPUP_REDUCED_MOTION_SCROLL_PERCENT] ?: 100).coerceIn(40, 100),
            popupReducedMotionSwipeThreshold = (this[KEY_POPUP_REDUCED_MOTION_SWIPE_THRESHOLD] ?: 40).coerceIn(0, 100),
            volumeKeysTurnPages = this[KEY_VOLUME_KEYS_TURN_PAGES] ?: false,
            volumeKeysSeekSasayaki = this[KEY_VOLUME_KEYS_SEEK_SASAYAKI] ?: false,
            reverseVolumeKeyDirection = this[KEY_REVERSE_VOLUME_KEY_DIRECTION] ?: false,
            keepScreenOnWhileReading = this[KEY_KEEP_SCREEN_ON_WHILE_READING] ?: false,
            mangaSingleTapLookup = this[KEY_MANGA_SINGLE_TAP_LOOKUP] ?: false,
            mangaUseNotoSansJp = this[KEY_MANGA_USE_NOTO_SANS_JP] ?: false,
            mangaShowCopyButton = this[KEY_MANGA_SHOW_COPY_BUTTON] ?: false,
            mangaEnlargeSmallText = this[KEY_MANGA_ENLARGE_SMALL_TEXT] ?: true,
            mangaSmallTextAmount = (this[KEY_MANGA_SMALL_TEXT_AMOUNT] ?: 50).coerceIn(0, 100),
            mangaSmallTextThreshold = (this[KEY_MANGA_SMALL_TEXT_THRESHOLD] ?: 30).coerceIn(10, 60),
            mangaShowFurigana = this[KEY_MANGA_SHOW_FURIGANA] ?: true,
        )

    private fun MutablePreferences.writeReaderSettings(settings: ReaderSettings) {
        this[KEY_THEME] = settings.theme.label
        this[KEY_E_INK_MODE] = settings.eInkMode
        this[KEY_DISABLE_PAGE_TURN_ANIMATION] = settings.disablePageTurnAnimation
        this[KEY_UI_THEME] = settings.uiTheme.label
        this[KEY_SYSTEM_LIGHT_SEPIA] = settings.systemLightSepia
        this[KEY_SEPIA_INVERT_IN_DARK] = settings.sepiaInvertInDark
        this[KEY_CUSTOM_BACKGROUND_COLOR] = settings.customBackgroundColor
        this[KEY_CUSTOM_TEXT_COLOR] = settings.customTextColor
        this[KEY_CUSTOM_INFO_COLOR] = settings.customInfoColor
        this[KEY_VERTICAL_WRITING] = settings.verticalWriting
        this[KEY_SELECTED_FONT] = settings.selectedFont
        this[KEY_FONT_SIZE] = settings.fontSize
        this[KEY_HIDE_FURIGANA] = settings.hideFurigana
        this[KEY_SHOW_SENTENCE_TRANSLATIONS] = settings.showSentenceTranslations
        this[KEY_CONTINUOUS_MODE] = settings.continuousMode
        this[KEY_STATISTICS_SYNC_ENABLED] = settings.statisticsSyncEnabled
        this[KEY_STATISTICS_SYNC_MODE] = settings.statisticsSyncMode.rawValue
        this[KEY_STATISTICS_GOAL_HISTORY] = settings.statisticsGoalHistory
        this[KEY_STATISTICS_STREAK_MINIMUM_MINUTES] = settings.statisticsStreakMinimumMinutes
        this[KEY_STATISTICS_DAY_RESET_HOUR] = settings.statisticsDayResetHour.coerceIn(STATISTICS_DAY_RESET_HOUR_RANGE)
        this[KEY_STATISTICS_SETTINGS_UPDATED_AT] = settings.statisticsSettingsUpdatedAt.coerceAtLeast(0L)
        settings.statisticsTimeZone?.let { this[KEY_STATISTICS_TIME_ZONE] = it } ?: remove(KEY_STATISTICS_TIME_ZONE)
        this[KEY_SHOW_STATISTICS_TOGGLE] = settings.showStatisticsToggle
        this[KEY_SHOW_READING_SPEED] = settings.showReadingSpeed
        this[KEY_SHOW_READING_TIME] = settings.showReadingTime
        this[KEY_CHAPTER_SWIPE_DISTANCE] = settings.chapterSwipeDistance
        this[KEY_HORIZONTAL_PADDING] = settings.horizontalPadding
        this[KEY_VERTICAL_PADDING] = settings.verticalPadding
        this[KEY_AVOID_PAGE_BREAK] = settings.avoidPageBreak
        this[KEY_JUSTIFY_TEXT] = settings.justifyText
        this[KEY_BLUR_IMAGES] = settings.blurImages
        this[KEY_LAYOUT_ADVANCED] = settings.layoutAdvanced
        this[KEY_LINE_HEIGHT] = settings.lineHeight.toFloat()
        this[KEY_CHARACTER_SPACING] = settings.characterSpacing.toFloat()
        this[KEY_PARAGRAPH_SPACING] = settings.paragraphSpacing.toFloat()
        this[KEY_SHOW_TITLE] = settings.showTitle
        this[KEY_SHOW_CHARACTERS] = settings.showCharacters
        this[KEY_SHOW_PERCENTAGE] = settings.showPercentage
        this[KEY_ALWAYS_SHOW_PROGRESS] = settings.alwaysShowProgress
        this[KEY_SHOW_PROGRESS_TOP] = settings.showProgressTop
        this[KEY_SHOW_READER_BACK_BUTTON] = settings.showReaderBackButton
        this[KEY_POPUP_WIDTH] = settings.popupWidth
        this[KEY_POPUP_HEIGHT] = settings.popupHeight
        this[KEY_POPUP_SCALE] = settings.popupScale.coerceIn(0.8, 1.5).toFloat()
        this[KEY_DICTIONARY_CARD] = settings.dictionaryCard.encode()
        this[KEY_TRANSLATION_CARD] = settings.translationCard.encode()
        this[KEY_POPUP_ACTION_BAR] = settings.popupActionBar
        this[KEY_POPUP_FULL_WIDTH] = settings.popupFullWidth
        this[KEY_POPUP_SWIPE_TO_DISMISS] = settings.popupSwipeToDismiss
        this[KEY_POPUP_SWIPE_THRESHOLD] = settings.popupSwipeThreshold
        this[KEY_POPUP_REDUCED_MOTION_SCROLLING] = settings.popupReducedMotionScrolling
        this[KEY_POPUP_REDUCED_MOTION_SCROLL_PERCENT] = settings.popupReducedMotionScrollPercent
        this[KEY_POPUP_REDUCED_MOTION_SWIPE_THRESHOLD] = settings.popupReducedMotionSwipeThreshold
        this[KEY_VOLUME_KEYS_TURN_PAGES] = settings.volumeKeysTurnPages
        this[KEY_VOLUME_KEYS_SEEK_SASAYAKI] = settings.volumeKeysSeekSasayaki
        this[KEY_REVERSE_VOLUME_KEY_DIRECTION] = settings.reverseVolumeKeyDirection
        this[KEY_KEEP_SCREEN_ON_WHILE_READING] = settings.keepScreenOnWhileReading
        this[KEY_MANGA_SINGLE_TAP_LOOKUP] = settings.mangaSingleTapLookup
        this[KEY_MANGA_USE_NOTO_SANS_JP] = settings.mangaUseNotoSansJp
        this[KEY_MANGA_SHOW_COPY_BUTTON] = settings.mangaShowCopyButton
        this[KEY_MANGA_ENLARGE_SMALL_TEXT] = settings.mangaEnlargeSmallText
        this[KEY_MANGA_SMALL_TEXT_AMOUNT] = settings.mangaSmallTextAmount.coerceIn(0, 100)
        this[KEY_MANGA_SMALL_TEXT_THRESHOLD] = settings.mangaSmallTextThreshold.coerceIn(10, 60)
        this[KEY_MANGA_SHOW_FURIGANA] = settings.mangaShowFurigana
    }

    companion object {
        const val DataStoreName = "reader-settings"
        private val DEFAULTS = ReaderSettings()
        private val KEY_SYNC_DEVICE_ID = stringPreferencesKey("readerSettingsSyncDeviceIdV1")
        private val KEY_SYNC_JOURNAL = stringPreferencesKey("readerSettingsSyncJournalV1")
        private val KEY_SYNC_SERVER_TIME = longPreferencesKey("readerSettingsSyncServerTime")

        private val KEY_MIGRATED_FROM_SHARED_PREFERENCES =
            booleanPreferencesKey("readerSettingsMigratedFromSharedPreferences")
        private val KEY_THEME = stringPreferencesKey("theme")
        private val KEY_E_INK_MODE = booleanPreferencesKey("eInkMode")
        private val KEY_DISABLE_PAGE_TURN_ANIMATION =
            booleanPreferencesKey("disablePageTurnAnimation")
        private val KEY_UI_THEME = stringPreferencesKey("uiTheme")
        private val KEY_SYSTEM_LIGHT_SEPIA = booleanPreferencesKey("systemLightSepia")
        private val KEY_SEPIA_INVERT_IN_DARK = booleanPreferencesKey("sepiaInvertInDark")
        private val KEY_CUSTOM_BACKGROUND_COLOR = longPreferencesKey("customBackgroundColor")
        private val KEY_CUSTOM_TEXT_COLOR = longPreferencesKey("customTextColor")
        private val KEY_CUSTOM_INFO_COLOR = longPreferencesKey("customInfoColor")
        private val KEY_VERTICAL_WRITING = booleanPreferencesKey("verticalWriting")
        private val KEY_SELECTED_FONT = stringPreferencesKey("selectedFont")
        private val KEY_FONT_SIZE = intPreferencesKey("fontSize")
        private val KEY_HIDE_FURIGANA = booleanPreferencesKey("readerHideFurigana")
        private val KEY_SHOW_SENTENCE_TRANSLATIONS = booleanPreferencesKey("readerShowSentenceTranslations")
        private val KEY_CONTINUOUS_MODE = booleanPreferencesKey("continuousMode")
        private val KEY_STATISTICS_SYNC_ENABLED = booleanPreferencesKey("statisticsEnableSync")
        private val KEY_STATISTICS_SYNC_MODE = stringPreferencesKey("statisticsSyncMode")
        private val KEY_STATISTICS_GOAL_HISTORY = stringPreferencesKey("statisticsGoalHistory")
        private val KEY_STATISTICS_STREAK_MINIMUM_MINUTES = intPreferencesKey("statisticsStreakMinimumMinutes")
        private val KEY_STATISTICS_DAY_RESET_HOUR = intPreferencesKey("statisticsDayResetHour")
        private val KEY_STATISTICS_SETTINGS_UPDATED_AT = longPreferencesKey("statisticsSettingsUpdatedAt")
        private val KEY_STATISTICS_TIME_ZONE = stringPreferencesKey("statisticsTimeZone")
        private val KEY_SHOW_STATISTICS_TOGGLE = booleanPreferencesKey("readerShowStatisticsToggle")
        private val KEY_SHOW_READING_SPEED = booleanPreferencesKey("readerShowReadingSpeed")
        private val KEY_SHOW_READING_TIME = booleanPreferencesKey("readerShowReadingTime")
        private val KEY_CHAPTER_SWIPE_DISTANCE = intPreferencesKey("chapterSwipeDistance")
        private val KEY_HORIZONTAL_PADDING = intPreferencesKey("layoutHorizontalPadding")
        private val KEY_VERTICAL_PADDING = intPreferencesKey("layoutVerticalPadding")
        private val KEY_AVOID_PAGE_BREAK = booleanPreferencesKey("avoidPageBreak")
        private val KEY_JUSTIFY_TEXT = booleanPreferencesKey("justifyText")
        private val KEY_BLUR_IMAGES = booleanPreferencesKey("blurImages")
        private val KEY_LAYOUT_ADVANCED = booleanPreferencesKey("layoutAdvanced")
        private val KEY_LINE_HEIGHT = floatPreferencesKey("lineHeight")
        private val KEY_CHARACTER_SPACING = floatPreferencesKey("characterSpacing")
        private val KEY_PARAGRAPH_SPACING = floatPreferencesKey("paragraphSpacing")
        private val KEY_SHOW_TITLE = booleanPreferencesKey("readerShowTitle")
        private val KEY_SHOW_CHARACTERS = booleanPreferencesKey("readerShowCharacters")
        private val KEY_SHOW_PERCENTAGE = booleanPreferencesKey("readerShowPercentage")
        private val KEY_ALWAYS_SHOW_PROGRESS = booleanPreferencesKey("readerAlwaysShowProgress")
        private val KEY_SHOW_PROGRESS_TOP = booleanPreferencesKey("readerShowProgressTop")
        private val KEY_SHOW_READER_BACK_BUTTON = booleanPreferencesKey("readerShowBackButton")
        private val KEY_POPUP_WIDTH = intPreferencesKey("popupWidth")
        private val KEY_POPUP_HEIGHT = intPreferencesKey("popupHeight")
        private val KEY_POPUP_SCALE = floatPreferencesKey("popupScale")
        private val KEY_DICTIONARY_CARD = stringPreferencesKey("dictionaryCard")
        private val KEY_TRANSLATION_CARD = stringPreferencesKey("translationCard")
        private val KEY_POPUP_ACTION_BAR = booleanPreferencesKey("popupActionBar")
        private val KEY_POPUP_FULL_WIDTH = booleanPreferencesKey("popupFullWidth")
        private val KEY_POPUP_SWIPE_TO_DISMISS = booleanPreferencesKey("popupSwipeToDismiss")
        private val KEY_POPUP_SWIPE_THRESHOLD = intPreferencesKey("popupSwipeThreshold")
        private val KEY_POPUP_REDUCED_MOTION_SCROLLING = booleanPreferencesKey("popupReducedMotionScrolling")
        private val KEY_POPUP_REDUCED_MOTION_SCROLL_PERCENT = intPreferencesKey("popupReducedMotionScrollPercent")
        private val KEY_POPUP_REDUCED_MOTION_SWIPE_THRESHOLD = intPreferencesKey("popupReducedMotionSwipeThreshold")
        private val KEY_VOLUME_KEYS_TURN_PAGES = booleanPreferencesKey("volumeKeysTurnPages")
        private val KEY_VOLUME_KEYS_SEEK_SASAYAKI = booleanPreferencesKey("volumeKeysSeekSasayaki")
        private val KEY_REVERSE_VOLUME_KEY_DIRECTION = booleanPreferencesKey("reverseVolumeKeyDirection")
        private val KEY_KEEP_SCREEN_ON_WHILE_READING = booleanPreferencesKey("keepScreenOnWhileReading")
        private val KEY_MANGA_SINGLE_TAP_LOOKUP = booleanPreferencesKey("mangaSingleTapLookup")
        private val KEY_MANGA_USE_NOTO_SANS_JP = booleanPreferencesKey("mangaUseNotoSansJp")
        private val KEY_MANGA_SHOW_COPY_BUTTON = booleanPreferencesKey("mangaShowCopyButton")
        private val KEY_MANGA_ENLARGE_SMALL_TEXT = booleanPreferencesKey("mangaEnlargeSmallText")
        private val KEY_MANGA_SMALL_TEXT_AMOUNT = intPreferencesKey("mangaSmallTextAmount")
        private val KEY_MANGA_SMALL_TEXT_THRESHOLD = intPreferencesKey("mangaSmallTextThreshold")
        private val KEY_MANGA_TEXT_ENLARGEMENT_MIGRATED = booleanPreferencesKey("mangaTextEnlargementMigrated")
        private val KEY_MANGA_SHOW_FURIGANA = booleanPreferencesKey("mangaShowFurigana")
    }
}

internal fun Double.cssNumber(): String =
    String.format(Locale.US, "%.1f", this)

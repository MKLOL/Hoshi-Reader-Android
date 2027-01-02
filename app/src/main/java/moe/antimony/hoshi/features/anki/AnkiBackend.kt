package moe.antimony.hoshi.features.anki

import androidx.annotation.StringRes
import moe.antimony.hoshi.R

internal class DuplicateAnkiNote : Exception()

interface AnkiBackend {
    fun isAvailable(): Boolean
    fun fetchDecks(): List<AnkiDeck>
    fun fetchNoteTypes(): List<AnkiNoteType>
    fun isDuplicate(
        deck: AnkiDeck,
        noteType: AnkiNoteType,
        key: String,
        duplicateScope: AnkiDuplicateScope,
        checkDuplicatesAcrossAllModels: Boolean,
    ): Boolean
    fun addNote(
        deck: AnkiDeck,
        noteType: AnkiNoteType,
        fieldsByName: Map<String, String>,
        tags: Set<String>,
        allowDupes: Boolean,
        duplicateScope: AnkiDuplicateScope,
        checkDuplicatesAcrossAllModels: Boolean,
        // Mark an ambiguous result only once a write could have reached the provider.
        beforeWrite: (() -> Unit)? = null,
    ): Boolean
    fun addMediaFromUri(uriString: String, preferredName: String, mimeType: String): String?
    fun addMediaFromBytes(bytes: ByteArray, preferredName: String, mimeType: String): String? = null
    fun sync(): Boolean = false
}

enum class AnkiFetchFailure(
    @param:StringRes val userMessageRes: Int,
    val userMessage: String,
) {
    ApiUnavailable(
        R.string.anki_fetch_api_unavailable,
        "AnkiDroid is unavailable. Install AnkiDroid, then try again.",
    ),
    PermissionDenied(
        R.string.anki_fetch_permission_denied,
        "AnkiDroid database access was denied. Grant the permission to fetch decks and note types.",
    ),
    DeckListUnavailable(
        R.string.anki_fetch_deck_list_unavailable,
        "Unable to read AnkiDroid decks. Open AnkiDroid and try again.",
    ),
    ModelListUnavailable(
        R.string.anki_fetch_model_list_unavailable,
        "Unable to read AnkiDroid note types. Open AnkiDroid and try again.",
    ),
    ModelFieldsUnavailable(
        R.string.anki_fetch_model_fields_unavailable,
        "Unable to read fields for one or more AnkiDroid note types.",
    ),
    ProviderFailure(
        R.string.anki_fetch_provider_failure,
        "AnkiDroid did not respond while fetching decks and note types. Open AnkiDroid and try again.",
    ),
}

class AnkiFetchException(
    val failure: AnkiFetchFailure,
    override val message: String = failure.userMessage,
    override val cause: Throwable? = null,
) : RuntimeException(message, cause)

interface AnkiContentApi {
    fun deckList(): Map<Long, String>
    fun modelList(): Map<Long, String>
    fun fieldList(modelId: Long): List<String>
    fun findDuplicateNotes(
        deck: AnkiDeck,
        modelId: Long,
        key: String,
        duplicateScope: AnkiDuplicateScope,
        checkAllModels: Boolean,
    ): Boolean
    fun addNote(modelId: Long, deckId: Long, fields: Array<String>, tags: Set<String>): Long?
    fun addMediaFromUri(uriString: String, preferredName: String, mimeType: String): String? = null
    fun sync(): Boolean = false
    fun isAvailable(): Boolean = true
}

class AnkiDroidBackendAdapter(
    private val api: AnkiContentApi,
) : AnkiBackend {
    override fun isAvailable(): Boolean = api.isAvailable()

    private fun Collection<String>.hasInvalidNames(): Boolean = any { it.isBlank() } || distinct().size != size

    override fun fetchDecks(): List<AnkiDeck> {
        val decks = api.deckList()
        if (decks.values.hasInvalidNames()) throw AnkiFetchException(AnkiFetchFailure.DeckListUnavailable)
        return decks.map { (id, name) -> AnkiDeck(id, name) }
    }

    override fun fetchNoteTypes(): List<AnkiNoteType> {
        val unreadableModels = mutableListOf<String>()
        val models = api.modelList()
        if (models.values.hasInvalidNames()) throw AnkiFetchException(AnkiFetchFailure.ModelListUnavailable)
        val noteTypes = models.mapNotNull { (id, name) ->
            val fields = runCatching { api.fieldList(id) }
                .getOrElse { error ->
                    if (error is AnkiFetchException && error.failure == AnkiFetchFailure.ModelFieldsUnavailable) {
                        unreadableModels += name
                        return@mapNotNull null
                    }
                    throw error
                }
            if (fields.isEmpty() || fields.hasInvalidNames()) {
                unreadableModels += name
                null
            } else {
                AnkiNoteType(id = id, name = name, fields = fields)
            }
        }
        if (unreadableModels.isNotEmpty()) {
            val message = if (unreadableModels.size == 1) {
                "Unable to read fields for AnkiDroid note type: ${unreadableModels.single()}."
            } else {
                "Unable to read fields for AnkiDroid note types: ${unreadableModels.joinToString()}."
            }
            throw AnkiFetchException(AnkiFetchFailure.ModelFieldsUnavailable, message)
        }
        return noteTypes
    }

    override fun isDuplicate(
        deck: AnkiDeck,
        noteType: AnkiNoteType,
        key: String,
        duplicateScope: AnkiDuplicateScope,
        checkDuplicatesAcrossAllModels: Boolean,
    ): Boolean {
        // The popup only knows the expression mapped to the cached first field.
        // If that field moved, wait for Add to check the actual rendered value.
        if (key.isBlank() || currentFields(noteType).firstOrNull() != noteType.fields.firstOrNull()) return false
        return api.findDuplicateNotes(
            deck = deck,
            modelId = noteType.id,
            key = key,
            duplicateScope = duplicateScope,
            checkAllModels = checkDuplicatesAcrossAllModels,
        )
    }

    override fun addNote(
        deck: AnkiDeck,
        noteType: AnkiNoteType,
        fieldsByName: Map<String, String>,
        tags: Set<String>,
        allowDupes: Boolean,
        duplicateScope: AnkiDuplicateScope,
        checkDuplicatesAcrossAllModels: Boolean,
        beforeWrite: (() -> Unit)?,
    ): Boolean {
        val order = currentFieldOrder(noteType, fieldsByName.keys) ?: return false
        val duplicateKey = order.firstOrNull()?.let(fieldsByName::get).orEmpty()
        // The repository validated the cached order. A reordered or newly
        // added first field must also be populated, even if duplicates are allowed.
        if (duplicateKey.isBlank()) return false
        if (
            !allowDupes &&
            api.findDuplicateNotes(
                deck = deck,
                modelId = noteType.id,
                key = duplicateKey,
                duplicateScope = duplicateScope,
                checkAllModels = checkDuplicatesAcrossAllModels,
            )
        ) {
            if (beforeWrite != null) throw DuplicateAnkiNote()
            return false
        }
        val fields = order.map { fieldsByName[it].orEmpty() }.toTypedArray()
        beforeWrite?.invoke()
        return api.addNote(
            modelId = noteType.id,
            deckId = deck.id,
            fields = fields,
            tags = tags,
        ) != null
    }

    private fun currentFields(noteType: AnkiNoteType): List<String> =
        runCatching { api.fieldList(noteType.id) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: noteType.fields

    /** AnkiDroid takes positional values. Keep exact name matches, even across moves.
     * Only a single unmatched pair can safely be treated as a rename. */
    private fun currentFieldOrder(noteType: AnkiNoteType, used: Set<String>): List<String>? {
        val current = currentFields(noteType)
        if (current.hasInvalidNames()) return null
        if (current.containsAll(used)) return current
        val oldName = (noteType.fields - current.toSet()).singleOrNull() ?: return null
        val newName = (current - noteType.fields.toSet()).singleOrNull() ?: return null
        if (oldName !in used) return null
        return current.map { if (it == newName) oldName else it }
    }

    override fun addMediaFromUri(uriString: String, preferredName: String, mimeType: String): String? =
        api.addMediaFromUri(uriString, preferredName, mimeType)

    override fun sync(): Boolean = api.sync()
}

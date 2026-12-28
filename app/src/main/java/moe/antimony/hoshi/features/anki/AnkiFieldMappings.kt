package moe.antimony.hoshi.features.anki

import moe.sui.anki.AnkiFieldMapper

internal fun AnkiNoteType.isLapis(): Boolean = AnkiFieldMapper.isLapis(name, fields)

internal fun AnkiNoteType.defaultMappings(): Map<String, String> =
    AnkiFieldMapper.defaultMappings(name, fields)

internal fun AnkiNoteType.fillEmptyMappings(current: Map<String, String>): Map<String, String> =
    current + defaultMappings().filterKeys { current[it].isNullOrBlank() }

internal fun AnkiSettings.missingFirstField(type: AnkiNoteType): Boolean =
    type.fields.firstOrNull()?.let { fieldMappings[it].isNullOrBlank() } ?: true

// Keep saved word-only cards usable. Show a hint even if the first field is still a suggestion.
internal fun AnkiSettings.shouldSuggestAnswer(type: AnkiNoteType): Boolean {
    if (needsNoteTypeConfirmation || type.fields.size < 2) return false
    val first = type.fields.first()
    return (fieldMappings[first] ?: type.defaultMappings()[first]) == "{expression}" &&
        type.fields.drop(1).none { AnkiFieldMapper.isAnswerTemplate(fieldMappings[it]) }
}

internal fun AnkiSettings.selectDeck(deck: AnkiDeck?): AnkiSettings {
    val updated = copy(
        selectedDeckId = deck?.id,
        selectedDeckName = deck?.name,
        needsDeckSelection = deck == null,
        availableDecks = if (deck == null) availableDecks else (availableDecks + deck).distinctBy(AnkiDeck::id),
    )
    if (availableNoteTypes.isEmpty()) return updated

    // A missing model is not consent to start adding cards to its replacement.
    // Keep the fallback visible for editing, but don't activate it on a later refresh.
    if (needsNoteTypeConfirmation || (hasNoteType && findSelectedNoteType(availableNoteTypes) == null)) {
        val fallback = selectNoteTypeAfterFetch(availableNoteTypes, this)
        return updated.copy(
            selectedNoteTypeId = fallback.id,
            selectedNoteTypeName = fallback.name,
            fieldMappings = emptyMap(),
            unavailableFieldMappings = emptyMap(),
            inactiveNoteMappings = savedMappings(),
            automaticNoteType = false,
            needsNoteTypeConfirmation = true,
        )
    }

    // Older installs never stored whether the note type was picked manually. Treat it
    // as an explicit choice, even if its fields happen to match today's defaults.
    val automatic = automaticNoteType || (!hasNoteType && fieldMappings.isEmpty())
    val preferred = if (automatic && deck != null) {
        AnkiFieldMapper.preferredModel(deck.name, availableNoteTypes.map { it.name })
    } else {
        null
    }
    val type = availableNoteTypes.firstOrNull { it.name == preferred }
        ?: selectNoteTypeAfterFetch(availableNoteTypes, this)
    return updated.selectNoteType(type, automatic)
}

private val AnkiSettings.hasNoteType: Boolean
    get() = selectedNoteTypeId != null || selectedNoteTypeName != null

// Even an empty mapping is a saved choice. Never archive an unconfirmed placeholder.
private fun AnkiSettings.savedMappings(): List<AnkiNoteMappings> =
    if (hasNoteType && !needsNoteTypeConfirmation) {
        inactiveNoteMappings + AnkiNoteMappings(selectedNoteTypeId, selectedNoteTypeName, unavailableFieldMappings + fieldMappings)
    } else {
        inactiveNoteMappings
    }

internal fun AnkiSettings.selectNoteType(
    noteType: AnkiNoteType,
    automatic: Boolean = false,
    suggest: Boolean = true,
): AnkiSettings {
    val types = (availableNoteTypes + noteType).distinctBy(AnkiNoteType::id)
    // Use names only for stale IDs, e.g. after changing providers.
    val saved = savedMappings()
    val previous = saved.lastOrNull { it.id == noteType.id }
        ?: saved.lastOrNull { entry -> entry.name == noteType.name && types.none { it.id == entry.id } }
    val mappings = previous?.fields
        ?: fieldMappings.takeIf { !hasNoteType && it.isNotEmpty() }
        ?: if (suggest) AnkiFieldMapper.automaticMappings(noteType.name, noteType.fields) else emptyMap()
    return copy(
        selectedNoteTypeId = noteType.id,
        selectedNoteTypeName = noteType.name,
        availableNoteTypes = types,
        fieldMappings = mappings.filterKeys { it in noteType.fields },
        unavailableFieldMappings = mappings.filterKeys { it !in noteType.fields },
        inactiveNoteMappings = if (previous == null) saved else saved - previous,
        automaticNoteType = automatic,
        needsNoteTypeConfirmation = false,
    )
}

internal fun AnkiSettings.fillEmptyFields(): AnkiSettings {
    val type = findSelectedNoteType(availableNoteTypes) ?: return this
    val selected = selectNoteType(type, suggest = false)
    return selected.copy(fieldMappings = type.fillEmptyMappings(selected.fieldMappings))
}

internal fun AnkiSettings.editField(field: String, value: String): AnkiSettings {
    val selected = if (needsNoteTypeConfirmation) {
        val type = findSelectedNoteType(availableNoteTypes) ?: return this
        selectNoteType(type, suggest = false)
    } else {
        this
    }
    return selected.copy(
        fieldMappings = if (value.isBlank()) selected.fieldMappings - field else selected.fieldMappings + (field to value),
        automaticNoteType = false,
    )
}

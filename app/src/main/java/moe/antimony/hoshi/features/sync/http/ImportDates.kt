package moe.antimony.hoshi.features.sync.http

import java.time.Duration
import java.time.Instant

/**
 * Decides whether a book came back after it was deleted. An import date later than now was made by
 * a clock that ran ahead. It does not tell which of the two came first, so it undoes no deletion.
 *
 * On a device whose own clock is behind, true dates look like that too. [serverDates] show it, and
 * then every date counts: a deleted book that stays is the smaller mistake.
 */
internal class ImportDates(now: Instant, serverDates: Iterable<String?>) {
    private val latest: Instant = now.plus(Duration.ofMinutes(5)).let { limit ->
        if (serverDates.any { date -> parse(date)?.isAfter(limit) == true }) Instant.MAX else limit
    }

    fun importedSince(importedAt: String?, deletedAt: String?): Boolean =
        localImportedAtOverridesRemoteDeletion(importedAt, deletedAt) && parse(importedAt)?.isAfter(latest) == false

    /** Whether [importedAt] is of a newer import than the copy [deletion] is about. */
    fun importedSince(importedAt: String?, deletion: HttpSyncDeletedBookRecord): Boolean =
        importedSince(importedAt, deletion.deletedAt) &&
            (deletion.importedAt == null || compareRfc3339(importedAt, deletion.importedAt) > 0)

    private fun parse(date: String?): Instant? = date?.let { runCatching { Instant.parse(it) }.getOrNull() }
}

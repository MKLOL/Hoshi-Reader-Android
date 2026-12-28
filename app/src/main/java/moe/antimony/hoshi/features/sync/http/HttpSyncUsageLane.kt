package moe.antimony.hoshi.features.sync.http

import java.time.LocalDate
import java.time.YearMonth
import moe.antimony.hoshi.features.usage.UsageLog
import moe.antimony.hoshi.features.usage.usageInstantZone
import moe.antimony.hoshi.storage.writeSidecarAtomically
import moe.sui.booksync.UsageExchange

internal const val USAGE_PREFIX = moe.sui.booksync.USAGE_PREFIX
internal fun usageDayKey(deviceId: String, date: LocalDate) = moe.sui.booksync.usageDayKey(deviceId, date)
internal fun usageMonthKey(deviceId: String, month: YearMonth) = moe.sui.booksync.usageMonthKey(deviceId, month)

/** Bind the local usage log to the shared daily/monthly transfer protocol. */
class HttpSyncUsageLane(
    log: UsageLog,
    now: () -> Long = System::currentTimeMillis,
    today: () -> LocalDate = { LocalDate.now() },
) : UsageExchange(
    ownDays = log::ownDays,
    snapshotDays = log::snapshotDays,
    mergeOwnDay = { date, text -> log.mergeOwnDay(date, text) },
    storeDeviceDay = { id, date, text -> log.storeDeviceDay(id, date, text) },
    clearDeviceDays = { log.clearDeviceDays() },
    usageInstantZone = ::usageInstantZone,
    readIndex = { log.syncIndexFile.readText() },
    hasIndex = { log.syncIndexFile.isFile },
    saveIndexText = { text ->
        log.syncIndexFile.parentFile?.mkdirs()
        writeSidecarAtomically(log.syncIndexFile, text)
    },
    now = now,
    today = today,
    readDeviceDay = { id, date -> log.readDeviceDay(id, date) },
) {
    companion object {
        const val PUSH_INTERVAL_MS = UsageExchange.PUSH_INTERVAL_MS
        internal fun gzip(bytes: ByteArray) = UsageExchange.gzip(bytes)
        internal fun gunzip(bytes: ByteArray) = UsageExchange.gunzip(bytes)
    }
}

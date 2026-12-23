package app.kiri.email.ui

import android.content.Context
import android.text.format.DateFormat as AndroidDateFormat
import app.kiri.email.R
import app.kiri.email.data.AccountSettings
import java.text.DateFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

private val listFormatters = ConcurrentHashMap<String, DateTimeFormatter>()

private fun listFormatter(pattern: String, locale: Locale): DateTimeFormatter =
    listFormatters.computeIfAbsent("$pattern|${locale.toLanguageTag()}") { DateTimeFormatter.ofPattern(pattern, locale) }

/**
 * The time today, "Yesterday", the day this year, or the day and year. The clock follows the
 * phone's 12-hour or 24-hour setting, and the order of day and month follows its language.
 */
fun listTime(millis: Long, context: Context, now: Long = System.currentTimeMillis()): String {
    if (millis <= 0) return ""
    val zone = ZoneId.systemDefault()
    val at = Instant.ofEpochMilli(millis).atZone(zone)
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val locale = Locale.getDefault()
    return when (at.toLocalDate()) {
        today -> AndroidDateFormat.getTimeFormat(context).format(Date(millis))
        today.minusDays(1) -> context.getString(R.string.section_yesterday)
        else -> {
            val skeleton = if (at.year == today.year) "MMMd" else "yMMMd"
            listFormatter(AndroidDateFormat.getBestDateTimePattern(locale, skeleton), locale).format(at)
        }
    }
}

/** Full local date and time for the message screen and quoted replies. */
fun fullTime(millis: Long): String {
    if (millis <= 0) return ""
    return DateFormat.getDateTimeInstance(DateFormat.LONG, DateFormat.SHORT, Locale.getDefault()).format(Date(millis))
}

/** The Settings "Last sync" line: never, syncing, relative time, or the last error. */
fun syncStatusText(settings: AccountSettings, syncing: Boolean, context: Context, now: Long = System.currentTimeMillis()): String {
    if (syncing) return context.getString(R.string.sync_working)
    val error = settings.lastSyncError
    if (!error.isNullOrBlank()) return context.getString(R.string.sync_failed_short, error)
    val at = settings.lastSuccessAt
    if (at <= 0L) return context.getString(R.string.sync_never)
    val elapsed = (now - at).coerceAtLeast(0L)
    val minutes = elapsed / 60_000L
    return when {
        minutes < 1 -> context.getString(R.string.sync_just_now)
        minutes < 60 -> context.getString(R.string.sync_minutes_ago, minutes.toInt())
        minutes < 24 * 60 -> context.getString(R.string.sync_hours_ago, (minutes / 60).toInt())
        else -> context.getString(R.string.sync_days_ago, (minutes / (24 * 60)).toInt())
    }
}

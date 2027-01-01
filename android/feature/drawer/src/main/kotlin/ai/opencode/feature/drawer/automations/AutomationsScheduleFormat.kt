package ai.opencode.feature.drawer.automations

import ai.opencode.server.model.AutomationOutcome
import ai.opencode.server.model.AutomationStatus
import ai.opencode.server.model.AutomationTrigger
import ai.opencode.server.model.OpenCodeAutomation
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.Year
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

enum class AutomationDisplayStatus { Running, Active, Live, Paused, Failed, Expired, Done }

enum class IntervalUnit(val singular: String, val plural: String, val seconds: Long) {
    Second("second", "seconds", 1),
    Minute("minute", "minutes", 60),
    Hour("hour", "hours", 3_600),
    Day("day", "days", 86_400),
    ;

    fun text(amount: Int): String = if (amount == 1) "1 $singular" else "$amount $plural"
}

data class SchedulePreset(val id: String, val label: String, val trigger: AutomationTrigger)

enum class SchedulePresetGroup(val presets: List<SchedulePreset>) {
    Once(
        listOf(
            SchedulePreset("once_15m", "In 15 minutes", AutomationTrigger.At("in 15 minutes")),
            SchedulePreset("once_1h", "In 1 hour", AutomationTrigger.At("in 1 hour")),
            SchedulePreset("once_3h", "In 3 hours", AutomationTrigger.At("in 3 hours")),
        ),
    ),
    Interval(
        listOf(
            SchedulePreset("interval_15m", "Every 15 minutes", AutomationTrigger.Every("15 minutes")),
            SchedulePreset("interval_1h", "Every hour", AutomationTrigger.Every("1 hour")),
            SchedulePreset("interval_6h", "Every 6 hours", AutomationTrigger.Every("6 hours")),
            SchedulePreset("interval_1d", "Every day", AutomationTrigger.Every("1 day")),
        ),
    ),
    Cron(
        listOf(
            SchedulePreset("cron_daily_9am", "Every day at 9:00 AM", AutomationTrigger.Cron("0 9 * * *")),
            SchedulePreset("cron_weekdays_9am", "Weekdays at 9:00 AM", AutomationTrigger.Cron("0 9 * * 1-5")),
            SchedulePreset("cron_mondays_9am", "Mondays at 9:00 AM", AutomationTrigger.Cron("0 9 * * 1")),
        ),
    ),
    ;

    companion object {
        val all: List<SchedulePreset> get() = SchedulePresetGroup.entries.flatMap { it.presets }
    }
}

val schedulePresets: List<SchedulePreset> get() = SchedulePresetGroup.all

object AutomationsScheduleFormat {
    private const val FALLBACK_REFERENCE_MS = 1_767_225_600_000L
    private const val MIN_CODE_INTERVAL_SECONDS = 15L
    private const val MIN_OTHER_INTERVAL_SECONDS = 60L

    private val UTC_ZONE_NAMES = setOf(
        "UTC", "ETC/UTC", "ETC/UCT", "UCT", "GMT", "ETC/GMT",
        "ETC/GMT+0", "ETC/GMT-0", "ETC/GMT0", "GMT0", "GMT+0", "GMT-0",
        "UTC+0", "UTC-0", "Z",
    )

    private val WEEKDAY_ATOMS = listOf("SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT")
    private val MONTH_ATOMS = listOf("JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC")
    private val WEEKDAY_SHORT = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
    private val WEEKDAY_LONG_PLURAL = listOf(
        "Sundays", "Mondays", "Tuesdays", "Wednesdays", "Thursdays", "Fridays", "Saturdays",
    )

    private enum class CronZoneKind { Clock, HourlyMinute, None }

    private data class CronDescription(val label: String, val zoneKind: CronZoneKind)

    fun triggerLabel(
        automation: OpenCodeAutomation,
        localZone: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ): String {
        val referenceYear = Year.now(localZone).value
        return when (val trigger = automation.trigger) {
            is AutomationTrigger.At -> atLabel(automation, trigger, localZone, locale, referenceYear)
            is AutomationTrigger.Every -> "Every ${trigger.every.removePrefix("1 ")}"
            is AutomationTrigger.Cron -> cronLabel(automation, trigger, localZone, locale)
            is AutomationTrigger.Event -> "On ${trigger.event} (${trigger.server})"
            is AutomationTrigger.Unknown -> trigger.type
        }
    }

    fun relativeTime(atMillis: Long, nowMillis: Long): String {
        val diff = atMillis - nowMillis
        val seconds = diff / 1000.0
        if (abs(seconds) < 60.0) return if (diff >= 0) "in < 1m" else "just now"
        val minutes = seconds / 60.0
        if (abs(minutes) < 60.0) {
            val rounded = abs(minutes).roundToLong()
            return if (diff > 0) "in ${rounded}m" else "${rounded}m ago"
        }
        val hours = minutes / 60.0
        if (abs(hours) < 24.0) {
            val rounded = abs(hours).roundToLong()
            return if (diff > 0) "in ${rounded}h" else "${rounded}h ago"
        }
        val days = (abs(hours) / 24.0).roundToLong()
        return if (diff > 0) {
            if (days == 1L) "tomorrow" else "in ${days}d"
        } else {
            if (days == 1L) "yesterday" else "${days}d ago"
        }
    }

    fun formatDateTime(
        atMillis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ): String = formatDateTime(atMillis, zone, locale, Year.now(zone).value)

    internal fun formatDateTime(atMillis: Long, zone: ZoneId, locale: Locale, referenceYear: Int): String {
        val dateTime = Instant.ofEpochMilli(atMillis).atZone(zone).toLocalDateTime()
        return formatLocalDateTime(dateTime, locale, referenceYear)
    }

    fun displayStatus(automation: OpenCodeAutomation): AutomationDisplayStatus {
        if (automation.running) return AutomationDisplayStatus.Running
        return when (automation.status) {
            AutomationStatus.Paused ->
                if (automation.lastOutcome == AutomationOutcome.Failed) AutomationDisplayStatus.Failed
                else AutomationDisplayStatus.Paused
            AutomationStatus.Done ->
                if (automation.lastOutcome == AutomationOutcome.Expired) AutomationDisplayStatus.Expired
                else AutomationDisplayStatus.Done
            AutomationStatus.Active ->
                if (automation.trigger is AutomationTrigger.Event) AutomationDisplayStatus.Live
                else AutomationDisplayStatus.Active
        }
    }

    fun compareAutomations(a: OpenCodeAutomation, b: OpenCodeAutomation): Int {
        val byRank = statusRank(a.status).compareTo(statusRank(b.status))
        if (byRank != 0) return byRank
        if (a.status == AutomationStatus.Active) {
            val byDue = (a.nextDueAt ?: Long.MAX_VALUE).compareTo(b.nextDueAt ?: Long.MAX_VALUE)
            if (byDue != 0) return byDue
        }
        val byUpdated = b.updatedAt.compareTo(a.updatedAt)
        if (byUpdated != 0) return byUpdated
        return a.id.compareTo(b.id)
    }

    fun eventArgsSummary(args: Map<String, JsonElement>?): String {
        if (args.isNullOrEmpty()) return ""
        return args.keys.sorted().joinToString(", ") { key ->
            val value = args.getValue(key)
            val text = if (value is JsonPrimitive && value.isString) value.content else value.toString()
            "$key=$text"
        }
    }

    fun validateCron(expr: String): Boolean {
        val fields = splitCronFields(expr)
        if (fields.size != 5) return false
        return parseCronField(fields[0], 0, 59, false) != null &&
            parseCronField(fields[1], 0, 23, false) != null &&
            parseCronField(fields[2], 1, 31, false) != null &&
            parseCronField(fields[3], 1, 12, dow = false, month = true) != null &&
            parseCronField(fields[4], 0, 6, dow = true) != null
    }

    fun validateInterval(amount: Int, unit: IntervalUnit, isCode: Boolean): String? {
        if (amount <= 0) return "Enter an interval greater than zero"
        val totalSeconds = amount.toLong() * unit.seconds
        val minimum = if (isCode) MIN_CODE_INTERVAL_SECONDS else MIN_OTHER_INTERVAL_SECONDS
        if (totalSeconds >= minimum) return null
        return if (isCode) "The shortest interval is 15 seconds" else "The shortest interval is 1 minute"
    }

    private fun statusRank(status: AutomationStatus): Int = when (status) {
        AutomationStatus.Active -> 0
        AutomationStatus.Paused -> 1
        AutomationStatus.Done -> 2
    }

    private fun atLabel(
        automation: OpenCodeAutomation,
        trigger: AutomationTrigger.At,
        localZone: ZoneId,
        locale: Locale,
        referenceYear: Int,
    ): String {
        val tz = effectiveTimeZone(trigger.tz, automation.tz)
        automation.nextDueAt?.let { return formatDateTime(it, localZone, locale, referenceYear) }
        parseIsoInstant(trigger.at, tz)?.let { return formatDateTime(it, localZone, locale, referenceYear) }
        parseIsoWallClock(trigger.at)?.let { wall ->
            val base = formatLocalDateTime(wall, locale, referenceYear)
            return if (tz.isNotEmpty() && zoneDiffers(tz, localZone)) "$base $tz" else base
        }
        return trigger.at
    }

    private fun cronLabel(
        automation: OpenCodeAutomation,
        trigger: AutomationTrigger.Cron,
        localZone: ZoneId,
        locale: Locale,
    ): String {
        val description = describeCron(trigger.cron, locale)
        val base = description?.label ?: trigger.cron
        val kind = description?.zoneKind ?: CronZoneKind.Clock
        val tz = effectiveTimeZone(trigger.tz, automation.tz)
        if (tz.isEmpty()) return base
        val differs = when (kind) {
            CronZoneKind.Clock -> zoneDiffers(tz, localZone)
            CronZoneKind.HourlyMinute -> zoneDiffersWithSubHourShift(tz, localZone, referenceMillis(automation))
            CronZoneKind.None -> false
        }
        return if (differs) "$base $tz" else base
    }

    private fun describeCron(cron: String, locale: Locale): CronDescription? {
        val fields = splitCronFields(cron)
        if (fields.size != 5) return null
        val minutes = parseCronField(fields[0], 0, 59, false) ?: return null
        val hours = parseCronField(fields[1], 0, 23, false) ?: return null
        val days = parseCronField(fields[2], 1, 31, false) ?: return null
        val months = parseCronField(fields[3], 1, 12, false) ?: return null
        val weekdays = parseCronField(fields[4], 0, 6, true) ?: return null
        if (months.isNotEmpty()) return null

        if (days.isNotEmpty()) {
            if (days.size == 1 && hours.size == 1 && minutes.size == 1 && weekdays.isEmpty()) {
                val time = formatClock(hours[0], minutes[0], locale)
                return CronDescription("Monthly on day ${days[0]} at $time", CronZoneKind.Clock)
            }
            return null
        }

        if (minutes.size == 1 && hours.size == 1) {
            val time = formatClock(hours[0], minutes[0], locale)
            val label = when {
                weekdays.isEmpty() -> "Every day at $time"
                weekdays == listOf(1, 2, 3, 4, 5) -> "Weekdays at $time"
                weekdays == listOf(0, 6) -> "Weekends at $time"
                weekdays.size == 1 -> "${WEEKDAY_LONG_PLURAL[weekdays[0]]} at $time"
                else -> "${weekdays.joinToString(", ") { WEEKDAY_SHORT[it] }} at $time"
            }
            return CronDescription(label, CronZoneKind.Clock)
        }

        if (weekdays.isNotEmpty()) return null

        if (hours.isNotEmpty()) {
            if (minutes.size != 1) return null
            if (hours.size < 2) return null
            val step = hours[1] - hours[0]
            if (step <= 0) return null
            val even = hours.size * step == 24 && hours.indices.all { hours[it] == hours[0] + it * step }
            if (!even) return null
            val minute = minutes[0].toString().padStart(2, '0')
            return CronDescription("Every $step hours at :$minute", CronZoneKind.Clock)
        }

        if (minutes.size == 1) {
            val minute = minutes[0].toString().padStart(2, '0')
            return CronDescription("Every hour at :$minute", CronZoneKind.HourlyMinute)
        }

        val step = evenStep(minutes, 60) ?: return null
        return CronDescription("Every $step minutes", CronZoneKind.None)
    }

    private fun evenStep(values: List<Int>, cycle: Int): Int? {
        if (values.size < 2) return null
        val step = values[1] - values[0]
        if (step <= 0) return null
        if (values[0] != 0 || cycle % step != 0 || values.size != cycle / step) return null
        if (values.indices.any { values[it] != it * step }) return null
        return step
    }

    private fun formatClock(hour: Int, minute: Int, locale: Locale): String =
        LocalTime.of(hour, minute).format(DateTimeFormatter.ofPattern("h:mm a", locale))

    private fun formatLocalDateTime(dateTime: LocalDateTime, locale: Locale, referenceYear: Int): String {
        val datePattern = if (dateTime.year == referenceYear) "MMM d" else "MMM d, y"
        val date = dateTime.format(DateTimeFormatter.ofPattern(datePattern, locale))
        val time = dateTime.format(DateTimeFormatter.ofPattern("h:mm a", locale))
        return "$date, $time"
    }

    private fun splitCronFields(expr: String): List<String> =
        expr.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

    private fun parseCronField(raw: String, min: Int, max: Int, dow: Boolean, month: Boolean = false): List<Int>? {
        if (raw == "*") return emptyList()
        if (raw.isEmpty()) return null
        val effectiveMax = if (dow) 7 else max
        val values = mutableListOf<Int>()
        for (part in raw.split(',')) {
            val slash = part.split('/')
            val rangePart: String
            val step: Int
            when (slash.size) {
                1 -> {
                    rangePart = slash[0]
                    step = 1
                }
                2 -> {
                    rangePart = slash[0]
                    val stepText = slash[1]
                    if (stepText.isEmpty() || !stepText.all { it.isDigit() }) return null
                    val parsed = stepText.toIntOrNull() ?: return null
                    if (parsed <= 0) return null
                    step = parsed
                }
                else -> return null
            }
            val start: Int
            val end: Int
            if (rangePart == "*") {
                start = min
                end = max
            } else {
                val dash = rangePart.split('-')
                when (dash.size) {
                    1 -> {
                        val value = parseCronAtom(rangePart, dow, month) ?: return null
                        start = value
                        end = if (step == 1) value else max
                    }
                    2 -> {
                        start = parseCronAtom(dash[0], dow, month) ?: return null
                        end = parseCronAtom(dash[1], dow, month) ?: return null
                    }
                    else -> return null
                }
            }
            if (start < min || end > effectiveMax || start > end) return null
            var current = start
            while (current <= end) {
                values.add(if (dow && current == 7) 0 else current)
                if (step > end - current) break
                current += step
            }
        }
        values.sort()
        val unique = values.distinct()
        if (unique.size == max - min + 1) return emptyList()
        return unique
    }

    private fun parseCronAtom(raw: String, dow: Boolean, month: Boolean = false): Int? {
        if (dow && raw.length == 3) {
            val index = WEEKDAY_ATOMS.indexOfFirst { it.equals(raw, ignoreCase = true) }
            if (index >= 0) return index
        }
        if (month && raw.length == 3) {
            val index = MONTH_ATOMS.indexOfFirst { it.equals(raw, ignoreCase = true) }
            if (index >= 0) return index + 1
        }
        if (raw.isEmpty() || !raw.all { it.isDigit() }) return null
        return raw.toIntOrNull()
    }

    private fun effectiveTimeZone(triggerTz: String?, automationTz: String): String {
        val fromAutomation = automationTz.trim()
        return if (fromAutomation.isNotEmpty()) fromAutomation else triggerTz?.trim().orEmpty()
    }

    private fun referenceMillis(automation: OpenCodeAutomation): Long =
        automation.nextDueAt
            ?: automation.lastRunAt
            ?: automation.updatedAt.takeIf { it != 0L }
            ?: FALLBACK_REFERENCE_MS

    private fun isUtcZone(tz: String): Boolean = tz.trim().uppercase(Locale.ROOT) in UTC_ZONE_NAMES

    private fun resolveZoneId(tz: String): ZoneId? {
        val trimmed = tz.trim()
        if (trimmed.isEmpty()) return null
        if (isUtcZone(trimmed)) return ZoneOffset.UTC
        return try {
            ZoneId.of(trimmed)
        } catch (_: DateTimeException) {
            try {
                ZoneOffset.of(trimmed)
            } catch (_: DateTimeException) {
                null
            }
        }
    }

    private fun normalizedZone(zone: ZoneId): ZoneId =
        if (isUtcZone(zone.id)) ZoneOffset.UTC else zone

    private fun zoneDiffers(tz: String, localZone: ZoneId): Boolean {
        val trimmed = tz.trim()
        if (trimmed.isEmpty()) return false
        val resolved = resolveZoneId(trimmed) ?: return !trimmed.equals(localZone.id, ignoreCase = true)
        return resolved != normalizedZone(localZone)
    }

    private fun zoneDiffersWithSubHourShift(tz: String, localZone: ZoneId, referenceMillis: Long): Boolean {
        if (!zoneDiffers(tz, localZone)) return false
        val resolved = resolveZoneId(tz) ?: return true
        val instant = Instant.ofEpochMilli(referenceMillis)
        val localOffset = normalizedZone(localZone).rules.getOffset(instant).totalSeconds
        val zoneOffset = resolved.rules.getOffset(instant).totalSeconds
        return Math.floorMod(zoneOffset - localOffset, 3_600) != 0
    }

    private fun parseIsoInstant(raw: String, tz: String): Long? {
        val (datePart, timeAndOffset) = splitIsoDateAndTime(raw) ?: return null
        val date = parseIsoDate(datePart) ?: return null
        val (timePart, offsetSeconds) = splitIsoTimeAndOffset(timeAndOffset) ?: return null
        val time = parseIsoTime(timePart) ?: return null
        val offset = offsetSeconds ?: fixedTimeZoneOffset(tz) ?: return null
        val dateTime = LocalDateTime.of(date, time)
        return dateTime.toEpochSecond(ZoneOffset.ofTotalSeconds(offset)) * 1_000L
    }

    private fun parseIsoWallClock(raw: String): LocalDateTime? {
        val (datePart, timeAndOffset) = splitIsoDateAndTime(raw) ?: return null
        val date = parseIsoDate(datePart) ?: return null
        val (timePart, _) = splitIsoTimeAndOffset(timeAndOffset) ?: return null
        val time = parseIsoTime(timePart) ?: return null
        return LocalDateTime.of(date, time)
    }

    private fun splitIsoDateAndTime(raw: String): Pair<String, String>? {
        val index = raw.indexOfFirst { it == 'T' || it == 't' }
        if (index < 0) return null
        return raw.substring(0, index) to raw.substring(index + 1)
    }

    private fun parseIsoDate(raw: String): LocalDate? {
        val parts = raw.split('-')
        if (parts.size != 3) return null
        if (parts.any { it.isEmpty() || !it.all { ch -> ch.isDigit() } }) return null
        val year = parts[0].toIntOrNull() ?: return null
        val month = parts[1].toIntOrNull() ?: return null
        val day = parts[2].toIntOrNull() ?: return null
        if (year !in 1..9999 || month !in 1..12) return null
        if (day < 1 || day > daysInMonth(year, month)) return null
        return LocalDate.of(year, month, day)
    }

    private fun daysInMonth(year: Int, month: Int): Int = when (month) {
        1, 3, 5, 7, 8, 10, 12 -> 31
        4, 6, 9, 11 -> 30
        2 -> if ((year % 4 == 0 && year % 100 != 0) || year % 400 == 0) 29 else 28
        else -> 0
    }

    private fun splitIsoTimeAndOffset(raw: String): Pair<String, Int?>? {
        if (raw.endsWith("Z") || raw.endsWith("z")) return raw.dropLast(1) to 0
        val signIndex = raw.indexOfFirst { it == '+' || it == '-' }
        if (signIndex >= 0) {
            val offset = parseHhmmOffset(raw.substring(signIndex)) ?: return null
            return raw.substring(0, signIndex) to offset
        }
        return raw to null
    }

    private fun parseIsoTime(raw: String): LocalTime? {
        val main = raw.split('.', ',').first()
        val parts = main.split(':')
        if (parts.size !in 2..3) return null
        val hour = parseDigits(parts[0]) ?: return null
        val minute = parseDigits(parts[1]) ?: return null
        val second = if (parts.size == 3) parseDigits(parts[2]) ?: return null else 0
        if (hour > 23 || minute > 59 || second > 59) return null
        return LocalTime.of(hour, minute, second)
    }

    private fun parseDigits(raw: String): Int? {
        if (raw.isEmpty() || !raw.all { it.isDigit() }) return null
        return raw.toIntOrNull()
    }

    private fun parseHhmmOffset(raw: String): Int? {
        if (raw.isEmpty()) return null
        val sign: Int
        val rest: String
        when (raw[0]) {
            '+' -> {
                sign = 1
                rest = raw.substring(1)
            }
            '-' -> {
                sign = -1
                rest = raw.substring(1)
            }
            else -> return null
        }
        val hours: Int
        val minutes: Int
        if (rest.contains(':')) {
            val parts = rest.split(':')
            if (parts.size != 2) return null
            val h = parts[0]
            val m = parts[1]
            if (h.length !in 1..2 || m.length != 2) return null
            if (!h.all { it.isDigit() } || !m.all { it.isDigit() }) return null
            hours = h.toIntOrNull() ?: return null
            minutes = m.toIntOrNull() ?: return null
        } else if (rest.length == 4 && rest.all { it.isDigit() }) {
            hours = rest.substring(0, 2).toIntOrNull() ?: return null
            minutes = rest.substring(2).toIntOrNull() ?: return null
        } else if (rest.length in 1..2 && rest.all { it.isDigit() }) {
            hours = rest.toIntOrNull() ?: return null
            minutes = 0
        } else {
            return null
        }
        if (hours > 14 || minutes > 59 || (hours == 14 && minutes > 0)) return null
        return sign * (hours * 3_600 + minutes * 60)
    }

    private fun fixedTimeZoneOffset(tz: String): Int? {
        val trimmed = tz.trim()
        if (trimmed.isEmpty()) return null
        if (isUtcZone(trimmed)) return 0
        if (trimmed.startsWith("+") || trimmed.startsWith("-")) return parseHhmmOffset(trimmed)
        if (trimmed.length >= 7 && trimmed.substring(0, 7).equals("ETC/GMT", ignoreCase = true)) {
            val rest = trimmed.substring(7)
            if (rest.isEmpty()) return null
            // IANA Etc/GMT uses POSIX signs: Etc/GMT+5 is UTC-5.
            val sign: Int
            val digits: String
            when (rest[0]) {
                '+' -> {
                    sign = -1
                    digits = rest.substring(1)
                }
                '-' -> {
                    sign = 1
                    digits = rest.substring(1)
                }
                else -> return null
            }
            if (digits.length !in 1..2 || !digits.all { it.isDigit() }) return null
            val hours = digits.toIntOrNull() ?: return null
            return if (hours <= 14) sign * hours * 3_600 else null
        }
        if (trimmed.length >= 3 && (trimmed.substring(0, 3).equals("UTC", ignoreCase = true) ||
                trimmed.substring(0, 3).equals("GMT", ignoreCase = true))
        ) {
            val rest = trimmed.substring(3)
            if (rest.startsWith("+") || rest.startsWith("-")) return parseHhmmOffset(rest)
        }
        return null
    }
}

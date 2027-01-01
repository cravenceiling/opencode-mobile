package ai.opencode.feature.drawer.automations

import ai.opencode.server.model.AutomationAction
import ai.opencode.server.model.AutomationOutcome
import ai.opencode.server.model.AutomationStatus
import ai.opencode.server.model.AutomationTarget
import ai.opencode.server.model.AutomationTrigger
import ai.opencode.server.model.OpenCodeAutomation
import ai.opencode.feature.drawer.automations.AutomationDisplayStatus.Active
import ai.opencode.feature.drawer.automations.AutomationDisplayStatus.Done
import ai.opencode.feature.drawer.automations.AutomationDisplayStatus.Expired
import ai.opencode.feature.drawer.automations.AutomationDisplayStatus.Failed
import ai.opencode.feature.drawer.automations.AutomationDisplayStatus.Live
import ai.opencode.feature.drawer.automations.AutomationDisplayStatus.Paused
import ai.opencode.feature.drawer.automations.AutomationDisplayStatus.Running
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.Year
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

class AutomationsScheduleFormatTests {
    private val utc: ZoneId = ZoneOffset.UTC
    private val newYork: ZoneId = ZoneId.of("America/New_York")
    private val us: Locale = Locale.US
    private val jan1_2026 = 1_767_225_600_000L

    private fun automation(
        id: String = "a1",
        trigger: AutomationTrigger,
        status: AutomationStatus = AutomationStatus.Active,
        tz: String = "",
        nextDueAt: Long? = null,
        lastRunAt: Long? = null,
        lastOutcome: AutomationOutcome? = null,
        running: Boolean = false,
        updatedAt: Long = jan1_2026,
        createdAt: Long = 0L,
    ): OpenCodeAutomation = OpenCodeAutomation(
        id = id,
        name = "Test",
        projectID = "proj",
        directory = "/project",
        trigger = trigger,
        tz = tz,
        action = AutomationAction.Prompt("Run", AutomationTarget.Session("session")),
        status = status,
        nextDueAt = nextDueAt,
        lastRunAt = lastRunAt,
        lastOutcome = lastOutcome,
        running = running,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    private fun label(
        trigger: AutomationTrigger,
        tz: String = "",
        nextDueAt: Long? = null,
        localZone: ZoneId = utc,
        locale: Locale = us,
        updatedAt: Long = jan1_2026,
        lastRunAt: Long? = null,
    ): String = AutomationsScheduleFormat.triggerLabel(
        automation(trigger = trigger, tz = tz, nextDueAt = nextDueAt, updatedAt = updatedAt, lastRunAt = lastRunAt),
        localZone,
        locale,
    )

    private fun epochMs(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        LocalDateTime.of(year, month, day, hour, minute).toInstant(ZoneOffset.UTC).toEpochMilli()

    private fun yearIn(zone: ZoneId = utc): Int = Year.now(zone).value

    @Test fun atUsesNextDueAtRenderedInLocalZone() {
        val due = epochMs(yearIn(), 10, 27, 9, 0)
        val automation = automation(
            trigger = AutomationTrigger.At("in 10 minutes"),
            tz = "America/New_York",
            nextDueAt = due,
        )
        assertEquals("Oct 27, 9:00 AM", AutomationsScheduleFormat.triggerLabel(automation, utc, us))
    }

    @Test fun atNextDueAtIncludesYearWhenDifferentFromCurrentYear() {
        val year = yearIn() + 1
        val due = epochMs(year, 1, 15, 14, 30)
        val automation = automation(trigger = AutomationTrigger.At("in 10 minutes"), nextDueAt = due)
        assertEquals("Jan 15, $year, 2:30 PM", AutomationsScheduleFormat.triggerLabel(automation, utc, us))
    }

    @Test fun atNextDueAtUsesLocalZoneForConversion() {
        val year = yearIn(ZoneOffset.ofHours(2))
        val due = epochMs(year, 10, 27, 9, 0)
        val automation = automation(trigger = AutomationTrigger.At("in 10 minutes"), nextDueAt = due)
        assertEquals("Oct 27, 11:00 AM", AutomationsScheduleFormat.triggerLabel(automation, ZoneOffset.ofHours(2), us))
    }

    @Test fun atWallClockIsoShowsZoneWhenDifferentFromLocal() {
        val year = yearIn()
        val automation = automation(
            trigger = AutomationTrigger.At("$year-10-27T09:00"),
            tz = "America/New_York",
        )
        assertEquals(
            "Oct 27, 9:00 AM America/New_York",
            AutomationsScheduleFormat.triggerLabel(automation, utc, us),
        )
    }

    @Test fun atWallClockIsoOmitsZoneWhenItMatchesLocal() {
        val year = yearIn(newYork)
        val automation = automation(
            trigger = AutomationTrigger.At("$year-10-27T09:00"),
            tz = "America/New_York",
        )
        assertEquals("Oct 27, 9:00 AM", AutomationsScheduleFormat.triggerLabel(automation, newYork, us))
    }

    @Test fun atWallClockTreatsUtcAliasesAsSameZone() {
        val year = yearIn()
        val automation = automation(trigger = AutomationTrigger.At("$year-10-27T09:00"), tz = "Etc/UTC")
        assertEquals("Oct 27, 9:00 AM", AutomationsScheduleFormat.triggerLabel(automation, utc, us))
    }

    @Test fun atWallClockUsesTriggerZoneWhenAutomationZoneIsEmpty() {
        val year = yearIn()
        val trigger = AutomationTrigger.At("$year-10-27T09:00", tz = "America/New_York")
        assertEquals("Oct 27, 9:00 AM America/New_York", label(trigger, localZone = utc))
    }

    @Test fun atWallClockWithoutAnyZoneUsesLocalZoneWithoutSuffix() {
        val year = yearIn()
        assertEquals("Oct 27, 9:00 AM", label(AutomationTrigger.At("$year-10-27T09:00")))
    }

    @Test fun atWithExplicitOffsetConvertsToLocalTime() {
        val local = ZoneOffset.ofHours(2)
        val year = yearIn(local)
        assertEquals(
            "Oct 27, 11:00 AM",
            label(AutomationTrigger.At("$year-10-27T09:00:00Z"), localZone = local),
        )
    }

    @Test fun atWithExplicitOffsetParsesCompactOffset() {
        val year = yearIn()
        assertEquals(
            "Oct 27, 7:00 AM",
            label(AutomationTrigger.At("$year-10-27T09:00:00+0200"), localZone = utc),
        )
    }

    @Test fun atWithFixedZoneOffsetResolvesInstantInLocalZone() {
        val local = ZoneOffset.ofHours(2)
        val year = yearIn(local)
        assertEquals(
            "Oct 27, 11:00 AM",
            label(AutomationTrigger.At("$year-10-27T09:00"), tz = "UTC", localZone = local),
        )
    }

    @Test fun atWallClockIncludesYearWhenDifferentFromCurrentYear() {
        val year = yearIn() + 1
        assertEquals("Oct 27, $year, 9:00 AM", label(AutomationTrigger.At("$year-10-27T09:00")))
    }

    @Test fun atUnparseableFallsBackToRawText() {
        assertEquals("in 15 minutes", label(AutomationTrigger.At("in 15 minutes")))
        assertEquals("next tuesday", label(AutomationTrigger.At("next tuesday")))
        assertEquals("2026-13-01T09:00", label(AutomationTrigger.At("2026-13-01T09:00")))
        assertEquals("2026-10-27", label(AutomationTrigger.At("2026-10-27")))
        assertEquals("2026-10-27T25:00", label(AutomationTrigger.At("2026-10-27T25:00")))
    }

    @Test fun everyStripsSinglePrefix() {
        assertEquals("Every hour", label(AutomationTrigger.Every("1 hour")))
        assertEquals("Every day", label(AutomationTrigger.Every("1 day")))
        assertEquals("Every minute", label(AutomationTrigger.Every("1 minute")))
        assertEquals("Every 15 minutes", label(AutomationTrigger.Every("15 minutes")))
        assertEquals("Every 90 seconds", label(AutomationTrigger.Every("90 seconds")))
        assertEquals("Every 6 hours", label(AutomationTrigger.Every("6 hours")))
    }

    @Test fun everyIgnoresTimeZone() {
        assertEquals(
            "Every 15 minutes",
            label(AutomationTrigger.Every("15 minutes", tz = "America/New_York"), tz = "America/New_York", localZone = utc),
        )
    }

    @Test fun cronDaily() {
        assertEquals("Every day at 9:00 AM", label(AutomationTrigger.Cron("0 9 * * *")))
        assertEquals("Every day at 2:30 PM", label(AutomationTrigger.Cron("30 14 * * *")))
        assertEquals("Every day at 12:00 AM", label(AutomationTrigger.Cron("0 0 * * *")))
        assertEquals("Every day at 12:00 PM", label(AutomationTrigger.Cron("0 12 * * *")))
        assertEquals("Every day at 11:59 PM", label(AutomationTrigger.Cron("59 23 * * *")))
    }

    @Test fun cronTrimsAndCollapsesWhitespace() {
        assertEquals("Every day at 9:00 AM", label(AutomationTrigger.Cron("  0   9	* *   *  ")))
    }

    @Test fun cronWeekdaysAndWeekends() {
        assertEquals("Weekdays at 9:00 AM", label(AutomationTrigger.Cron("0 9 * * 1-5")))
        assertEquals("Weekdays at 9:00 AM", label(AutomationTrigger.Cron("0 9 * * MON-FRI")))
        assertEquals("Weekdays at 9:00 AM", label(AutomationTrigger.Cron("0 9 * * 1,2,3,4,5")))
        assertEquals("Weekends at 9:00 AM", label(AutomationTrigger.Cron("0 9 * * 0,6")))
        assertEquals("Weekends at 9:00 AM", label(AutomationTrigger.Cron("0 9 * * 6,0")))
        assertEquals("Weekends at 9:00 AM", label(AutomationTrigger.Cron("0 9 * * SAT,SUN")))
    }

    @Test fun cronSpecificWeekdays() {
        assertEquals("Mondays at 9:00 AM", label(AutomationTrigger.Cron("0 9 * * 1")))
        assertEquals("Sundays at 9:00 AM", label(AutomationTrigger.Cron("0 9 * * 0")))
        assertEquals("Sundays at 9:00 AM", label(AutomationTrigger.Cron("0 9 * * 7")))
        assertEquals("Sundays at 9:00 AM", label(AutomationTrigger.Cron("0 9 * * SUN")))
        assertEquals("Saturdays at 9:00 AM", label(AutomationTrigger.Cron("0 9 * * sat")))
        assertEquals("Mon, Wed, Fri at 9:00 AM", label(AutomationTrigger.Cron("0 9 * * 1,3,5")))
        assertEquals("Tue, Thu at 9:00 AM", label(AutomationTrigger.Cron("0 9 * * TUE,THU")))
    }

    @Test fun cronMonthly() {
        assertEquals("Monthly on day 15 at 9:00 AM", label(AutomationTrigger.Cron("0 9 15 * *")))
        assertEquals("Monthly on day 1 at 12:00 AM", label(AutomationTrigger.Cron("0 0 1 * *")))
        assertEquals("Monthly on day 31 at 11:59 PM", label(AutomationTrigger.Cron("59 23 31 * *")))
    }

    @Test fun cronEvenlySpacedHours() {
        assertEquals("Every 6 hours at :00", label(AutomationTrigger.Cron("0 */6 * * *")))
        assertEquals("Every 4 hours at :30", label(AutomationTrigger.Cron("30 */4 * * *")))
        assertEquals("Every 2 hours at :00", label(AutomationTrigger.Cron("0 */2 * * *")))
    }

    @Test fun cronHourly() {
        assertEquals("Every hour at :15", label(AutomationTrigger.Cron("15 * * * *")))
        assertEquals("Every hour at :00", label(AutomationTrigger.Cron("0 * * * *")))
        assertEquals("Every hour at :59", label(AutomationTrigger.Cron("59 * * * *")))
    }

    @Test fun cronMinuteIntervals() {
        assertEquals("Every 15 minutes", label(AutomationTrigger.Cron("*/15 * * * *")))
        assertEquals("Every 5 minutes", label(AutomationTrigger.Cron("*/5 * * * *")))
        assertEquals("Every 30 minutes", label(AutomationTrigger.Cron("*/30 * * * *")))
    }

    @Test fun cronFallsBackToRawExpression() {
        assertEquals("0,30 9 * * *", label(AutomationTrigger.Cron("0,30 9 * * *")))
        assertEquals("0 9-17 * * *", label(AutomationTrigger.Cron("0 9-17 * * *")))
        assertEquals("0 0-12/6 * * *", label(AutomationTrigger.Cron("0 0-12/6 * * *")))
        assertEquals("0 9 1,15 * *", label(AutomationTrigger.Cron("0 9 1,15 * *")))
        assertEquals("0 9 * 1 *", label(AutomationTrigger.Cron("0 9 * 1 *")))
        assertEquals("* * * * *", label(AutomationTrigger.Cron("* * * * *")))
        assertEquals("0 9 * * * *", label(AutomationTrigger.Cron("0 9 * * * *")))
        assertEquals("not a cron", label(AutomationTrigger.Cron("not a cron")))
    }

    @Test fun cronAppendsZoneWhenItDiffersFromLocal() {
        assertEquals(
            "Every day at 9:00 AM America/New_York",
            label(AutomationTrigger.Cron("0 9 * * *"), tz = "America/New_York", localZone = utc),
        )
        assertEquals(
            "Weekdays at 9:00 AM Europe/London",
            label(AutomationTrigger.Cron("0 9 * * 1-5"), tz = "Europe/London", localZone = utc),
        )
        assertEquals(
            "Every 6 hours at :00 America/New_York",
            label(AutomationTrigger.Cron("0 */6 * * *"), tz = "America/New_York", localZone = utc),
        )
    }

    @Test fun cronOmitsZoneWhenItMatchesLocalOrIsAbsent() {
        assertEquals(
            "Every day at 9:00 AM",
            label(AutomationTrigger.Cron("0 9 * * *"), tz = "America/New_York", localZone = newYork),
        )
        assertEquals(
            "Every day at 9:00 AM",
            label(AutomationTrigger.Cron("0 9 * * *"), tz = "Etc/UTC", localZone = utc),
        )
        assertEquals("Every day at 9:00 AM", label(AutomationTrigger.Cron("0 9 * * *"), localZone = utc))
    }

    @Test fun cronUsesTriggerZoneWhenAutomationZoneIsEmpty() {
        assertEquals(
            "Every day at 9:00 AM America/New_York",
            label(AutomationTrigger.Cron("0 9 * * *", tz = "America/New_York"), localZone = utc),
        )
    }

    @Test fun cronPrefersAutomationZoneOverTriggerZone() {
        assertEquals(
            "Every day at 9:00 AM America/New_York",
            label(
                AutomationTrigger.Cron("0 9 * * *", tz = "UTC"),
                tz = "America/New_York",
                localZone = utc,
            ),
        )
    }

    @Test fun cronMinuteIntervalNeverAppendsZone() {
        assertEquals(
            "Every 15 minutes",
            label(AutomationTrigger.Cron("*/15 * * * *"), tz = "America/New_York", localZone = utc),
        )
    }

    @Test fun cronHourlyAppendsZoneOnlyWhenOffsetShiftsByMinutes() {
        assertEquals(
            "Every hour at :15 Asia/Kolkata",
            label(AutomationTrigger.Cron("15 * * * *"), tz = "Asia/Kolkata", localZone = utc),
        )
        assertEquals(
            "Every hour at :15",
            label(AutomationTrigger.Cron("15 * * * *"), tz = "America/New_York", localZone = utc),
        )
        assertEquals(
            "Every hour at :15",
            label(AutomationTrigger.Cron("15 * * * *"), tz = "Asia/Kolkata", localZone = ZoneId.of("Asia/Kolkata")),
        )
    }

    @Test fun cronRawExpressionGetsZoneSuffixWhenDifferent() {
        assertEquals(
            "0 9 1,15 * * America/New_York",
            label(AutomationTrigger.Cron("0 9 1,15 * *"), tz = "America/New_York", localZone = utc),
        )
        assertEquals(
            "0 9 1,15 * *",
            label(AutomationTrigger.Cron("0 9 1,15 * *"), tz = "America/New_York", localZone = newYork),
        )
    }

    @Test fun eventTriggerLabel() {
        val automation = automation(
            trigger = AutomationTrigger.Event(server = "github", event = "pull_request"),
        )
        assertEquals("On pull_request (github)", AutomationsScheduleFormat.triggerLabel(automation, utc, us))
    }

    @Test fun eventArgsSummaryFormatsSortedPairs() {
        val args = mapOf(
            "state" to JsonPrimitive("open"),
            "repo" to JsonPrimitive("anomalyco/opencode"),
            "count" to JsonPrimitive(3),
            "flag" to JsonPrimitive(true),
        )
        assertEquals(
            "count=3, flag=true, repo=anomalyco/opencode, state=open",
            AutomationsScheduleFormat.eventArgsSummary(args),
        )
    }

    @Test fun eventArgsSummaryHandlesEmptyAndStructuredValues() {
        assertEquals("", AutomationsScheduleFormat.eventArgsSummary(null))
        assertEquals("", AutomationsScheduleFormat.eventArgsSummary(emptyMap()))
        assertEquals("empty=null", AutomationsScheduleFormat.eventArgsSummary(mapOf("empty" to JsonNull)))
        val filter = buildJsonObject { put("a", 1) }
        assertEquals("filter=$filter", AutomationsScheduleFormat.eventArgsSummary(mapOf("filter" to filter)))
    }

    @Test fun unknownTriggerShowsItsType() {
        assertEquals("webhook", label(AutomationTrigger.Unknown("webhook")))
    }

    @Test fun relativeTimeFuture() {
        val now = jan1_2026
        assertEquals("in < 1m", AutomationsScheduleFormat.relativeTime(now + 30_000, now))
        assertEquals("in 1m", AutomationsScheduleFormat.relativeTime(now + 60_000, now))
        assertEquals("in 5m", AutomationsScheduleFormat.relativeTime(now + 5 * 60_000L, now))
        assertEquals("in 2m", AutomationsScheduleFormat.relativeTime(now + 90_000, now))
        assertEquals("in 2h", AutomationsScheduleFormat.relativeTime(now + 2 * 3_600_000L, now))
        assertEquals("tomorrow", AutomationsScheduleFormat.relativeTime(now + 24 * 3_600_000L, now))
        assertEquals("in 3d", AutomationsScheduleFormat.relativeTime(now + 3 * 86_400_000L, now))
        assertEquals("in 2d", AutomationsScheduleFormat.relativeTime(now + 36 * 3_600_000L, now))
    }

    @Test fun relativeTimePast() {
        val now = jan1_2026
        assertEquals("just now", AutomationsScheduleFormat.relativeTime(now - 30_000, now))
        assertEquals("1m ago", AutomationsScheduleFormat.relativeTime(now - 60_000, now))
        assertEquals("5m ago", AutomationsScheduleFormat.relativeTime(now - 5 * 60_000L, now))
        assertEquals("2m ago", AutomationsScheduleFormat.relativeTime(now - 90_000, now))
        assertEquals("2h ago", AutomationsScheduleFormat.relativeTime(now - 2 * 3_600_000L, now))
        assertEquals("yesterday", AutomationsScheduleFormat.relativeTime(now - 24 * 3_600_000L, now))
        assertEquals("3d ago", AutomationsScheduleFormat.relativeTime(now - 3 * 86_400_000L, now))
        assertEquals("2d ago", AutomationsScheduleFormat.relativeTime(now - 36 * 3_600_000L, now))
    }

    @Test fun relativeTimeAtNow() {
        assertEquals("in < 1m", AutomationsScheduleFormat.relativeTime(jan1_2026, jan1_2026))
    }

    @Test fun formatDateTimeShowsDateAndTime() {
        val instant = epochMs(2026, 10, 27, 9, 0)
        assertEquals(
            "Oct 27, 9:00 AM",
            AutomationsScheduleFormat.formatDateTime(instant, utc, us, referenceYear = 2026),
        )
        assertEquals(
            "Oct 27, 2026, 9:00 AM",
            AutomationsScheduleFormat.formatDateTime(instant, utc, us, referenceYear = 2025),
        )
    }

    @Test fun formatDateTimeConvertsZoneAndClockEdges() {
        val midnight = epochMs(2026, 10, 27, 0, 0)
        assertEquals(
            "Oct 27, 12:00 AM",
            AutomationsScheduleFormat.formatDateTime(midnight, utc, us, referenceYear = 2026),
        )
        val noon = epochMs(2026, 10, 27, 12, 0)
        assertEquals(
            "Oct 27, 12:00 PM",
            AutomationsScheduleFormat.formatDateTime(noon, utc, us, referenceYear = 2026),
        )
        val nineUtc = epochMs(2026, 10, 27, 9, 0)
        assertEquals(
            "Oct 27, 5:00 AM",
            AutomationsScheduleFormat.formatDateTime(
                nineUtc,
                ZoneOffset.ofHours(-4),
                us,
                referenceYear = 2026,
            ),
        )
    }

    @Test fun formatDateTimePublicOverloadUsesCurrentYear() {
        val year = yearIn()
        val instant = epochMs(year, 7, 4, 15, 5)
        assertEquals("Jul 4, 3:05 PM", AutomationsScheduleFormat.formatDateTime(instant, utc, us))
    }

    @Test fun displayStatusCoversEveryState() {
        val cron = AutomationTrigger.Cron("*/15 * * * *")
        assertEquals(Running, AutomationsScheduleFormat.displayStatus(automation(trigger = cron, running = true)))
        assertEquals(
            Running,
            AutomationsScheduleFormat.displayStatus(
                automation(trigger = AutomationTrigger.Event("github", "issue"), running = true),
            ),
        )
        assertEquals(
            Failed,
            AutomationsScheduleFormat.displayStatus(
                automation(trigger = cron, status = AutomationStatus.Paused, lastOutcome = AutomationOutcome.Failed),
            ),
        )
        assertEquals(
            Paused,
            AutomationsScheduleFormat.displayStatus(
                automation(trigger = cron, status = AutomationStatus.Paused, lastOutcome = AutomationOutcome.Fired),
            ),
        )
        assertEquals(
            Paused,
            AutomationsScheduleFormat.displayStatus(automation(trigger = cron, status = AutomationStatus.Paused)),
        )
        assertEquals(
            Expired,
            AutomationsScheduleFormat.displayStatus(
                automation(trigger = cron, status = AutomationStatus.Done, lastOutcome = AutomationOutcome.Expired),
            ),
        )
        assertEquals(
            Done,
            AutomationsScheduleFormat.displayStatus(
                automation(trigger = cron, status = AutomationStatus.Done, lastOutcome = AutomationOutcome.Fired),
            ),
        )
        assertEquals(
            Done,
            AutomationsScheduleFormat.displayStatus(automation(trigger = cron, status = AutomationStatus.Done)),
        )
        assertEquals(
            Live,
            AutomationsScheduleFormat.displayStatus(
                automation(trigger = AutomationTrigger.Event("github", "issue"), status = AutomationStatus.Active),
            ),
        )
        assertEquals(Active, AutomationsScheduleFormat.displayStatus(automation(trigger = cron)))
    }

    @Test fun compareAutomationsOrdersByStatusThenActiveDueTime() {
        val activeEarly = automation(id = "active-early", trigger = AutomationTrigger.Cron("0 9 * * *"), nextDueAt = 100, updatedAt = 1)
        val activeLate = automation(id = "active-late", trigger = AutomationTrigger.Cron("0 9 * * *"), nextDueAt = 200, updatedAt = 900)
        val activeNoDue = automation(id = "active-none", trigger = AutomationTrigger.Cron("0 9 * * *"), nextDueAt = null, updatedAt = 999)
        val pausedNew = automation(id = "paused-new", trigger = AutomationTrigger.Cron("0 9 * * *"), status = AutomationStatus.Paused, nextDueAt = 50, updatedAt = 500)
        val pausedOld = automation(id = "paused-old", trigger = AutomationTrigger.Cron("0 9 * * *"), status = AutomationStatus.Paused, nextDueAt = 10, updatedAt = 100)
        val doneNew = automation(id = "done-new", trigger = AutomationTrigger.Cron("0 9 * * *"), status = AutomationStatus.Done, updatedAt = 700)
        val doneOld = automation(id = "done-old", trigger = AutomationTrigger.Cron("0 9 * * *"), status = AutomationStatus.Done, updatedAt = 300)

        val sorted = listOf(
            doneOld, activeNoDue, pausedNew, activeLate, doneNew, pausedOld, activeEarly,
        ).sortedWith(Comparator { a, b -> AutomationsScheduleFormat.compareAutomations(a, b) })

        assertEquals(
            listOf("active-early", "active-late", "active-none", "paused-new", "paused-old", "done-new", "done-old"),
            sorted.map { it.id },
        )
    }

    @Test fun compareAutomationsBreaksActiveTiesByUpdatedThenId() {
        val older = automation(id = "a", trigger = AutomationTrigger.Cron("0 9 * * *"), nextDueAt = 100, updatedAt = 10)
        val newer = automation(id = "b", trigger = AutomationTrigger.Cron("0 9 * * *"), nextDueAt = 100, updatedAt = 20)
        assertTrue(AutomationsScheduleFormat.compareAutomations(newer, older) < 0)
        assertTrue(AutomationsScheduleFormat.compareAutomations(older, newer) > 0)

        val sameUpdatedA = automation(id = "a", trigger = AutomationTrigger.Cron("0 9 * * *"), nextDueAt = 100, updatedAt = 10)
        val sameUpdatedB = automation(id = "b", trigger = AutomationTrigger.Cron("0 9 * * *"), nextDueAt = 100, updatedAt = 10)
        assertTrue(AutomationsScheduleFormat.compareAutomations(sameUpdatedA, sameUpdatedB) < 0)
        assertEquals(0, AutomationsScheduleFormat.compareAutomations(sameUpdatedA, sameUpdatedA.copy()))
    }

    @Test fun compareAutomationsIgnoresNextDueForPausedAndDone() {
        val pausedWithEarlyDue = automation(id = "p1", trigger = AutomationTrigger.Cron("0 9 * * *"), status = AutomationStatus.Paused, nextDueAt = 1, updatedAt = 10)
        val pausedWithLateDue = automation(id = "p2", trigger = AutomationTrigger.Cron("0 9 * * *"), status = AutomationStatus.Paused, nextDueAt = 999, updatedAt = 20)
        assertTrue(AutomationsScheduleFormat.compareAutomations(pausedWithLateDue, pausedWithEarlyDue) < 0)

        val doneA = automation(id = "d1", trigger = AutomationTrigger.Cron("0 9 * * *"), status = AutomationStatus.Done, updatedAt = 10)
        val doneB = automation(id = "d2", trigger = AutomationTrigger.Cron("0 9 * * *"), status = AutomationStatus.Done, updatedAt = 10)
        assertTrue(AutomationsScheduleFormat.compareAutomations(doneA, doneB) < 0)
    }

    @Test fun validateCronAcceptsValidExpressions() {
        val valid = listOf(
            "0 9 * * *",
            "30 14 * * 1-5",
            "0 9 15 * *",
            "0 9 * * 1,3,5",
            "*/15 * * * *",
            "30 */6 * * *",
            "15 * * * *",
            "0,30 8-10/2 * * 1,3,5",
            "0 9 * * SUN",
            "0 9 * * 7",
            "0 9 * * mon-fri",
            "0 9 * * MON-FRI",
            "  0   9  *  *  *  ",
            "0 0-12/6 * * *",
            "0 9 1 * *",
        )
        for (expr in valid) assertTrue(expr, AutomationsScheduleFormat.validateCron(expr))
    }

    @Test fun validateCronRejectsInvalidExpressions() {
        val invalid = listOf(
            "",
            "   ",
            "* * * *",
            "* * * * * *",
            "60 9 * * *",
            "0 24 * * *",
            "0 9 0 * *",
            "0 9 32 * *",
            "0 9 * 0 *",
            "0 9 * 13 *",
            "0 9 * * 8",
            "*/0 * * * *",
            "*/x * * * *",
            "0 9 * * ?",
            "0 9 * * MONDAY",
            "0 9 * * 1-0",
            "0 9-8 * * *",
            "0 9 * * 1-5/0",
        )
        for (expr in invalid) assertFalse(expr, AutomationsScheduleFormat.validateCron(expr))
    }

    @Test fun validateIntervalEnforcesMinimums() {
        assertNull(AutomationsScheduleFormat.validateInterval(15, IntervalUnit.Second, isCode = true))
        assertNull(AutomationsScheduleFormat.validateInterval(1, IntervalUnit.Minute, isCode = false))
        assertNull(AutomationsScheduleFormat.validateInterval(1, IntervalUnit.Hour, isCode = false))
        assertNull(AutomationsScheduleFormat.validateInterval(1, IntervalUnit.Day, isCode = true))
        assertNull(AutomationsScheduleFormat.validateInterval(60, IntervalUnit.Second, isCode = false))

        assertEquals(
            "The shortest interval is 15 seconds",
            AutomationsScheduleFormat.validateInterval(14, IntervalUnit.Second, isCode = true),
        )
        assertEquals(
            "The shortest interval is 15 seconds",
            AutomationsScheduleFormat.validateInterval(1, IntervalUnit.Second, isCode = true),
        )
        assertEquals(
            "The shortest interval is 1 minute",
            AutomationsScheduleFormat.validateInterval(30, IntervalUnit.Second, isCode = false),
        )
        assertEquals(
            "The shortest interval is 1 minute",
            AutomationsScheduleFormat.validateInterval(59, IntervalUnit.Second, isCode = false),
        )
        assertEquals(
            "Enter an interval greater than zero",
            AutomationsScheduleFormat.validateInterval(0, IntervalUnit.Minute, isCode = false),
        )
        assertEquals(
            "Enter an interval greater than zero",
            AutomationsScheduleFormat.validateInterval(-1, IntervalUnit.Second, isCode = true),
        )
    }

    @Test fun intervalUnitTextUsesSingularAndPlural() {
        assertEquals("1 minute", IntervalUnit.Minute.text(1))
        assertEquals("15 minutes", IntervalUnit.Minute.text(15))
        assertEquals("1 hour", IntervalUnit.Hour.text(1))
        assertEquals("6 hours", IntervalUnit.Hour.text(6))
        assertEquals("1 day", IntervalUnit.Day.text(1))
        assertEquals("15 seconds", IntervalUnit.Second.text(15))
    }

    @Test fun schedulePresetGroupsMatchTheirTriggers() {
        assertEquals(
            listOf("In 15 minutes", "In 1 hour", "In 3 hours"),
            SchedulePresetGroup.Once.presets.map { it.label },
        )
        assertEquals(
            listOf(
                AutomationTrigger.At("in 15 minutes"),
                AutomationTrigger.At("in 1 hour"),
                AutomationTrigger.At("in 3 hours"),
            ),
            SchedulePresetGroup.Once.presets.map { it.trigger },
        )
        assertEquals(
            listOf("Every 15 minutes", "Every hour", "Every 6 hours", "Every day"),
            SchedulePresetGroup.Interval.presets.map { it.label },
        )
        assertEquals(
            listOf(
                AutomationTrigger.Every("15 minutes"),
                AutomationTrigger.Every("1 hour"),
                AutomationTrigger.Every("6 hours"),
                AutomationTrigger.Every("1 day"),
            ),
            SchedulePresetGroup.Interval.presets.map { it.trigger },
        )
        assertEquals(
            listOf("Every day at 9:00 AM", "Weekdays at 9:00 AM", "Mondays at 9:00 AM"),
            SchedulePresetGroup.Cron.presets.map { it.label },
        )
        assertEquals(
            listOf(
                AutomationTrigger.Cron("0 9 * * *"),
                AutomationTrigger.Cron("0 9 * * 1-5"),
                AutomationTrigger.Cron("0 9 * * 1"),
            ),
            SchedulePresetGroup.Cron.presets.map { it.trigger },
        )
    }

    @Test fun schedulePresetsAreUniqueAndMatchFormattedLabels() {
        assertEquals(10, schedulePresets.size)
        assertEquals(10, schedulePresets.map { it.id }.toSet().size)
        assertTrue(schedulePresets.none { it.id.isBlank() || it.label.isBlank() })
        assertEquals(SchedulePresetGroup.all, schedulePresets)
        assertEquals(3, SchedulePresetGroup.Once.presets.size)
        assertEquals(4, SchedulePresetGroup.Interval.presets.size)
        assertEquals(3, SchedulePresetGroup.Cron.presets.size)

        val formatted = schedulePresets.filter { it.id.startsWith("interval_") || it.id.startsWith("cron_") }
        for (preset in formatted) {
            assertEquals(
                preset.id,
                preset.label,
                label(preset.trigger),
            )
        }
    }

    @Test
    fun validateCronAcceptsMonthNamesAndWeekdaySevenRanges() {
        assertTrue(AutomationsScheduleFormat.validateCron("0 9 1 JAN *"))
        assertTrue(AutomationsScheduleFormat.validateCron("0 9 * * 5-7"))
        assertTrue(AutomationsScheduleFormat.validateCron("0 9 * JAN-MAR 1-5"))
    }
}

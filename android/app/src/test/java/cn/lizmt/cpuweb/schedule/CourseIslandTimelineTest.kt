package cn.lizmt.cpuweb.schedule

import cn.lizmt.cpuweb.schedule.agenda.AgendaItem
import cn.lizmt.cpuweb.schedule.agenda.AgendaKind
import cn.lizmt.cpuweb.schedule.agenda.AgendaRepeat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CourseIslandTimelineTest {
    private fun at(date: String, time: String, extraSeconds: Long = 0L): Long {
        val base = CourseIslandTimeline.dateTimeMillis(date, time)
        assertNotNull("Expected valid Beijing timestamp for $date $time", base)
        return base!! + extraSeconds * 1_000L
    }

    private fun entry(
        name: String,
        room: String,
        date: String,
        start: String,
        end: String,
        kind: CourseIslandKind = CourseIslandKind.COURSE,
    ): CourseIslandEntry = CourseIslandEntry(
        id = if (kind == CourseIslandKind.AGENDA) {
            CourseIslandTimeline.agendaEntryId(name, date)
        } else {
            CourseIslandTimeline.entryId(date, start, end, name)
        },
        courseName = name,
        location = room,
        startText = start,
        endText = end,
        startMillis = at(date, start),
        endMillis = at(date, end),
        kind = kind,
    )

    @Test
    fun beforeLeadWindowReturnsNoActiveAndSchedulesWindowStart() {
        val math = entry("高等数学", "A101", "2026-10-12", "08:00", "09:40")
        val now = at("2026-10-12", "07:30")

        val decision = CourseIslandTimeline.resolve(listOf(math), now, leadMinutes = 15)

        assertNull(decision.active)
        assertEquals(at("2026-10-12", "07:45"), decision.nextWakeMillis)
        assertNull(CourseIslandTimeline.phaseOf(math, now, leadMinutes = 15))
    }

    @Test
    fun insideLeadWindowReturnsUpcomingAndFormatsCountdown() {
        val math = entry("高等数学", "A101", "2026-10-12", "08:00", "09:40")
        val noRoom = entry("大学英语", "", "2026-10-12", "08:00", "09:40")

        val at15Min = CourseIslandTimeline.resolve(listOf(math), at("2026-10-12", "07:45"), leadMinutes = 15)
        assertNotNull(at15Min.active)
        assertEquals(CourseIslandPhase.UPCOMING, at15Min.active!!.phase)
        assertEquals(15 * 60_000L, at15Min.active!!.remainingToStartMillis)
        assertEquals(0L, at15Min.active!!.elapsedMillis)
        assertEquals("15分后", CourseIslandTimeline.shortChipText(at15Min.active!!))
        assertEquals("15分", CourseIslandTimeline.formatHeroTimer(at15Min.active!!))
        assertEquals("A101 · 08:00 上课", CourseIslandTimeline.formatArtist(at15Min.active!!))
        assertEquals("还有 15 分钟上课 · A101", CourseIslandTimeline.formatLegacyArtist(at15Min.active!!))
        assertFalse(CourseIslandTimeline.isEndingSoon(at15Min.active!!))

        val at30Sec = CourseIslandTimeline.resolve(listOf(math), at("2026-10-12", "07:59", 30), leadMinutes = 15)
        assertEquals(CourseIslandPhase.UPCOMING, at30Sec.active!!.phase)
        assertEquals("00:30", CourseIslandTimeline.shortChipText(at30Sec.active!!))
        assertEquals("00:30", CourseIslandTimeline.formatHeroTimer(at30Sec.active!!))
        assertEquals("A101 · 08:00 上课", CourseIslandTimeline.formatArtist(at30Sec.active!!))
        assertEquals("即将上课 · A101", CourseIslandTimeline.formatLegacyArtist(at30Sec.active!!))

        val noRoomActive = CourseIslandTimeline.resolve(listOf(noRoom), at("2026-10-12", "07:45"), leadMinutes = 15).active!!
        assertEquals("08:00–09:40 上课", CourseIslandTimeline.formatArtist(noRoomActive))
        assertEquals("15分", CourseIslandTimeline.formatHeroTimer(noRoomActive))
        assertEquals("还有 15 分钟上课 · 08:00", CourseIslandTimeline.formatLegacyArtist(noRoomActive))
    }

    @Test
    fun duringClassReturnsInClassProgressAndRangeArtist() {
        val pharma = entry("药理学", "B203", "2026-10-12", "08:00", "09:40")
        val now = at("2026-10-12", "08:25")

        val decision = CourseIslandTimeline.resolve(listOf(pharma), now, leadMinutes = 15)
        val active = decision.active
        assertNotNull(active)
        assertEquals(CourseIslandPhase.IN_CLASS, active!!.phase)
        assertEquals(25 * 60_000L, active.elapsedMillis)
        assertEquals(100 * 60_000L, active.entry.durationMillis)
        assertEquals(at("2026-10-12", "09:40"), active.nextTransitionMillis)
        assertEquals("1h15m", CourseIslandTimeline.shortChipText(active))
        assertEquals("1h15", CourseIslandTimeline.formatHeroTimer(active))
        assertEquals("B203 · 08:00–09:40", CourseIslandTimeline.formatArtist(active))
        assertEquals("上课中 · B203 · 08:00–09:40", CourseIslandTimeline.formatLegacyArtist(active))
        assertFalse(CourseIslandTimeline.isEndingSoon(active))
        assertTrue(CourseIslandTimeline.hasMidBreakPoint(pharma))
        assertNull(decision.nextWakeMillis)

        // Long 100-minute class at start never overflows into 6-char "100:00".
        val atStart = CourseIslandTimeline.resolve(listOf(pharma), at("2026-10-12", "08:00"), leadMinutes = 15).active!!
        assertEquals("1h40m", CourseIslandTimeline.shortChipText(atStart))
        assertEquals("1h40", CourseIslandTimeline.formatHeroTimer(atStart))
        assertEquals(60_050L, CourseIslandTimeline.liveUpdateRefreshDelayMillis(atStart, at("2026-10-12", "08:00")))

        // Final 5 minutes activates ending-soon styling.
        val at4MinLeft = CourseIslandTimeline.resolve(listOf(pharma), at("2026-10-12", "09:36"), leadMinutes = 15).active!!
        assertTrue(CourseIslandTimeline.isEndingSoon(at4MinLeft))

        // Final 60 seconds switches cleanly to 1s MM:SS cadence.
        val final45Sec = CourseIslandTimeline.resolve(listOf(pharma), at("2026-10-12", "09:39", 15), leadMinutes = 15).active!!
        assertEquals("00:45", CourseIslandTimeline.shortChipText(final45Sec))
        assertEquals("00:45", CourseIslandTimeline.formatHeroTimer(final45Sec))
        assertEquals("B203 · 08:00–09:40", CourseIslandTimeline.formatArtist(final45Sec))
        assertTrue(CourseIslandTimeline.isEndingSoon(final45Sec))
        assertEquals(1_050L, CourseIslandTimeline.liveUpdateRefreshDelayMillis(final45Sec, at("2026-10-12", "09:39", 15)))

        // Single-period 45-minute class does not show a mid-class break marker.
        val shortClass = entry("形势与政策", "A102", "2026-10-12", "18:30", "19:15")
        assertFalse(CourseIslandTimeline.hasMidBreakPoint(shortClass))
    }

    @Test
    fun afterClassEndedReturnsNoActiveAndSchedulesNextCourseWake() {
        val morning = entry("药理学", "A101", "2026-10-12", "08:00", "09:40")
        val afternoon = entry("药物化学", "C305", "2026-10-12", "14:00", "15:40")
        val endTime = at("2026-10-12", "09:40")

        assertEquals(CourseIslandPhase.ENDED, CourseIslandTimeline.phaseOf(morning, endTime, leadMinutes = 30))

        val decision = CourseIslandTimeline.resolve(listOf(morning, afternoon), endTime, leadMinutes = 30)
        assertNull(decision.active)
        assertEquals(at("2026-10-12", "13:30"), decision.nextWakeMillis)
    }

    @Test
    fun backToBackClassesStayOnCurrentThenHandOffAtEnd() {
        val first = entry("药理学", "A101", "2026-10-12", "08:00", "09:40")
        val second = entry("有机化学", "A202", "2026-10-12", "10:00", "11:40")

        // At 09:35 second class is already within its 30m lead window, but first class is still in progress.
        val duringFirst = CourseIslandTimeline.resolve(listOf(first, second), at("2026-10-12", "09:35"), leadMinutes = 30)
        assertEquals(first.id, duringFirst.active!!.entry.id)
        assertEquals(CourseIslandPhase.IN_CLASS, duringFirst.active!!.phase)
        assertEquals(at("2026-10-12", "09:40"), duringFirst.nextWakeMillis)

        // At 09:40 first class ends and island immediately transitions to second class countdown.
        val atHandOff = CourseIslandTimeline.resolve(listOf(first, second), at("2026-10-12", "09:40"), leadMinutes = 30)
        assertEquals(second.id, atHandOff.active!!.entry.id)
        assertEquals(CourseIslandPhase.UPCOMING, atHandOff.active!!.phase)
        assertEquals("20分后", CourseIslandTimeline.shortChipText(atHandOff.active!!))
        assertEquals("A202 · 10:00 上课", CourseIslandTimeline.formatArtist(atHandOff.active!!))
    }

    @Test
    fun manualDismissSuppressesCurrentCourseWithoutBlockingNextCourse() {
        val first = entry("药理学", "A101", "2026-10-12", "08:00", "09:40")
        val second = entry("有机化学", "A202", "2026-10-12", "10:00", "11:40")
        val dismissed = setOf(first.id)

        // Still inside first class at 08:30 -> must NOT reopen first class; alarm armed for second class at 09:30.
        val afterDismiss = CourseIslandTimeline.resolve(listOf(first, second), at("2026-10-12", "08:30"), leadMinutes = 30, dismissedIds = dismissed)
        assertNull(afterDismiss.active)
        assertEquals(at("2026-10-12", "09:30"), afterDismiss.nextWakeMillis)

        // At 09:30 second class enters its lead window and activates normally despite first being dismissed.
        val nextWindow = CourseIslandTimeline.resolve(listOf(first, second), at("2026-10-12", "09:30"), leadMinutes = 30, dismissedIds = dismissed)
        assertNotNull(nextWindow.active)
        assertEquals(second.id, nextWindow.active!!.entry.id)
        assertEquals(CourseIslandPhase.UPCOMING, nextWindow.active!!.phase)
    }

    @Test
    fun titleTruncationPreviewEntryAndRefreshDelay() {
        assertEquals("药理学", CourseIslandTimeline.truncateTitle("  药理学  "))
        assertEquals("临床药物代谢动力学与合理用…", CourseIslandTimeline.truncateTitle("临床药物代谢动力学与合理用药实践", maxChars = 14))

        val now = at("2026-10-12", "10:15")
        val preview = CourseIslandTimeline.previewEntry(now)
        assertTrue(preview.isPreview)
        assertEquals(CourseIslandTimeline.PREVIEW_DURATION_MS, preview.durationMillis)
        val previewDecision = CourseIslandTimeline.resolve(listOf(preview), now + 5_000L, leadMinutes = 15)
        assertEquals(CourseIslandPhase.IN_CLASS, previewDecision.active!!.phase)
        assertEquals("00:25", CourseIslandTimeline.shortChipText(previewDecision.active!!))
        assertEquals("00:25", CourseIslandTimeline.formatHeroTimer(previewDecision.active!!))
        assertEquals("A101 · 30秒预览", CourseIslandTimeline.formatArtist(previewDecision.active!!))
        assertEquals("上课中 · A101 · 30秒预览", CourseIslandTimeline.formatLegacyArtist(previewDecision.active!!))
        assertFalse(CourseIslandTimeline.isEndingSoon(previewDecision.active!!))
        assertFalse(CourseIslandTimeline.hasMidBreakPoint(preview))
        assertEquals(1_050L, CourseIslandTimeline.liveUpdateRefreshDelayMillis(previewDecision.active!!, now + 5_000L))
        assertEquals(25_050L, CourseIslandTimeline.nextRefreshDelayMillis(previewDecision.active!!, now + 5_000L))

        val math = entry("高等数学", "A101", "2026-10-12", "08:00", "09:40")
        val upcomingAt14m35s = CourseIslandTimeline.resolve(listOf(math), at("2026-10-12", "07:45", 25), leadMinutes = 15).active!!
        assertEquals(35_050L, CourseIslandTimeline.nextRefreshDelayMillis(upcomingAt14m35s, at("2026-10-12", "07:45", 25)))
    }

    @Test
    fun timedAgendaExpandsDefaultsTo45MinutesAndFiltersNonTimedOrDone() {
        val items = listOf(
            AgendaItem(
                id = "a1",
                kind = AgendaKind.Event,
                title = "组会",
                date = "2026-10-12",
                start = "14:00",
                end = "15:30",
                location = "@药学楼",
            ),
            AgendaItem(
                id = "a2",
                kind = AgendaKind.Event,
                title = "交实验报告",
                date = "2026-10-12",
                start = "16:00",
                end = "",
            ),
            // All-day event, undated to-do, and completed event must be skipped.
            AgendaItem(id = "allday", kind = AgendaKind.Event, title = "运动会", date = "2026-10-12", start = ""),
            AgendaItem(id = "undated", kind = AgendaKind.Todo, title = "买实验服", date = "", start = ""),
            AgendaItem(id = "done", kind = AgendaKind.Event, title = "已完成", date = "2026-10-12", start = "11:00", done = true),
            // Repeating daily item with 2026-10-12 already ticked off.
            AgendaItem(
                id = "rep",
                kind = AgendaKind.Event,
                title = "晚间跑步",
                date = "2026-10-12",
                start = "19:00",
                end = "19:40",
                repeat = AgendaRepeat.Daily,
                doneDates = listOf("2026-10-12"),
            ),
        )

        val entries = CourseIslandTimeline.entriesFromAgenda(items, at("2026-10-12", "09:00"), daysAhead = 1)
        assertEquals(3, entries.size)

        val meeting = entries.first { it.id == "agenda|a1|2026-10-12" }
        assertEquals(CourseIslandKind.AGENDA, meeting.kind)
        assertEquals("药学楼", meeting.location)
        assertEquals(at("2026-10-12", "15:30"), meeting.endMillis)
        assertFalse(CourseIslandTimeline.hasMidBreakPoint(meeting))

        val report = entries.first { it.id == "agenda|a2|2026-10-12" }
        assertEquals("16:45", report.endText)
        assertEquals(at("2026-10-12", "16:45"), report.endMillis)

        // Daily repeat skipped today (doneDates) and included tomorrow.
        assertTrue(entries.none { it.id == "agenda|rep|2026-10-12" })
        assertTrue(entries.any { it.id == "agenda|rep|2026-10-13" })

        val upcoming = CourseIslandTimeline.resolve(listOf(meeting), at("2026-10-12", "13:45"), leadMinutes = 15).active!!
        assertEquals("药学楼 · 14:00 开始", CourseIslandTimeline.formatArtist(upcoming))
        assertEquals("还有 15 分钟开始 · 药学楼", CourseIslandTimeline.formatLegacyArtist(upcoming))
    }

    @Test
    fun courseTakesPriorityOverOverlappingAgendaThenHandsOffAtEnd() {
        val course = entry("药理学", "A101", "2026-10-12", "08:00", "09:40", kind = CourseIslandKind.COURSE)
        val agenda = entry("竞赛答辩", "报告厅", "2026-10-12", "08:00", "10:30", kind = CourseIslandKind.AGENDA)

        val duringOverlap = CourseIslandTimeline.resolve(listOf(agenda, course), at("2026-10-12", "08:30"), leadMinutes = 15)
        assertEquals(course.id, duringOverlap.active!!.entry.id)
        assertEquals(at("2026-10-12", "09:40"), duringOverlap.nextWakeMillis)

        val afterCourseEnds = CourseIslandTimeline.resolve(listOf(agenda, course), at("2026-10-12", "09:40"), leadMinutes = 15)
        assertEquals(agenda.id, afterCourseEnds.active!!.entry.id)
        assertEquals(CourseIslandPhase.IN_CLASS, afterCourseEnds.active!!.phase)
        assertEquals("报告厅 · 08:00–10:30", CourseIslandTimeline.formatArtist(afterCourseEnds.active!!))
    }

    @Test
    fun leadOptionsNormalizeAndMeetingStripsBuildingPrefix() {
        assertEquals(15, CourseIslandTimeline.normalizeLeadMinutes(15))
        assertEquals(30, CourseIslandTimeline.normalizeLeadMinutes(30))
        assertEquals(45, CourseIslandTimeline.normalizeLeadMinutes(45))
        assertEquals(60, CourseIslandTimeline.normalizeLeadMinutes(60))
        assertEquals(15, CourseIslandTimeline.normalizeLeadMinutes(99))

        val meeting = ScheduleMeeting(
            semester = "2026-2027-1",
            week = 6,
            day = 1,
            date = "2026-10-12",
            start = "08:00",
            end = "09:40",
            startSlot = 1,
            endSlot = 2,
            course = ScheduleCourse(name = "生物化学", location = "教学楼A101"),
        )
        val converted = CourseIslandTimeline.entryFromMeeting(meeting)
        assertNotNull(converted)
        assertEquals("A101", converted!!.location)
        assertEquals("生物化学", converted.courseName)
    }

    @Test
    fun parsesLocalRecordJsonIncludingNullLocation() {
        val record = JSONObject()
            .put("semester", "2026-2027-1")
            .put(
                "days",
                JSONArray().put(
                    JSONObject()
                        .put("date", "2026-10-12")
                        .put(
                            "courses",
                            JSONArray()
                                .put(
                                    JSONObject()
                                        .put("name", "药理学")
                                        .put("location", "教学楼A101")
                                        .put("startTime", "08:00")
                                        .put("endTime", "09:40"),
                                )
                                .put(
                                    JSONObject()
                                        .put("name", "大学体育")
                                        .put("location", JSONObject.NULL)
                                        .put("startTime", "14:00")
                                        .put("endTime", "15:40"),
                                ),
                        ),
                ),
            )

        val entries = CourseIslandTimeline.entriesFromLocalRecord(record)
        assertEquals(2, entries.size)
        assertEquals("A101", entries[0].location)
        assertEquals("", entries[1].location)
        assertEquals(at("2026-10-12", "14:00"), entries[1].startMillis)
    }

    @Test
    fun entriesFromStoreIgnoresPastSemesterSoRunningTermIsNotClobbered() = runTest {
        val now = at("2026-10-12", "08:30")
        val pastSnapshot = JSONObject()
            .put("version", 1)
            .put("completeSemester", true)
            .put("fetchedAt", now)
            .put(
                "data",
                JSONObject()
                    .put("currentSemester", "2025-2026-2")
                    .put("currentWeek", "1")
                    .put(
                        "semesters",
                        JSONArray()
                            .put(JSONObject().put("value", "2026-2027-1").put("label", "2026-2027-1").put("current", true))
                            .put(JSONObject().put("value", "2025-2026-2").put("label", "2025-2026-2").put("current", false)),
                    )
                    .put("weeks", JSONArray().put(JSONObject().put("value", "1").put("label", "第1周").put("current", true)))
                    .put(
                        "cells",
                        JSONArray().put(
                            JSONObject()
                                .put("day", 1)
                                .put("bigSlot", 1)
                                .put(
                                    "courses",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("name", "上学期课程")
                                            .put("startSlot", 1)
                                            .put("endSlot", 2)
                                            .put("weeks", "1周")
                                            .put("weekList", JSONArray().put(1)),
                                    ),
                                ),
                        ),
                    ),
            )
            .put(
                "calendar",
                JSONObject()
                    .put("currentSemester", "2025-2026-2")
                    .put("currentWeek", 1)
                    .put(
                        "weeks",
                        JSONArray().put(
                            JSONObject()
                                .put("week", 1)
                                .put("days", JSONArray(listOf("2026-03-02", "2026-03-03", "2026-03-04", "2026-03-05", "2026-03-06", "2026-03-07", "2026-03-08"))),
                        ),
                    ),
            )
            .put("auth", JSONObject().put("authenticated", true).put("account", "acct-a"))
            .toString()

        val store = ScheduleStore(this).apply {
            loader = { pastSnapshot }
            markBridgeReady()
        }
        assertTrue(CourseIslandTimeline.entriesFromStore(store).isEmpty())
    }
}

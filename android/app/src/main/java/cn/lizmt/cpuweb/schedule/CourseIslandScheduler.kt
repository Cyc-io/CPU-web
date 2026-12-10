package cn.lizmt.cpuweb.schedule

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import cn.lizmt.cpuweb.schedule.agenda.AgendaItem
import org.json.JSONObject
import java.time.Instant
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

enum class CourseIslandKind {
    COURSE,
    AGENDA,
}

/** One dated class or timed agenda occurrence normalized for the island capsule. */
data class CourseIslandEntry(
    val id: String,
    val courseName: String,
    val location: String,
    val startText: String,
    val endText: String,
    val startMillis: Long,
    val endMillis: Long,
    val isPreview: Boolean = false,
    val kind: CourseIslandKind = CourseIslandKind.COURSE,
) {
    val durationMillis: Long get() = (endMillis - startMillis).coerceAtLeast(1_000L)
}

enum class CourseIslandPhase {
    UPCOMING,
    IN_CLASS,
    ENDED,
}

data class CourseIslandActive(
    val entry: CourseIslandEntry,
    val phase: CourseIslandPhase,
    val remainingToStartMillis: Long,
    val elapsedMillis: Long,
    val nextTransitionMillis: Long,
)

data class CourseIslandDecision(
    val active: CourseIslandActive?,
    val nextWakeMillis: Long?,
)

/**
 * Pure Kotlin timeline calculator for 上课实况 so every state transition
 * (课前 / 上课中 / 已下课 / 日程 / 手动关闭防重拉) can be verified in fast unit tests.
 */
object CourseIslandTimeline {
    val BEIJING_ZONE: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")
    val LEAD_OPTIONS: List<Int> = listOf(15, 30, 45, 60)
    const val DEFAULT_LEAD_MINUTES = 15
    const val MAX_TITLE_LENGTH = 14
    const val PREVIEW_DURATION_MS = 30_000L
    const val ENDING_SOON_THRESHOLD_MS = 5 * 60_000L
    const val MID_BREAK_MIN_DURATION_MS = 80 * 60_000L
    const val DEFAULT_AGENDA_DURATION_MS = 45 * 60_000L

    fun normalizeLeadMinutes(minutes: Int): Int =
        if (minutes in LEAD_OPTIONS) minutes else DEFAULT_LEAD_MINUTES

    fun entryId(date: String, startText: String, endText: String, courseName: String): String =
        "$date|$startText-$endText|${courseName.trim()}"

    fun agendaEntryId(itemId: String, date: String): String =
        "agenda|$itemId|$date"

    /** Evaluates a single entry's phase at [nowMillis], or null if before its lead window / invalid. */
    fun phaseOf(entry: CourseIslandEntry, nowMillis: Long, leadMinutes: Int): CourseIslandPhase? {
        if (entry.endMillis <= entry.startMillis) return null
        if (nowMillis >= entry.endMillis) return CourseIslandPhase.ENDED
        if (nowMillis >= entry.startMillis) return CourseIslandPhase.IN_CLASS
        val leadMs = leadMinutes.coerceAtLeast(1) * 60_000L
        return if (nowMillis >= entry.startMillis - leadMs) CourseIslandPhase.UPCOMING else null
    }

    /**
     * Picks the single course or timed agenda that should occupy the island at [nowMillis]
     * and computes the next AlarmManager wake timestamp for future windows.
     * In-progress items win over upcoming ones; when a course and an agenda overlap,
     * the course takes priority and hands off to the agenda once class ends.
     */
    fun resolve(
        entries: List<CourseIslandEntry>,
        nowMillis: Long,
        leadMinutes: Int,
        dismissedIds: Set<String> = emptySet(),
    ): CourseIslandDecision {
        val leadMs = leadMinutes.coerceAtLeast(1) * 60_000L
        val eligible = entries
            .filter { it.endMillis > it.startMillis && it.endMillis > nowMillis && it.id !in dismissedIds }
            .sortedWith(
                compareBy<CourseIslandEntry>(
                    { it.startMillis },
                    { if (it.kind == CourseIslandKind.COURSE) 0 else 1 },
                    { it.endMillis },
                    { it.courseName },
                ),
            )

        val inClass = eligible
            .filter { it.startMillis <= nowMillis && nowMillis < it.endMillis }
            .minWithOrNull(
                compareBy<CourseIslandEntry>(
                    { if (it.kind == CourseIslandKind.COURSE) 0 else 1 },
                    { it.startMillis },
                    { it.endMillis },
                    { it.courseName },
                ),
            )
        val upcoming = if (inClass == null) {
            eligible.firstOrNull { nowMillis < it.startMillis && it.startMillis - nowMillis <= leadMs }
        } else {
            null
        }

        val active = when {
            inClass != null -> CourseIslandActive(
                entry = inClass,
                phase = CourseIslandPhase.IN_CLASS,
                remainingToStartMillis = 0L,
                elapsedMillis = (nowMillis - inClass.startMillis).coerceIn(0L, inClass.durationMillis),
                nextTransitionMillis = inClass.endMillis,
            )
            upcoming != null -> CourseIslandActive(
                entry = upcoming,
                phase = CourseIslandPhase.UPCOMING,
                remainingToStartMillis = (upcoming.startMillis - nowMillis).coerceAtLeast(0L),
                elapsedMillis = 0L,
                nextTransitionMillis = upcoming.startMillis,
            )
            else -> null
        }

        val activeId = active?.entry?.id
        val floorWake = active?.entry?.endMillis ?: Long.MIN_VALUE
        val nextWakeMillis = eligible
            .asSequence()
            .filter { it.id != activeId }
            .map { maxOf(it.startMillis - leadMs, floorWake) }
            .filter { it > nowMillis }
            .minOrNull()

        return CourseIslandDecision(active = active, nextWakeMillis = nextWakeMillis)
    }

    /**
     * Delay until the next UI/state refresh for MediaStyle (system interpolates
     * playback progress smoothly at speed 1f without waking the CPU).
     */
    fun nextRefreshDelayMillis(active: CourseIslandActive, nowMillis: Long): Long = when (active.phase) {
        CourseIslandPhase.UPCOMING -> {
            val remaining = (active.entry.startMillis - nowMillis).coerceAtLeast(0L)
            if (remaining == 0L) {
                0L
            } else {
                val remainder = remaining % 60_000L
                val step = if (remainder == 0L) 60_000L else remainder
                minOf(step, remaining) + 50L
            }
        }
        CourseIslandPhase.IN_CLASS -> {
            (active.entry.endMillis - nowMillis).coerceAtLeast(0L) + 50L
        }
        CourseIslandPhase.ENDED -> 0L
    }

    /** Remaining milliseconds until the current phase transitions (start for UPCOMING, end for IN_CLASS). */
    fun remainingMillisOf(active: CourseIslandActive): Long = when (active.phase) {
        CourseIslandPhase.UPCOMING -> active.remainingToStartMillis.coerceAtLeast(0L)
        CourseIslandPhase.IN_CLASS -> (active.entry.durationMillis - active.elapsedMillis).coerceAtLeast(0L)
        CourseIslandPhase.ENDED -> 0L
    }

    /** True only during the 30s preview or the final 60 seconds, avoiding continuous 1s notification spam. */
    fun usesSecondPrecision(active: CourseIslandActive): Boolean =
        active.phase != CourseIslandPhase.ENDED &&
            (active.entry.isPreview || remainingMillisOf(active) <= 60_000L)

    /** True during the final 5 minutes of a real class or agenda so the UI can shift to an "almost done" tone. */
    fun isEndingSoon(active: CourseIslandActive): Boolean =
        active.phase == CourseIslandPhase.IN_CLASS &&
            !active.entry.isPreview &&
            remainingMillisOf(active) in 1L..ENDING_SOON_THRESHOLD_MS

    /** True for double-period classes (>= 80 min) where a midpoint marker hints at the mid-class break. */
    fun hasMidBreakPoint(entry: CourseIslandEntry): Boolean =
        entry.kind == CourseIslandKind.COURSE &&
            !entry.isPreview &&
            entry.durationMillis >= MID_BREAK_MIN_DURATION_MS

    /**
     * Refresh cadence for Android 16 Live Updates ProgressStyle:
     * - 1s cadence during the 30s preview or the final 60 seconds before start/end
     * - 1m boundary cadence otherwise (with a 50ms cushion to prevent double ticks
     *   and avoid Android NotificationManagerService rate-limit throttling).
     */
    fun liveUpdateRefreshDelayMillis(active: CourseIslandActive, nowMillis: Long): Long {
        val remaining = when (active.phase) {
            CourseIslandPhase.UPCOMING -> (active.entry.startMillis - nowMillis).coerceAtLeast(0L)
            CourseIslandPhase.IN_CLASS -> (active.entry.endMillis - nowMillis).coerceAtLeast(0L)
            CourseIslandPhase.ENDED -> 0L
        }
        if (remaining == 0L) return 0L
        if (active.entry.isPreview || remaining <= 60_000L) {
            val mod = remaining % 1_000L
            val step = if (mod == 0L) 1_000L else mod
            return minOf(step, remaining) + 50L
        }
        val distToFinalMinute = remaining - 60_000L
        val mod = remaining % 60_000L
        val step = if (mod == 0L) 60_000L else mod
        return minOf(step, distToFinalMinute) + 50L
    }

    /** Compact tabular countdown for the right-aligned transparent timer (never overflows >=100m). */
    fun formatHeroTimer(active: CourseIslandActive): String {
        if (active.phase == CourseIslandPhase.ENDED) return "00:00"
        val remaining = remainingMillisOf(active)
        if (usesSecondPrecision(active)) {
            val totalSeconds = ((remaining + 999L) / 1_000L).coerceAtLeast(0L)
            return String.format(Locale.US, "%02d:%02d", totalSeconds / 60L, totalSeconds % 60L)
        }
        val remMinutes = ((remaining + 59_999L) / 60_000L).coerceAtLeast(1L)
        if (remMinutes < 60L) return "${remMinutes}分"
        val hours = remMinutes / 60L
        val mins = remMinutes % 60L
        return if (mins == 0L) "${hours}小时" else String.format(Locale.US, "%dh%02d", hours, mins)
    }

    /** Short critical text (<= 7 chars) for Android 16 status-bar chips and HyperOS bigIslandArea. */
    fun shortChipText(active: CourseIslandActive): String {
        if (active.phase == CourseIslandPhase.ENDED) {
            return if (active.entry.kind == CourseIslandKind.AGENDA) "已结束" else "已下课"
        }
        val remaining = remainingMillisOf(active)
        if (usesSecondPrecision(active)) {
            val totalSeconds = ((remaining + 999L) / 1_000L).coerceAtLeast(0L)
            return String.format(Locale.US, "%02d:%02d", totalSeconds / 60L, totalSeconds % 60L)
        }
        val remMinutes = ((remaining + 59_999L) / 60_000L).coerceAtLeast(1L)
        val raw = when (active.phase) {
            CourseIslandPhase.UPCOMING -> {
                if (remMinutes < 60L) "${remMinutes}分后"
                else if (remMinutes % 60L == 0L) "${remMinutes / 60L}小时后"
                else "${remMinutes / 60L}h${remMinutes % 60L}m"
            }
            CourseIslandPhase.IN_CLASS -> {
                if (remMinutes < 60L) "剩${remMinutes}分"
                else if (remMinutes % 60L == 0L) "剩${remMinutes / 60L}小时"
                else "${remMinutes / 60L}h${remMinutes % 60L}m"
            }
            CourseIslandPhase.ENDED -> if (active.entry.kind == CourseIslandKind.AGENDA) "已结束" else "已下课"
        }
        return if (raw.length <= 7) raw else raw.take(7)
    }

    /** Truncates long course or agenda titles so OEM status-bar capsules stay readable. */
    fun truncateTitle(raw: String, maxChars: Int = MAX_TITLE_LENGTH): String {
        val cleaned = raw.trim().replace(Regex("\\s+"), " ")
        if (cleaned.isEmpty()) return "课程"
        val limit = maxChars.coerceAtLeast(2)
        return if (cleaned.length <= limit) cleaned else cleaned.take(limit - 1) + "…"
    }

    /**
     * Formats a clean secondary line ("A101 · 08:00–09:40") without duplicating
     * the live countdown shown on the right.
     */
    fun formatArtist(active: CourseIslandActive): String {
        val room = active.entry.location.trim()
        if (active.entry.isPreview) {
            return if (room.isNotEmpty()) "$room · 30秒预览" else "30秒预览"
        }
        val range = "${active.entry.startText}–${active.entry.endText}"
        val isAgenda = active.entry.kind == CourseIslandKind.AGENDA
        return when (active.phase) {
            CourseIslandPhase.UPCOMING -> {
                val startWord = if (isAgenda) "开始" else "上课"
                if (room.isNotEmpty()) "$room · ${active.entry.startText} $startWord" else "$range $startWord"
            }
            CourseIslandPhase.IN_CLASS -> {
                val activeWord = if (isAgenda) "进行中" else "上课中"
                if (room.isNotEmpty()) "$room · $range" else "$activeWord · $range"
            }
            CourseIslandPhase.ENDED -> {
                val endedWord = if (isAgenda) "已结束" else "已下课"
                if (room.isNotEmpty()) "$endedWord · $room" else endedWord
            }
        }
    }

    /**
     * Secondary line for Android 15 and below (MediaStyle): stays time-range based during
     * IN_CLASS so text never freezes while the system advances the playback progress bar natively.
     */
    fun formatLegacyArtist(active: CourseIslandActive): String {
        val room = active.entry.location.trim()
        if (active.entry.isPreview) {
            return if (room.isNotEmpty()) "上课中 · $room · 30秒预览" else "上课中 · 30秒预览"
        }
        val isAgenda = active.entry.kind == CourseIslandKind.AGENDA
        return when (active.phase) {
            CourseIslandPhase.UPCOMING -> {
                val remaining = remainingMillisOf(active)
                val startWord = if (isAgenda) "开始" else "上课"
                val leadText = if (remaining <= 60_000L) {
                    "即将$startWord"
                } else {
                    val minutes = ((remaining + 59_999L) / 60_000L).coerceAtLeast(1L)
                    "还有 ${minutes} 分钟$startWord"
                }
                if (room.isNotEmpty()) "$leadText · $room" else "$leadText · ${active.entry.startText}"
            }
            CourseIslandPhase.IN_CLASS -> {
                val activeWord = if (isAgenda) "进行中" else "上课中"
                val range = "${active.entry.startText}–${active.entry.endText}"
                if (room.isNotEmpty()) "$activeWord · $room · $range" else "$activeWord · $range"
            }
            CourseIslandPhase.ENDED -> {
                val endedWord = if (isAgenda) "已结束" else "已下课"
                if (room.isNotEmpty()) "$endedWord · $room" else endedWord
            }
        }
    }

    fun previewEntry(nowMillis: Long, zone: TimeZone = BEIJING_ZONE): CourseIslandEntry {
        val endMillis = nowMillis + PREVIEW_DURATION_MS
        return CourseIslandEntry(
            id = "preview|$nowMillis",
            courseName = "药理学（预览）",
            location = "A101",
            startText = formatClock(nowMillis, zone),
            endText = formatClock(endMillis, zone),
            startMillis = nowMillis,
            endMillis = endMillis,
            isPreview = true,
            kind = CourseIslandKind.COURSE,
        )
    }

    fun dateTimeMillis(date: String, time: String, zone: TimeZone = BEIJING_ZONE): Long? {
        val minutes = OverlayTiming.minutes(time) ?: return null
        val calendar = if (zone.id == BEIJING_ZONE.id) {
            OccurrenceRules.calendar(date)
        } else {
            val parts = date.split('-').mapNotNull { it.toIntOrNull() }
            if (parts.size != 3) null else GregorianCalendar(zone, Locale.US).apply {
                clear()
                isLenient = false
                set(parts[0], parts[1] - 1, parts[2], 12, 0)
            }.takeIf { runCatching { it.timeInMillis }.isSuccess }
        } ?: return null
        calendar.set(Calendar.HOUR_OF_DAY, minutes / 60)
        calendar.set(Calendar.MINUTE, minutes % 60)
        calendar.set(Calendar.SECOND, 0)
        calendar.set(Calendar.MILLISECOND, 0)
        return calendar.timeInMillis
    }

    fun entryFromMeeting(meeting: ScheduleMeeting, zone: TimeZone = BEIJING_ZONE): CourseIslandEntry? {
        val startMs = dateTimeMillis(meeting.date, meeting.start, zone) ?: return null
        val endMs = dateTimeMillis(meeting.date, meeting.end, zone) ?: return null
        if (endMs <= startMs) return null
        val name = meeting.course.name.trim().ifEmpty { return null }
        val room = ScheduleStyleTime.location(meeting.course.location).orEmpty()
        return CourseIslandEntry(
            id = entryId(meeting.date, meeting.start, meeting.end, name),
            courseName = name,
            location = room,
            startText = meeting.start,
            endText = meeting.end,
            startMillis = startMs,
            endMillis = endMs,
            kind = CourseIslandKind.COURSE,
        )
    }

    /**
     * Expands timed, non-completed personal agenda items (including repeating ones)
     * over the upcoming [daysAhead] days into island timeline entries.
     * All-day events and undated to-dos are excluded so they never hog the status bar.
     */
    fun entriesFromAgenda(
        items: List<AgendaItem>,
        nowMillis: Long,
        daysAhead: Int = 7,
        zone: TimeZone = BEIJING_ZONE,
    ): List<CourseIslandEntry> {
        if (items.isEmpty()) return emptyList()
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone.toZoneId()).toLocalDate()
        val entries = mutableListOf<CourseIslandEntry>()
        val seen = mutableSetOf<String>()
        for (offset in 0L..daysAhead.coerceAtLeast(0).toLong()) {
            val day = today.plusDays(offset)
            val dateStr = day.toString()
            for (item in items) {
                if (!item.dated || !item.timed) continue
                if (!item.occursOn(day) || item.isDoneOn(dateStr)) continue
                val startMs = dateTimeMillis(dateStr, item.start, zone) ?: continue
                val parsedEndMs = item.end.takeIf { it.isNotEmpty() }?.let { dateTimeMillis(dateStr, it, zone) }
                val hasValidEnd = parsedEndMs != null && parsedEndMs > startMs
                val endMs = if (hasValidEnd) parsedEndMs!! else startMs + DEFAULT_AGENDA_DURATION_MS
                val endText = if (hasValidEnd) item.end else formatClock(endMs, zone)
                val id = agendaEntryId(item.id.ifEmpty { "${item.title}|${item.start}" }, dateStr)
                if (!seen.add(id)) continue
                entries += CourseIslandEntry(
                    id = id,
                    courseName = item.title.trim().ifEmpty { "日程" },
                    location = ScheduleStyleTime.location(item.location).orEmpty(),
                    startText = item.start,
                    endText = endText,
                    startMillis = startMs,
                    endMillis = endMs,
                    kind = CourseIslandKind.AGENDA,
                )
            }
        }
        return entries
    }

    /** Builds dated entries from the in-memory [ScheduleStore] (reusing [ScheduleMeetings] & [OccurrenceRules]). */
    fun entriesFromStore(store: ScheduleStore, zone: TimeZone = BEIJING_ZONE): List<CourseIslandEntry> {
        val snapshot = store.completeSnapshot()?.takeIf { store.selectedSemester == store.currentSemesterValue() }
        if (snapshot != null) {
            val cancelledKeysByDate = store.occurrenceChanges
                .orEmpty()
                .filter { it.cancelled }
                .groupBy({ it.date }, { it.key })
                .mapValues { it.value.toSet() }
            val entries = ScheduleMeetings.make(snapshot)
                .filter { meeting ->
                    val cancelled = cancelledKeysByDate[meeting.date] ?: return@filter true
                    val courseKeys = meeting.course.editKeys.ifEmpty {
                        listOf(OccurrenceRules.editKey(meeting.day, (meeting.startSlot + 1) / 2, meeting.course))
                    }
                    courseKeys.none { it in cancelled }
                }
                .mapNotNull { entryFromMeeting(it, zone) }
                .distinctBy { it.id }
            if (entries.isNotEmpty()) return entries
        }
        return entriesFromLocalRecord(store.widgetLocalRecord(), zone)
    }

    /** Parses the persisted local day schedule (`ScheduleWidgetLocalDays`) for background alarm wakeups. */
    fun entriesFromLocalRecord(record: JSONObject?, zone: TimeZone = BEIJING_ZONE): List<CourseIslandEntry> {
        val days = record?.optJSONArray("days") ?: return emptyList()
        val entries = mutableListOf<CourseIslandEntry>()
        val seen = mutableSetOf<String>()
        for (dayIndex in 0 until days.length()) {
            val day = days.optJSONObject(dayIndex) ?: continue
            val date = day.optString("date", "").trim()
            if (date.length != 10) continue
            val courses = day.optJSONArray("courses") ?: continue
            for (courseIndex in 0 until courses.length()) {
                val course = courses.optJSONObject(courseIndex) ?: continue
                val name = course.optString("name", "").trim()
                val startText = course.optString("startTime", "").trim()
                val endText = course.optString("endTime", "").trim()
                if (name.isEmpty() || startText.isEmpty() || endText.isEmpty()) continue
                val startMs = dateTimeMillis(date, startText, zone) ?: continue
                val endMs = dateTimeMillis(date, endText, zone) ?: continue
                if (endMs <= startMs) continue
                val id = entryId(date, startText, endText, name)
                if (!seen.add(id)) continue
                val rawLocation = if (course.isNull("location")) "" else course.optString("location", "")
                val room = ScheduleStyleTime.location(rawLocation).orEmpty()
                entries += CourseIslandEntry(
                    id = id,
                    courseName = name,
                    location = room,
                    startText = startText,
                    endText = endText,
                    startMillis = startMs,
                    endMillis = endMs,
                    kind = CourseIslandKind.COURSE,
                )
            }
        }
        return entries
    }

    private fun formatClock(millis: Long, zone: TimeZone): String {
        val calendar = GregorianCalendar(zone, Locale.US).apply { timeInMillis = millis }
        return String.format(
            Locale.US,
            "%02d:%02d",
            calendar.get(Calendar.HOUR_OF_DAY),
            calendar.get(Calendar.MINUTE),
        )
    }
}

/** Device-local preferences for 上课实况 (default OFF), agenda inclusion, and dismissed-course suppression. */
class CourseIslandSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var enabled by mutableStateOf(prefs.getBoolean(KEY_ENABLED, false))
        private set

    var leadMinutes by mutableIntStateOf(
        CourseIslandTimeline.normalizeLeadMinutes(
            prefs.getInt(KEY_LEAD_MINUTES, CourseIslandTimeline.DEFAULT_LEAD_MINUTES),
        ),
    )
        private set

    var includeAgenda by mutableStateOf(prefs.getBoolean(KEY_INCLUDE_AGENDA, true))
        private set

    fun updateEnabled(on: Boolean) {
        enabled = on
        prefs.edit().putBoolean(KEY_ENABLED, on).apply()
    }

    fun updateLeadMinutes(minutes: Int) {
        val normalized = CourseIslandTimeline.normalizeLeadMinutes(minutes)
        leadMinutes = normalized
        prefs.edit().putInt(KEY_LEAD_MINUTES, normalized).apply()
    }

    fun updateIncludeAgenda(on: Boolean) {
        includeAgenda = on
        prefs.edit().putBoolean(KEY_INCLUDE_AGENDA, on).apply()
    }

    companion object {
        private const val PREFS_NAME = "course_island"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_LEAD_MINUTES = "lead_minutes"
        private const val KEY_INCLUDE_AGENDA = "include_agenda"
        private const val KEY_DISMISSED = "dismissed_courses"

        fun isEnabled(context: Context): Boolean =
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, false)

        fun leadMinutes(context: Context): Int = CourseIslandTimeline.normalizeLeadMinutes(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getInt(KEY_LEAD_MINUTES, CourseIslandTimeline.DEFAULT_LEAD_MINUTES),
        )

        fun isIncludeAgenda(context: Context): Boolean =
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_INCLUDE_AGENDA, true)

        /** Returns currently suppressed course/agenda IDs, automatically pruning items that have already ended. */
        fun activeDismissedIds(context: Context, nowMillis: Long = System.currentTimeMillis()): Set<String> {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_DISMISSED, null) ?: return emptySet()
            val json = runCatching { JSONObject(raw) }.getOrNull() ?: return emptySet()
            val active = mutableSetOf<String>()
            val kept = JSONObject()
            var pruned = false
            val keys = json.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val until = json.optLong(id, 0L)
                if (until > nowMillis) {
                    active += id
                    kept.put(id, until)
                } else {
                    pruned = true
                }
            }
            if (pruned) prefs.edit().putString(KEY_DISMISSED, kept.toString()).apply()
            return active
        }

        fun dismissCourse(
            context: Context,
            courseId: String,
            endMillis: Long,
            nowMillis: Long = System.currentTimeMillis(),
        ) {
            if (courseId.isEmpty() || endMillis <= nowMillis) return
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val existing = prefs.getString(KEY_DISMISSED, null)
                ?.let { runCatching { JSONObject(it) }.getOrNull() }
                ?: JSONObject()
            val updated = JSONObject()
            val keys = existing.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val until = existing.optLong(id, 0L)
                if (until > nowMillis) updated.put(id, until)
            }
            updated.put(courseId, endMillis)
            prefs.edit().putString(KEY_DISMISSED, updated.toString()).apply()
        }

        fun clearDismissed(context: Context) {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().remove(KEY_DISMISSED).apply()
        }
    }
}

/**
 * Coordinates foreground syncs (resume, timetable/agenda refresh, settings change)
 * and AlarmManager wakeups for upcoming class/agenda windows and phase transitions.
 */
object CourseIslandScheduler {
    const val ACTION_WAKE = "cn.lizmt.cpuweb.schedule.COURSE_ISLAND_WAKE"
    private const val ALARM_REQUEST_CODE = 4201
    private const val TRANSITION_ALARM_REQUEST_CODE = 4204
    private const val ACTION_MANAGE_APP_PROMOTED_NOTIFICATIONS = "android.settings.MANAGE_APP_PROMOTED_NOTIFICATIONS"

    fun supportsNativeLiveUpdates(): Boolean = Build.VERSION.SDK_INT >= 36

    fun hasNotificationPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    fun canPostPromotedNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 36) return false
        val manager = context.applicationContext.getSystemService(NotificationManager::class.java) ?: return false
        return runCatching { manager.canPostPromotedNotifications() }.getOrDefault(false)
    }

    fun openPromotedNotificationSettings(context: Context) {
        val promoted = Intent(ACTION_MANAGE_APP_PROMOTED_NOTIFICATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val opened = runCatching { context.startActivity(promoted) }.isSuccess
        if (!opened) {
            val fallback = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(fallback) }
        }
    }

    fun canScheduleExactAlarms(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val alarms = context.applicationContext.getSystemService(AlarmManager::class.java) ?: return false
        return runCatching { alarms.canScheduleExactAlarms() }.getOrDefault(false)
    }

    fun openExactAlarmSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { context.startActivity(intent) }.isSuccess) return
        }
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(fallback) }
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val power = context.applicationContext.getSystemService(PowerManager::class.java) ?: return false
        return runCatching { power.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
    }

    fun openBatteryOptimizationSettings(context: Context) {
        val request = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (runCatching { context.startActivity(request) }.isSuccess) return
        val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(fallback) }
    }

    /** Evaluates current schedule & agenda state, updates/stops the service, and arms the next alarm. */
    fun sync(
        context: Context,
        store: ScheduleStore? = null,
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        val appContext = context.applicationContext
        if (!CourseIslandSettings.isEnabled(appContext)) {
            cancelAlarm(appContext)
            cancelTransitionAlarm(appContext)
            if (CourseIslandService.isRunning && !CourseIslandService.isPreviewActive) {
                CourseIslandService.stop(appContext)
            }
            return
        }
        if (!hasNotificationPermission(appContext)) {
            cancelAlarm(appContext)
            cancelTransitionAlarm(appContext)
            if (CourseIslandService.isRunning && !CourseIslandService.isPreviewActive) {
                CourseIslandService.stop(appContext)
            }
            return
        }
        val entries = loadEntries(appContext, store, nowMillis)
        val dismissed = CourseIslandSettings.activeDismissedIds(appContext, nowMillis)
        val leadMinutes = CourseIslandSettings.leadMinutes(appContext)
        val decision = CourseIslandTimeline.resolve(entries, nowMillis, leadMinutes, dismissed)

        if (decision.nextWakeMillis != null) {
            scheduleWakeAlarm(appContext, decision.nextWakeMillis)
        } else {
            cancelAlarm(appContext)
        }

        // Let an ongoing 30s preview finish without being overwritten mid-demo.
        if (CourseIslandService.isPreviewActive) return

        val active = decision.active
        if (active != null) {
            CourseIslandService.startForEntry(appContext, active.entry)
        } else if (CourseIslandService.isRunning) {
            CourseIslandService.stop(appContext)
        }
    }

    /** Launches a 30-second simulated in-class island for immediate on-device verification. */
    fun startPreview(context: Context) {
        val appContext = context.applicationContext
        if (!hasNotificationPermission(appContext)) return
        CourseIslandService.startPreview(appContext)
    }

    fun stopAndCancel(context: Context, clearDismissed: Boolean = false) {
        val appContext = context.applicationContext
        cancelAlarm(appContext)
        cancelTransitionAlarm(appContext)
        if (clearDismissed) CourseIslandSettings.clearDismissed(appContext)
        if (CourseIslandService.isRunning) {
            CourseIslandService.stop(appContext)
        }
    }

    /** Computes and schedules the next wakeup from persisted local schedule & agenda data. */
    fun scheduleNextAlarmFromLocal(context: Context, nowMillis: Long = System.currentTimeMillis()) {
        val appContext = context.applicationContext
        if (!CourseIslandSettings.isEnabled(appContext) || !hasNotificationPermission(appContext)) {
            cancelAlarm(appContext)
            return
        }
        val entries = loadEntries(appContext, store = null, nowMillis = nowMillis)
        val dismissed = CourseIslandSettings.activeDismissedIds(appContext, nowMillis)
        val decision = CourseIslandTimeline.resolve(entries, nowMillis, CourseIslandSettings.leadMinutes(appContext), dismissed)
        val wakeAt = decision.nextWakeMillis
        if (wakeAt != null) scheduleWakeAlarm(appContext, wakeAt) else cancelAlarm(appContext)
    }

    fun loadEntries(
        context: Context,
        store: ScheduleStore? = null,
        nowMillis: Long = System.currentTimeMillis(),
    ): List<CourseIslandEntry> {
        val appContext = context.applicationContext
        val fromStore = store?.let { CourseIslandTimeline.entriesFromStore(it) }.orEmpty()
        val courseEntries = if (fromStore.isNotEmpty()) {
            fromStore
        } else {
            CourseIslandTimeline.entriesFromLocalRecord(ScheduleWidgetLocalDays.read(appContext))
        }
        if (!CourseIslandSettings.isIncludeAgenda(appContext)) return courseEntries
        val agendaItems = runCatching { AgendaRemote.readCache(appContext).second }.getOrDefault(emptyList())
        if (agendaItems.isEmpty()) return courseEntries
        return courseEntries + CourseIslandTimeline.entriesFromAgenda(agendaItems, nowMillis)
    }

    /**
     * Schedules an AlarmManager wakeup for the next class/agenda window, degrading gracefully
     * when exact-alarm permission is unavailable (never throws SecurityException).
     */
    fun scheduleWakeAlarm(context: Context, wakeAtMillis: Long) {
        scheduleAlarmWithRequestCode(context, wakeAtMillis, ALARM_REQUEST_CODE)
    }

    /**
     * Schedules a Doze-proof backup wakeup for the active item's exact phase transition
     * (start or end) so the island advances even if Handler.postDelayed freezes.
     */
    fun scheduleTransitionAlarm(context: Context, transitionAtMillis: Long) {
        scheduleAlarmWithRequestCode(context, transitionAtMillis, TRANSITION_ALARM_REQUEST_CODE)
    }

    private fun scheduleAlarmWithRequestCode(context: Context, wakeAtMillis: Long, requestCode: Int) {
        val appContext = context.applicationContext
        val alarms = appContext.getSystemService(AlarmManager::class.java) ?: return
        val triggerAt = maxOf(wakeAtMillis, System.currentTimeMillis() + 1_000L)
        val pendingIntent = alarmPendingIntent(appContext, requestCode)
        val exactScheduled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (runCatching { alarms.canScheduleExactAlarms() }.getOrDefault(false)) {
                runCatching { alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent) }.isSuccess
            } else {
                false
            }
        } else {
            runCatching { alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent) }.isSuccess
        }
        if (!exactScheduled) {
            runCatching { alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent) }
                .onFailure { runCatching { alarms.set(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent) } }
        }
    }

    fun cancelAlarm(context: Context) {
        val appContext = context.applicationContext
        val alarms = appContext.getSystemService(AlarmManager::class.java) ?: return
        runCatching { alarms.cancel(alarmPendingIntent(appContext, ALARM_REQUEST_CODE)) }
    }

    fun cancelTransitionAlarm(context: Context) {
        val appContext = context.applicationContext
        val alarms = appContext.getSystemService(AlarmManager::class.java) ?: return
        runCatching { alarms.cancel(alarmPendingIntent(appContext, TRANSITION_ALARM_REQUEST_CODE)) }
    }

    private fun alarmPendingIntent(context: Context, requestCode: Int): PendingIntent {
        val intent = Intent(context, CourseIslandAlarmReceiver::class.java).setAction(ACTION_WAKE)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, requestCode, intent, flags)
    }
}

/** Handles AlarmManager wakeups, reboot, clock/timezone changes, and app upgrades. */
class CourseIslandAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == CourseIslandScheduler.ACTION_WAKE ||
            action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_TIME_CHANGED ||
            action == Intent.ACTION_TIMEZONE_CHANGED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            runCatching { CourseIslandScheduler.sync(context.applicationContext) }
        }
    }
}

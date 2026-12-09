package cn.lizmt.cpuweb.schedule

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat as MediaNotificationCompat
import kotlin.math.abs

/**
 * Foreground service presenting the active or upcoming class as a standard
 * MediaStyle notification capsule for OEM islands (HyperOS, ColorOS, OriginOS,
 * MagicOS) and lock screen media cards.
 *
 * Strictly never requests AudioFocus and never plays any real or silent audio.
 */
class CourseIslandService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var mediaSession: MediaSessionCompat? = null
    private var currentEntry: CourseIslandEntry? = null
    private var inForeground = false
    private var cachedArtKey: String? = null
    private var cachedArtBitmap: Bitmap? = null

    private val tickRunnable = Runnable { onTick() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        ensureChannel()
        initMediaSession()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                tearDown(rescheduleNext = false)
                return START_NOT_STICKY
            }
            ACTION_DISMISS -> {
                handleManualDismiss()
                return START_NOT_STICKY
            }
            ACTION_PREVIEW -> {
                val now = System.currentTimeMillis()
                currentEntry = CourseIslandTimeline.previewEntry(now)
                isPreviewActive = true
                renderAndSchedule(now)
                return START_NOT_STICKY
            }
            ACTION_SHOW -> {
                val entry = extractEntry(intent)
                if (entry != null) {
                    currentEntry = entry
                    isPreviewActive = entry.isPreview
                    renderAndSchedule(System.currentTimeMillis())
                } else if (currentEntry != null) {
                    renderAndSchedule(System.currentTimeMillis())
                } else {
                    tearDown(rescheduleNext = true)
                }
                return START_NOT_STICKY
            }
            else -> {
                if (currentEntry != null) {
                    renderAndSchedule(System.currentTimeMillis())
                } else {
                    tearDown(rescheduleNext = true)
                }
                return START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(tickRunnable)
        releaseMediaSession()
        cachedArtKey = null
        cachedArtBitmap = null
        inForeground = false
        isPreviewActive = false
        isRunning = false
        super.onDestroy()
    }

    private fun initMediaSession() {
        if (mediaSession != null) return
        mediaSession = MediaSessionCompat(this, MEDIA_SESSION_TAG).apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPause() {
                    handleManualDismiss()
                }

                override fun onStop() {
                    handleManualDismiss()
                }

                override fun onPlay() {
                    // Keep STATE_PLAYING alive if the user taps play on the lock screen card.
                    renderAndSchedule(System.currentTimeMillis())
                }
            })
            isActive = true
        }
    }

    private fun releaseMediaSession() {
        mediaSession?.let { session ->
            runCatching {
                session.isActive = false
                session.setCallback(null)
                session.release()
            }
        }
        mediaSession = null
    }

    private fun onTick() {
        val entry = currentEntry
        val now = System.currentTimeMillis()
        if (entry == null) {
            tearDown(rescheduleNext = true)
            return
        }
        if (entry.isPreview) {
            if (now >= entry.endMillis) {
                isPreviewActive = false
                currentEntry = null
                // After the 30s preview ends, return to a real active class if enabled; otherwise close.
                advanceOrStop(now)
                return
            }
            renderAndSchedule(now)
            return
        }

        if (!CourseIslandSettings.isEnabled(this) || !CourseIslandScheduler.hasNotificationPermission(this)) {
            tearDown(rescheduleNext = false)
            return
        }

        if (now < entry.endMillis) {
            // Still in the current course's upcoming or in-class window.
            renderAndSchedule(now)
            return
        }

        // Current class finished: seamlessly advance to the next window or stop and arm AlarmManager.
        advanceOrStop(now)
    }

    private fun advanceOrStop(nowMillis: Long) {
        if (!CourseIslandSettings.isEnabled(this) || !CourseIslandScheduler.hasNotificationPermission(this)) {
            tearDown(rescheduleNext = false)
            return
        }
        val previousId = currentEntry?.id
        val entries = CourseIslandScheduler.loadEntries(this)
        val dismissed = CourseIslandSettings.activeDismissedIds(this, nowMillis)
        val decision = CourseIslandTimeline.resolve(
            entries,
            nowMillis,
            CourseIslandSettings.leadMinutes(this),
            dismissed,
        )
        if (decision.nextWakeMillis != null) {
            CourseIslandScheduler.scheduleWakeAlarm(this, decision.nextWakeMillis)
        } else {
            CourseIslandScheduler.cancelAlarm(this)
        }
        val nextActive = decision.active
        if (nextActive != null && nextActive.entry.id != previousId) {
            currentEntry = nextActive.entry
            renderAndSchedule(nowMillis)
        } else {
            tearDown(rescheduleNext = false)
        }
    }

    private fun renderAndSchedule(nowMillis: Long) {
        handler.removeCallbacks(tickRunnable)
        val entry = currentEntry ?: run {
            tearDown(rescheduleNext = true)
            return
        }
        val leadMinutes = CourseIslandSettings.leadMinutes(this)
        val phase = CourseIslandTimeline.phaseOf(entry, nowMillis, leadMinutes)
        if (phase == null || phase == CourseIslandPhase.ENDED) {
            // Ensure startForeground contract is satisfied if this was just launched via startForegroundService.
            if (!inForeground) {
                val fallbackState = CourseIslandActive(
                    entry = entry,
                    phase = CourseIslandPhase.ENDED,
                    remainingToStartMillis = 0L,
                    elapsedMillis = entry.durationMillis,
                    nextTransitionMillis = entry.endMillis,
                )
                postForegroundNotification(fallbackState)
            }
            if (entry.isPreview || phase == null) {
                tearDown(rescheduleNext = true)
            } else {
                advanceOrStop(nowMillis)
            }
            return
        }

        val active = CourseIslandActive(
            entry = entry,
            phase = phase,
            remainingToStartMillis = if (phase == CourseIslandPhase.UPCOMING) {
                (entry.startMillis - nowMillis).coerceAtLeast(0L)
            } else {
                0L
            },
            elapsedMillis = if (phase == CourseIslandPhase.IN_CLASS) {
                (nowMillis - entry.startMillis).coerceIn(0L, entry.durationMillis)
            } else {
                0L
            },
            nextTransitionMillis = if (phase == CourseIslandPhase.UPCOMING) entry.startMillis else entry.endMillis,
        )

        postForegroundNotification(active)

        val delayMs = CourseIslandTimeline.nextRefreshDelayMillis(active, nowMillis)
        handler.postDelayed(tickRunnable, delayMs.coerceAtLeast(100L))
    }

    private fun postForegroundNotification(active: CourseIslandActive) {
        val session = mediaSession ?: run {
            initMediaSession()
            mediaSession
        } ?: return

        val title = CourseIslandTimeline.truncateTitle(active.entry.courseName)
        val artist = CourseIslandTimeline.formatArtist(active)
        val durationMs = active.entry.durationMillis
        val palette = CourseIslandArtwork.paletteFor(active.entry)
        val coverArt = resolveCoverArt(active, palette)

        val metadata = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artist)
            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, title)
            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, artist)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, durationMs)
            .putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, coverArt)
            .build()
        session.setMetadata(metadata)

        // Always keep STATE_PLAYING: switching to STATE_PAUSED causes OEM ROMs to collapse the capsule.
        val speed = if (active.phase == CourseIslandPhase.IN_CLASS) 1.0f else 0.0f
        val position = if (active.phase == CourseIslandPhase.IN_CLASS) active.elapsedMillis else 0L
        val playbackState = PlaybackStateCompat.Builder()
            .setActions(
                PlaybackStateCompat.ACTION_PAUSE or
                    PlaybackStateCompat.ACTION_STOP or
                    PlaybackStateCompat.ACTION_PLAY_PAUSE,
            )
            .setState(PlaybackStateCompat.STATE_PLAYING, position, speed, SystemClock.elapsedRealtime())
            .build()
        session.setPlaybackState(playbackState)
        if (!session.isActive) session.isActive = true

        val notification = buildNotification(session, active, title, artist, coverArt, palette.first)
        val started = runCatching {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
            inForeground = true
        }.isSuccess
        if (!started) {
            val manager = getSystemService(NotificationManager::class.java)
            runCatching { manager?.notify(NOTIFICATION_ID, notification) }
        }
    }

    private fun resolveCoverArt(active: CourseIslandActive, palette: Pair<Int, Int>): Bitmap {
        val key = CourseIslandArtwork.cacheKey(active)
        val existing = cachedArtBitmap
        if (existing != null && cachedArtKey == key) return existing
        val rendered = CourseIslandArtwork.render(active, palette)
        cachedArtKey = key
        cachedArtBitmap = rendered
        return rendered
    }

    private fun buildNotification(
        session: MediaSessionCompat,
        active: CourseIslandActive,
        title: String,
        artist: String,
        coverArt: Bitmap,
        accentColor: Int,
    ): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_OPEN_SCHEDULE, true)
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            CONTENT_REQUEST_CODE,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val dismissIntent = Intent(this, CourseIslandService::class.java).setAction(ACTION_DISMISS)
        val dismissPendingIntent = PendingIntent.getService(
            this,
            DISMISS_REQUEST_CODE,
            dismissIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val mediaStyle = MediaNotificationCompat.MediaStyle()
            .setMediaSession(session.sessionToken)
            .setShowActionsInCompactView(0)

        val subText = when {
            active.entry.isPreview -> "灵动岛预览"
            active.phase == CourseIslandPhase.UPCOMING -> "课前提醒"
            else -> "上课中"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_island_course)
            .setLargeIcon(coverArt)
            .setColor(accentColor)
            .setColorized(true)
            .setContentTitle(title)
            .setContentText(artist)
            .setSubText(subText)
            .setContentIntent(contentIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setShowWhen(false)
            .addAction(
                NotificationCompat.Action.Builder(
                    R.drawable.ic_island_close,
                    "收起",
                    dismissPendingIntent,
                ).build(),
            )
            .setStyle(mediaStyle)
            .build()
    }

    private fun handleManualDismiss() {
        val entry = currentEntry
        if (entry != null && !entry.isPreview) {
            CourseIslandSettings.dismissCourse(this, entry.id, entry.endMillis)
        }
        tearDown(rescheduleNext = true)
    }

    private fun tearDown(rescheduleNext: Boolean) {
        handler.removeCallbacks(tickRunnable)
        currentEntry = null
        isPreviewActive = false
        cachedArtKey = null
        cachedArtBitmap = null
        releaseMediaSession()
        if (inForeground) {
            runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
            inForeground = false
        }
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
        if (rescheduleNext) {
            CourseIslandScheduler.scheduleNextAlarmFromLocal(this)
        }
        stopSelf()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "上课灵动岛",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "通过系统媒体胶囊在状态栏和锁屏展示课前倒计时与上课进度"
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    private fun extractEntry(intent: Intent): CourseIslandEntry? {
        val id = intent.getStringExtra(EXTRA_ID)?.takeIf { it.isNotEmpty() } ?: return null
        val name = intent.getStringExtra(EXTRA_NAME)?.takeIf { it.isNotEmpty() } ?: return null
        val startMillis = intent.getLongExtra(EXTRA_START_MS, 0L)
        val endMillis = intent.getLongExtra(EXTRA_END_MS, 0L)
        if (startMillis <= 0L || endMillis <= startMillis) return null
        return CourseIslandEntry(
            id = id,
            courseName = name,
            location = intent.getStringExtra(EXTRA_LOCATION).orEmpty(),
            startText = intent.getStringExtra(EXTRA_START_TEXT).orEmpty(),
            endText = intent.getStringExtra(EXTRA_END_TEXT).orEmpty(),
            startMillis = startMillis,
            endMillis = endMillis,
            isPreview = intent.getBooleanExtra(EXTRA_IS_PREVIEW, false),
        )
    }

    companion object {
        private const val CHANNEL_ID = "course_island_media"
        private const val MEDIA_SESSION_TAG = "CourseIslandSession"
        private const val NOTIFICATION_ID = 42001
        private const val CONTENT_REQUEST_CODE = 42002
        private const val DISMISS_REQUEST_CODE = 42003

        private const val ACTION_SHOW = "cn.lizmt.cpuweb.schedule.island.ACTION_SHOW"
        private const val ACTION_PREVIEW = "cn.lizmt.cpuweb.schedule.island.ACTION_PREVIEW"
        private const val ACTION_DISMISS = "cn.lizmt.cpuweb.schedule.island.ACTION_DISMISS"
        private const val ACTION_STOP = "cn.lizmt.cpuweb.schedule.island.ACTION_STOP"

        private const val EXTRA_ID = "id"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_LOCATION = "location"
        private const val EXTRA_START_TEXT = "start_text"
        private const val EXTRA_END_TEXT = "end_text"
        private const val EXTRA_START_MS = "start_ms"
        private const val EXTRA_END_MS = "end_ms"
        private const val EXTRA_IS_PREVIEW = "is_preview"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var isPreviewActive: Boolean = false
            private set

        fun startForEntry(context: Context, entry: CourseIslandEntry) {
            val intent = Intent(context, CourseIslandService::class.java).apply {
                action = ACTION_SHOW
                putExtra(EXTRA_ID, entry.id)
                putExtra(EXTRA_NAME, entry.courseName)
                putExtra(EXTRA_LOCATION, entry.location)
                putExtra(EXTRA_START_TEXT, entry.startText)
                putExtra(EXTRA_END_TEXT, entry.endText)
                putExtra(EXTRA_START_MS, entry.startMillis)
                putExtra(EXTRA_END_MS, entry.endMillis)
                putExtra(EXTRA_IS_PREVIEW, entry.isPreview)
            }
            // Wrap in runCatching to remain crash-free under Android 12+/14+ background FGS restrictions.
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun startPreview(context: Context) {
            val intent = Intent(context, CourseIslandService::class.java).setAction(ACTION_PREVIEW)
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun stop(context: Context) {
            val intent = Intent(context, CourseIslandService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
        }
    }
}

/**
 * Generates dynamic gradient cover artwork for MediaStyle notifications so
 * Android 13+ / OEM islands automatically extract rich card colors and show
 * the classroom or countdown at a glance.
 */
private object CourseIslandArtwork {
    private const val SIZE = 256

    // Curated deep-to-vibrant gradients: first entry matches 药大拾间's signature teal.
    private val PALETTES = listOf(
        0xFF0F766E.toInt() to 0xFF14B8A6.toInt(),
        0xFF1D4ED8.toInt() to 0xFF38BDF8.toInt(),
        0xFF4338CA.toInt() to 0xFF818CF8.toInt(),
        0xFF6D28D9.toInt() to 0xFFA78BFA.toInt(),
        0xFFB45309.toInt() to 0xFFF59E0B.toInt(),
        0xFFBE123C.toInt() to 0xFFFB7185.toInt(),
    )

    fun paletteFor(entry: CourseIslandEntry): Pair<Int, Int> {
        if (entry.isPreview) return PALETTES[0]
        val index = abs(entry.courseName.hashCode()) % PALETTES.size
        return PALETTES[index]
    }

    fun cacheKey(active: CourseIslandActive): String {
        val minuteBucket = if (active.phase == CourseIslandPhase.UPCOMING && active.entry.location.isBlank()) {
            ((active.remainingToStartMillis + 59_999L) / 60_000L).toString()
        } else {
            "static"
        }
        return "${active.entry.id}|${active.phase}|$minuteBucket"
    }

    fun render(active: CourseIslandActive, palette: Pair<Int, Int>): Bitmap {
        val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val sizeF = SIZE.toFloat()

        // Diagonal gradient backdrop.
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f,
                0f,
                sizeF,
                sizeF,
                palette.first,
                palette.second,
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, sizeF, sizeF, bgPaint)

        // Subtle translucent glass orbs for depth.
        val orbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            alpha = 26
        }
        canvas.drawCircle(sizeF * 0.86f, sizeF * 0.16f, sizeF * 0.34f, orbPaint)
        orbPaint.alpha = 18
        canvas.drawCircle(sizeF * 0.12f, sizeF * 0.90f, sizeF * 0.38f, orbPaint)

        // Top status pill.
        val badgeText = when {
            active.entry.isPreview -> "预览"
            active.phase == CourseIslandPhase.UPCOMING -> "课前"
            else -> "上课中"
        }
        val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 24f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val badgeWidth = badgeTextPaint.measureText(badgeText) + 34f
        val badgeRect = RectF(
            (sizeF - badgeWidth) / 2f,
            34f,
            (sizeF + badgeWidth) / 2f,
            72f,
        )
        val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            alpha = 46
        }
        canvas.drawRoundRect(badgeRect, 19f, 19f, pillPaint)
        val badgeBaseline = badgeRect.centerY() - (badgeTextPaint.descent() + badgeTextPaint.ascent()) / 2f
        canvas.drawText(badgeText, sizeF / 2f, badgeBaseline, badgeTextPaint)

        // Center hero text: classroom number when available, otherwise countdown or end clock.
        val room = active.entry.location.trim()
        val heroText = when {
            room.isNotEmpty() -> if (room.length <= 7) room else room.take(6) + "…"
            active.phase == CourseIslandPhase.UPCOMING -> {
                val mins = ((active.remainingToStartMillis + 59_999L) / 60_000L).coerceAtLeast(1L)
                if (active.remainingToStartMillis < 60_000L) "即将" else "${mins}m"
            }
            else -> active.entry.endText.ifEmpty { "课中" }
        }
        val heroSize = when {
            heroText.length <= 4 -> 66f
            heroText.length == 5 -> 54f
            heroText.length == 6 -> 46f
            else -> 40f
        }
        val heroPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = heroSize
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val heroBaseline = sizeF * 0.56f - (heroPaint.descent() + heroPaint.ascent()) / 2f
        canvas.drawText(heroText, sizeF / 2f, heroBaseline, heroPaint)

        // Bottom subtle clock line.
        val footerText = when {
            active.entry.isPreview -> "药大拾间"
            active.phase == CourseIslandPhase.UPCOMING -> "${active.entry.startText} 上课"
            else -> "${active.entry.startText}–${active.entry.endText}"
        }
        val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            alpha = 215
            textSize = 24f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText(footerText, sizeF / 2f, sizeF - 32f, footerPaint)

        return bitmap
    }
}

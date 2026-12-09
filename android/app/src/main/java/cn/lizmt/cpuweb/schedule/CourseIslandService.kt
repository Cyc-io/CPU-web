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
import android.graphics.Paint
import android.graphics.RectF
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
import java.util.Locale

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
    private var cachedArtwork: Bitmap? = null
    private var cachedArtworkKey: String? = null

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
        cachedArtwork?.recycle()
        cachedArtwork = null
        cachedArtworkKey = null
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
        val detail = CourseIslandTimeline.formatDetailLine(active)
        val durationMs = active.entry.durationMillis
        val artwork = obtainArtwork(title, active.phase)

        val metadataBuilder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artist)
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, detail)
            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, title)
            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, artist)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, durationMs)
        if (artwork != null) {
            metadataBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, artwork)
        }
        session.setMetadata(metadataBuilder.build())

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

        val notification = buildNotification(session, active, title, artist, detail, artwork)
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

    private fun obtainArtwork(title: String, phase: CourseIslandPhase): Bitmap? {
        val badge = title.firstOrNull { !it.isWhitespace() }?.uppercaseChar()?.toString() ?: "课"
        val key = "${phase.name}|$badge"
        if (cachedArtwork != null && cachedArtworkKey == key) return cachedArtwork

        val size = 192
        val bitmap = runCatching { Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888) }.getOrNull()
            ?: return cachedArtwork
        val canvas = Canvas(bitmap)
        val accent = when (phase) {
            CourseIslandPhase.UPCOMING -> 0xFF1F7A63.toInt()
            CourseIslandPhase.IN_CLASS -> 0xFF1A66CC.toInt()
            CourseIslandPhase.ENDED -> 0xFF525B66.toInt()
        }
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accent
        }
        canvas.drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), 44f, 44f, bgPaint)

        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
            color = 0x55FFFFFF
        }
        canvas.drawRoundRect(RectF(12f, 12f, size - 12f, size - 12f), 34f, 34f, ringPaint)

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            textAlign = Paint.Align.CENTER
            textSize = if (badge.length == 1) 84f else 68f
            isFakeBoldText = true
        }
        val baseline = size / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(badge.format(Locale.ROOT), size / 2f, baseline, textPaint)

        cachedArtwork?.recycle()
        cachedArtwork = bitmap
        cachedArtworkKey = key
        return bitmap
    }

    private fun buildNotification(
        session: MediaSessionCompat,
        active: CourseIslandActive,
        title: String,
        artist: String,
        detail: String,
        artwork: Bitmap?,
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

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_island_course)
            .setContentTitle(title)
            .setContentText(artist)
            .setSubText(detail)
            .setLargeIcon(artwork)
            .setColorized(true)
            .setColor(
                when (active.phase) {
                    CourseIslandPhase.UPCOMING -> 0xFF1F7A63.toInt()
                    CourseIslandPhase.IN_CLASS -> 0xFF1A66CC.toInt()
                    CourseIslandPhase.ENDED -> 0xFF525B66.toInt()
                },
            )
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
                    android.R.drawable.ic_menu_close_clear_cancel,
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

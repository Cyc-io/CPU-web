package cn.lizmt.cpuweb.schedule

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat as MediaNotificationCompat
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground service presenting the active or upcoming class:
 * - On Android 16 (API 36+): uses native Live Updates (ProgressStyle +
 *   shortCriticalText + requestPromotedOngoing) with unified 药大拾间 teal
 *   branding and a self-contained 3-line teal badge (course + remaining + room).
 * - On Android 15 and below: falls back to MediaStyle with unified teal cover art.
 *
 * Strictly never requests AudioFocus and never plays any real or silent audio.
 */
class CourseIslandService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var mediaSession: MediaSessionCompat? = null
    private var currentEntry: CourseIslandEntry? = null
    private var inForeground = false
    private var activeNotificationId: Int = NOTIFICATION_ID_BASE
    private var pendingCancelNotificationId: Int? = null
    private var pendingFreshAlert = true
    private var trackerDotBitmap: Bitmap? = null

    private val tickRunnable = Runnable { onTick() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        ensureChannels()
        if (!useNativeLiveUpdates()) {
            initMediaSession()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                tearDown(rescheduleNext = false)
                return START_NOT_STICKY
            }
            ACTION_DISMISS -> {
                val targetEntryId = intent.getStringExtra(EXTRA_ID)
                if (targetEntryId.isNullOrEmpty() || currentEntry == null || targetEntryId == currentEntry?.id) {
                    handleManualDismiss()
                }
                return START_NOT_STICKY
            }
            ACTION_PREVIEW -> {
                val now = System.currentTimeMillis()
                currentEntry = CourseIslandTimeline.previewEntry(now)
                isPreviewActive = true
                prepareFreshPresentation()
                renderAndSchedule(now)
                return START_NOT_STICKY
            }
            ACTION_SHOW -> {
                val entry = extractEntry(intent)
                if (entry != null) {
                    val isDifferentEntry = currentEntry?.id != entry.id || !inForeground
                    currentEntry = entry
                    isPreviewActive = entry.isPreview
                    if (isDifferentEntry) {
                        prepareFreshPresentation()
                    }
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
        trackerDotBitmap?.recycle()
        trackerDotBitmap = null
        inForeground = false
        isPreviewActive = false
        isRunning = false
        super.onDestroy()
    }

    private fun useNativeLiveUpdates(): Boolean = Build.VERSION.SDK_INT >= 36

    /**
     * Rotates the notification ID (and rebuilds MediaSession on legacy ROMs)
     * whenever a fresh preview or course starts, so OEM islands do not keep
     * the capsule permanently hidden after a prior dismiss.
     */
    private fun prepareFreshPresentation() {
        val previousId = activeNotificationId
        activeNotificationId = nextNotificationId()
        pendingFreshAlert = true
        if (!useNativeLiveUpdates()) {
            releaseMediaSession()
            initMediaSession()
        }
        // Defer canceling previousId until AFTER startForeground switches to activeNotificationId,
        // because Android ignores cancel() on a currently attached foreground notification.
        if (previousId != activeNotificationId) {
            pendingCancelNotificationId = previousId
        }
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
            renderAndSchedule(now)
            return
        }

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
            prepareFreshPresentation()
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

        val delayMs = if (useNativeLiveUpdates()) {
            CourseIslandTimeline.liveUpdateRefreshDelayMillis(active, nowMillis)
        } else {
            CourseIslandTimeline.nextRefreshDelayMillis(active, nowMillis)
        }
        handler.postDelayed(tickRunnable, delayMs.coerceAtLeast(100L))
    }

    private fun postForegroundNotification(active: CourseIslandActive) {
        val onlyAlertOnce = !pendingFreshAlert
        val notification = if (Build.VERSION.SDK_INT >= 36) {
            releaseMediaSession()
            buildLiveUpdateNotification(active, onlyAlertOnce)
        } else {
            buildLegacyMediaNotification(active, onlyAlertOnce) ?: return
        }
        pendingFreshAlert = false

        val started = runCatching {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            } else {
                0
            }
            ServiceCompat.startForeground(this, activeNotificationId, notification, fgsType)
            inForeground = true
        }.isSuccess
        if (!started) {
            val manager = getSystemService(NotificationManager::class.java)
            runCatching { manager?.notify(activeNotificationId, notification) }
        }
        pendingCancelNotificationId?.let { staleId ->
            if (staleId != activeNotificationId) {
                runCatching { getSystemService(NotificationManager::class.java)?.cancel(staleId) }
            }
            pendingCancelNotificationId = null
        }
    }

    private fun isNightMode(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /**
     * In Light Mode, AOSP's Notification.Builder strips full-length (0..length)
     * ForegroundColorSpans and crushes pure white spans against an assumed white
     * background, while OEM Live Update cards still use dark frosted glass.
     * Using a non-full-length span (with trailing ZWS) and dual-contrast bright
     * teal tones survives sanitization and stays legible on both dark and light cards.
     */
    private fun styleLiveText(raw: String, lightModeColor: Int, bold: Boolean): CharSequence {
        if (raw.isEmpty() || isNightMode()) {
            if (!bold) return raw
            return SpannableString(raw).apply {
                setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        return SpannableString("$raw\u200B").apply {
            setSpan(ForegroundColorSpan(lightModeColor), 0, raw.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (bold) {
                setSpan(StyleSpan(Typeface.BOLD), 0, raw.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
    }

    @RequiresApi(36)
    private fun buildLiveUpdateNotification(active: CourseIslandActive, onlyAlertOnce: Boolean): Notification {
        val rawTitle = CourseIslandTimeline.truncateTitle(active.entry.courseName)
        val rawSubtitle = CourseIslandTimeline.formatArtist(active)
        val chipText = CourseIslandTimeline.shortChipText(active)
        val coverBitmap = buildCoverBitmap(active)

        val styledTitle = styleLiveText(rawTitle, LIGHT_MODE_TITLE_TEAL, bold = true)
        val styledSubtitle = styleLiveText(rawSubtitle, LIGHT_MODE_SUBTITLE_TEAL, bold = false)

        val progressMax = 1000
        val progressValue = when (active.phase) {
            CourseIslandPhase.UPCOMING -> 0
            CourseIslandPhase.IN_CLASS -> {
                ((active.elapsedMillis * progressMax) / active.entry.durationMillis).toInt().coerceIn(0, progressMax)
            }
            CourseIslandPhase.ENDED -> progressMax
        }

        val progressStyle = Notification.ProgressStyle()
            .setStyledByProgress(true)
            .setProgress(progressValue)
            .setProgressTrackerIcon(Icon.createWithBitmap(getOrCreateTrackerDotBitmap()))
            .addProgressSegment(
                Notification.ProgressStyle.Segment(progressMax).setColor(BRAND_TEAL_BRIGHT),
            )

        val extras = Bundle().apply {
            putBoolean("android.requestPromotedOngoing", true)
        }

        // No action buttons: keeps the expanded card compact; swiping the notification
        // fires deleteIntent to dismiss and stop the service cleanly.
        return Notification.Builder(this, LIVE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_island_course)
            .setLargeIcon(coverBitmap)
            .setColor(BRAND_TEAL_ICON_BG)
            .setContentTitle(styledTitle)
            .setContentText(styledSubtitle)
            .setShortCriticalText(chipText)
            .setContentIntent(contentPendingIntent())
            .setDeleteIntent(dismissPendingIntent(active.entry.id, activeNotificationId))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setOnlyAlertOnce(onlyAlertOnce)
            .setOngoing(true)
            .setShowWhen(false)
            .addExtras(extras)
            .setStyle(progressStyle)
            .build()
    }

    private fun buildLegacyMediaNotification(active: CourseIslandActive, onlyAlertOnce: Boolean): Notification? {
        val session = mediaSession ?: run {
            initMediaSession()
            mediaSession
        } ?: return null

        val title = CourseIslandTimeline.truncateTitle(active.entry.courseName)
        val artist = CourseIslandTimeline.formatArtist(active)
        val durationMs = active.entry.durationMillis
        val coverBitmap = buildCoverBitmap(active)

        val metadata = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artist)
            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, title)
            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, artist)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, durationMs)
            .putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, coverBitmap)
            .build()
        session.setMetadata(metadata)

        val speed = if (active.phase == CourseIslandPhase.IN_CLASS) 1.0f else 0.0f
        val position = if (active.phase == CourseIslandPhase.IN_CLASS) active.elapsedMillis else 0L
        val playbackState = PlaybackStateCompat.Builder()
            .setActions(0L)
            .setState(PlaybackStateCompat.STATE_PLAYING, position, speed, SystemClock.elapsedRealtime())
            .build()
        session.setPlaybackState(playbackState)
        if (!session.isActive) session.isActive = true

        val mediaStyle = MediaNotificationCompat.MediaStyle()
            .setMediaSession(session.sessionToken)

        return NotificationCompat.Builder(this, LEGACY_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_island_course)
            .setLargeIcon(coverBitmap)
            .setColor(BRAND_TEAL_ICON_BG)
            .setContentTitle(title)
            .setContentText(artist)
            .setContentIntent(contentPendingIntent())
            .setDeleteIntent(dismissPendingIntent(active.entry.id, activeNotificationId))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setOnlyAlertOnce(onlyAlertOnce)
            .setOngoing(true)
            .setShowWhen(false)
            .setStyle(mediaStyle)
            .build()
    }

    private fun contentPendingIntent(): PendingIntent {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_OPEN_SCHEDULE, true)
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return PendingIntent.getActivity(
            this,
            CONTENT_REQUEST_CODE,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun dismissPendingIntent(entryId: String, notificationId: Int): PendingIntent {
        val dismissIntent = Intent(this, CourseIslandService::class.java)
            .setAction(ACTION_DISMISS)
            .putExtra(EXTRA_ID, entryId)
        val requestCode = DISMISS_REQUEST_CODE + ((notificationId - NOTIFICATION_ID_BASE).coerceAtLeast(0) % NOTIFICATION_ID_SPAN)
        return PendingIntent.getService(
            this,
            requestCode,
            dismissIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** Crisp white/teal glowing dot for the ProgressStyle tracker indicator (cached). */
    private fun getOrCreateTrackerDotBitmap(): Bitmap {
        trackerDotBitmap?.takeIf { !it.isRecycled }?.let { return it }
        val size = 36
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val cx = size / 2f
        val cy = size / 2f
        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = BRAND_TEAL_BRIGHT
        }
        val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
        }
        canvas.drawCircle(cx, cy, size * 0.44f, ringPaint)
        canvas.drawCircle(cx, cy, size * 0.28f, corePaint)
        trackerDotBitmap = bitmap
        return bitmap
    }

    /**
     * Draws a refined, high-DPI 3-zone 药大拾间 teal badge:
     * - Seamless diagonal teal gradient + soft radial highlight (no harsh circle seams)
     * - Top: course short name with 药大拾间 amber/mint phase dot
     * - Center: typographic hero countdown (large tabular number + subtle unit)
     * - Bottom: frosted capsule pill for classroom / clock time
     */
    private fun buildCoverBitmap(active: CourseIslandActive): Bitmap {
        val size = 320
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val s = size.toFloat()

        // Smooth 3-stop 药大拾间 teal gradient.
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f,
                0f,
                s,
                s,
                intArrayOf(BRAND_TEAL_TOP, BRAND_TEAL, BRAND_TEAL_DEEP),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, s, s, bgPaint)

        // Seamless soft top-left ambient glow (avoids harsh overlapping circle edges).
        val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                s * 0.18f,
                s * 0.14f,
                s * 0.78f,
                intArrayOf(Color.argb(66, 153, 246, 228), Color.argb(18, 255, 255, 255), Color.TRANSPARENT),
                floatArrayOf(0f, 0.48f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, s, s, glowPaint)

        // Subtle glass rim inside the square edge.
        val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.argb(38, 255, 255, 255)
        }
        canvas.drawRect(1f, 1f, s - 1f, s - 1f, rimPaint)

        val badge = CourseIslandTimeline.coverBadge(active)
        val centerX = s / 2f
        val hasBottom = badge.bottomLabel.isNotEmpty()

        // 1) Top zone: phase dot + course short name, centered as one visual group.
        val topPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(235, 255, 255, 255)
            textAlign = Paint.Align.LEFT
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = 38f
            letterSpacing = 0.03f
        }
        val dotRadius = 7.5f
        val dotGap = 11f
        val topMaxWidth = s * 0.78f - (dotRadius * 2f + dotGap)
        fitTextWidth(topPaint, badge.topLabel, topMaxWidth, minSize = 24f)
        val topTextWidth = topPaint.measureText(badge.topLabel)
        val groupWidth = dotRadius * 2f + dotGap + topTextWidth
        val groupLeft = centerX - groupWidth / 2f
        val topCenterY = if (hasBottom) s * 0.205f else s * 0.29f
        val topBaselineY = topCenterY - (topPaint.descent() + topPaint.ascent()) / 2f

        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = when (active.phase) {
                CourseIslandPhase.IN_CLASS -> BRAND_AMBER
                CourseIslandPhase.UPCOMING -> Color.parseColor("#99F6E4")
                CourseIslandPhase.ENDED -> Color.argb(180, 255, 255, 255)
            }
        }
        canvas.drawCircle(groupLeft + dotRadius, topCenterY, dotRadius, dotPaint)
        canvas.drawText(badge.topLabel, groupLeft + dotRadius * 2f + dotGap, topBaselineY, topPaint)

        // 2) Center hero zone: optically balanced large number + refined unit.
        val primaryCenterY = if (hasBottom) s * 0.505f else s * 0.62f
        drawHeroCountdown(canvas, badge.primaryLabel, centerX, primaryCenterY, maxWidth = s * 0.80f)

        // 3) Bottom zone: frosted capsule pill for room / clock time.
        if (hasBottom) {
            val bottomPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textAlign = Paint.Align.CENTER
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                textSize = 36f
                letterSpacing = 0.04f
            }
            val pillMaxTextWidth = s * 0.66f
            fitTextWidth(bottomPaint, badge.bottomLabel, pillMaxTextWidth, minSize = 22f)
            val textWidth = bottomPaint.measureText(badge.bottomLabel)
            val pillHalfW = (textWidth / 2f + 26f).coerceIn(s * 0.24f, s * 0.42f)
            val pillHalfH = 29f
            val pillCenterY = s * 0.80f
            val pillRect = RectF(
                centerX - pillHalfW,
                pillCenterY - pillHalfH,
                centerX + pillHalfW,
                pillCenterY + pillHalfH,
            )

            val pillFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(48, 255, 255, 255)
            }
            val pillStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.8f
                color = Color.argb(74, 255, 255, 255)
            }
            canvas.drawRoundRect(pillRect, pillHalfH, pillHalfH, pillFillPaint)
            canvas.drawRoundRect(pillRect, pillHalfH, pillHalfH, pillStrokePaint)

            val bottomBaselineY = pillCenterY - (bottomPaint.descent() + bottomPaint.ascent()) / 2f
            canvas.drawText(badge.bottomLabel, centerX, bottomBaselineY, bottomPaint)
        }

        return bitmap
    }

    /**
     * Renders countdown strings like "剩10秒", "剩75分", "15分后" with a large bold
     * central numeral and smaller baseline-aligned prefix/suffix units.
     */
    private fun drawHeroCountdown(
        canvas: Canvas,
        label: String,
        centerX: Float,
        centerY: Float,
        maxWidth: Float,
    ) {
        val match = HERO_COUNTDOWN_REGEX.matchEntire(label)
        if (match == null) {
            val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textAlign = Paint.Align.CENTER
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                textSize = 64f
                setShadowLayer(8f, 0f, 3f, Color.argb(56, 0, 0, 0))
            }
            fitTextWidth(fallbackPaint, label, maxWidth, minSize = 34f)
            val baselineY = centerY - (fallbackPaint.descent() + fallbackPaint.ascent()) / 2f
            canvas.drawText(label, centerX, baselineY, fallbackPaint)
            return
        }

        val prefix = match.groupValues[1]
        val digits = match.groupValues[2]
        val suffix = match.groupValues[3]

        val numPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.LEFT
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = if (digits.length >= 3) 86f else 104f
            setShadowLayer(10f, 0f, 4f, Color.argb(60, 0, 0, 0))
        }
        val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(220, 255, 255, 255)
            textAlign = Paint.Align.LEFT
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = if (suffix.length >= 2) 32f else 36f
        }

        val gap = 6f
        fun totalWidth(): Float {
            val pw = if (prefix.isNotEmpty()) unitPaint.measureText(prefix) + gap else 0f
            val nw = numPaint.measureText(digits)
            val sw = if (suffix.isNotEmpty()) gap + unitPaint.measureText(suffix) else 0f
            return pw + nw + sw
        }

        while (totalWidth() > maxWidth && numPaint.textSize > 52f) {
            numPaint.textSize -= 4f
            unitPaint.textSize = (unitPaint.textSize - 1.5f).coerceAtLeast(22f)
        }

        val baselineY = centerY - (numPaint.descent() + numPaint.ascent()) / 2f
        var cursorX = centerX - totalWidth() / 2f
        if (prefix.isNotEmpty()) {
            canvas.drawText(prefix, cursorX, baselineY - 4f, unitPaint)
            cursorX += unitPaint.measureText(prefix) + gap
        }
        canvas.drawText(digits, cursorX, baselineY, numPaint)
        cursorX += numPaint.measureText(digits) + gap
        if (suffix.isNotEmpty()) {
            canvas.drawText(suffix, cursorX, baselineY - 4f, unitPaint)
        }
    }

    private fun fitTextWidth(paint: Paint, text: String, maxWidth: Float, minSize: Float) {
        while (paint.measureText(text) > maxWidth && paint.textSize > minSize) {
            paint.textSize -= 2f
        }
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
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(activeNotificationId) }
        pendingCancelNotificationId?.let { staleId ->
            runCatching { getSystemService(NotificationManager::class.java)?.cancel(staleId) }
            pendingCancelNotificationId = null
        }
        if (rescheduleNext) {
            CourseIslandScheduler.scheduleNextAlarmFromLocal(this)
        }
        stopSelf()
    }

    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return

        val liveChannel = NotificationChannel(
            LIVE_CHANNEL_ID,
            "上课实况",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "在状态栏和锁屏实时展示课前倒计时与下课剩余时间"
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(liveChannel)

        val legacyChannel = NotificationChannel(
            LEGACY_CHANNEL_ID,
            "上课实况（兼容模式）",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Android 15 及以下展示上课进度"
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(legacyChannel)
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
        // Unified 药大拾间 teal + warm amber palette (matches app icon & widget_accent).
        private val BRAND_TEAL = Color.parseColor("#0F8F7F")
        private val BRAND_TEAL_TOP = Color.parseColor("#17C3B2")
        private val BRAND_TEAL_BRIGHT = Color.parseColor("#14B8A6")
        private val BRAND_TEAL_DEEP = Color.parseColor("#075C52")
        // Luminance 0.146 (< 0.179 threshold) so Android tints the left 药大拾间 mark pure WHITE instead of black.
        private val BRAND_TEAL_ICON_BG = Color.parseColor("#0B786B")
        private val BRAND_AMBER = Color.parseColor("#F59E0B")
        private val LIGHT_MODE_TITLE_TEAL = Color.parseColor("#14B8A6")
        private val LIGHT_MODE_SUBTITLE_TEAL = Color.parseColor("#45B8AC")
        private val HERO_COUNTDOWN_REGEX = Regex("^(剩?)(\\d+)(秒|分后|分)$")

        private const val LIVE_CHANNEL_ID = "course_island_live_v1"
        private const val LEGACY_CHANNEL_ID = "course_island_media"
        private const val MEDIA_SESSION_TAG = "CourseIslandSession"
        private const val NOTIFICATION_ID_BASE = 42001
        private const val NOTIFICATION_ID_SPAN = 500
        private val notificationIdSeq = AtomicInteger(0)

        private fun nextNotificationId(): Int =
            NOTIFICATION_ID_BASE + (notificationIdSeq.getAndIncrement() % NOTIFICATION_ID_SPAN)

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

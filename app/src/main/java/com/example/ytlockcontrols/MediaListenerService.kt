package com.example.ytlockcontrols

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.KeyEvent
import android.view.View
import android.widget.RemoteViews
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MediaListenerService : NotificationListenerService() {

    companion object {
        const val CHANNEL_CONTROLS = "controls"
        const val CHANNEL_PANEL = "panel"
        const val NOTIF_CONTROLS = 4242
        const val NOTIF_PANEL = 4243
        const val NOTIF_ALT = 4244

        const val ACT_PREV = "com.example.ytlockcontrols.PREV"
        const val ACT_TOGGLE = "com.example.ytlockcontrols.TOGGLE"
        const val ACT_NEXT = "com.example.ytlockcontrols.NEXT"
        const val ACT_LIKE = "com.example.ytlockcontrols.LIKE"
        const val ACT_DISLIKE = "com.example.ytlockcontrols.DISLIKE"
        const val ACT_BACK10 = "com.example.ytlockcontrols.BACK10"
        const val ACT_FWD10 = "com.example.ytlockcontrols.FWD10"

        const val SEEK_STEP_MS = 10_000L
        const val REMOVE_GRACE_MS = 4000L
        const val POLL_INTERVAL_MS = 1000L

        val YT_PACKAGES = setOf(
            "com.google.android.apps.youtube.music",
            "app.revanced.android.apps.youtube.music",
            "com.google.android.youtube",
            "app.revanced.android.youtube"
        )

        @Volatile
        var instance: MediaListenerService? = null

        private val logLines = ArrayDeque<String>()
        private val logFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

        fun dbg(msg: String) {
            synchronized(logLines) {
                logLines.addLast(logFmt.format(Date()) + " " + msg)
                while (logLines.size > 80) logLines.removeFirst()
            }
        }

        fun logText(): String = synchronized(logLines) { logLines.joinToString("\n") }

        fun formatTime(ms: Long): String {
            val s = (ms / 1000).coerceAtLeast(0)
            return "%d:%02d".format(s / 60, s % 60)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var manager: MediaSessionManager? = null
    private var controller: MediaController? = null
    private var wasPlaying = false
    private var receiverRegistered = false

    private var cacheTitle = ""
    private var cacheArtist = ""
    private var cacheKey = ""
    private var cacheArt: Bitmap? = null
    private var cachePanelArt: Bitmap? = null
    private var cacheArtSig = ""
    private var cachePkg: String? = null
    private var cacheDuration = 0L

    private var lastMdKey = ""
    private var lastNotifKey = ""

    private var postedId = 0
    private var postedKey = ""

    private var likeAction: PlaybackState.CustomAction? = null
    private var dislikeAction: PlaybackState.CustomAction? = null
    private var customInfo = ""

    var onChanged: (() -> Unit)? = null

    private val removeRunnable = Runnable { clearAll() }
    private val pollRunnable = object : Runnable {
        override fun run() {
            if (instance != null) {
                pollCurrentPlayback()
            }
            main.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    private val sessionsListener =
        MediaSessionManager.OnActiveSessionsChangedListener { list ->
            dbg("sesiones activas cambiaron (${list?.size ?: 0})")
            refresh(list)
        }

    private val callback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            dbg("estado cambio: ${state?.state}")
            refresh(null)
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            dbg("metadata cambio: " + (metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "null"))
            lastMdKey = ""
            refresh(null)
        }

        override fun onSessionDestroyed() {
            dbg("sesion destruida")
            lastMdKey = ""
            refresh(null)
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val act = intent?.action?.substringAfterLast('.') ?: "?"
            dbg("pantalla: $act")
            refresh(null)
            main.postDelayed({ refresh(null) }, 200)
            main.postDelayed({ render() }, 750)
            main.postDelayed({ render() }, 1800)
        }
    }

    private val component by lazy { ComponentName(this, MediaListenerService::class.java) }
    private val prefs by lazy { getSharedPreferences("prefs", Context.MODE_PRIVATE) }

    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        dbg("servicio conectado")
        val m = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        manager = m
        try {
            m.addOnActiveSessionsChangedListener(sessionsListener, component, main)
        } catch (_: SecurityException) {
        }
        if (!receiverRegistered) {
            val f = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            registerReceiver(screenReceiver, f)
            receiverRegistered = true
        }
        refresh(null)
        main.removeCallbacks(pollRunnable)
        main.postDelayed(pollRunnable, POLL_INTERVAL_MS)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        try {
            manager?.removeOnActiveSessionsChangedListener(sessionsListener)
        } catch (_: Exception) {
        }
        if (receiverRegistered) {
            try {
                unregisterReceiver(screenReceiver)
            } catch (_: Exception) {
            }
            receiverRegistered = false
        }
        main.removeCallbacks(removeRunnable)
        main.removeCallbacks(pollRunnable)
        controller?.unregisterCallback(callback)
        controller = null
        instance = null
    }

    override fun onDestroy() {
        main.removeCallbacks(pollRunnable)
        instance = null
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (isWatched(sbn?.packageName)) {
            dbg("notif de app publicada: " + (sbn?.notification?.extras?.getCharSequence(Notification.EXTRA_TITLE) ?: "?"))
            refresh(null, sbn)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (isWatched(sbn?.packageName)) {
            dbg("notif de app retirada")
            refresh(null)
        }
    }

    private fun pollCurrentPlayback() {
        val sessions: List<MediaController> = try {
            manager?.getActiveSessions(component) ?: emptyList()
        } catch (_: SecurityException) {
            emptyList()
        }
        val candidates = sessions.filter { isWatched(it.packageName) }
        val activePlaying = candidates.firstOrNull { isPlayingState(it.playbackState?.state) }
        val targetController = activePlaying ?: candidates.firstOrNull() ?: controller

        if (targetController != null && targetController.sessionToken != controller?.sessionToken) {
            dbg("poll: nuevo controlador ${targetController.packageName}")
            controller?.unregisterCallback(callback)
            controller = targetController
            targetController.registerCallback(callback, main)
            lastMdKey = ""
            lastNotifKey = ""
        }

        val md = controller?.metadata
        if (md != null) {
            val t = (md.getString(MediaMetadata.METADATA_KEY_TITLE)
                ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE))?.trim()
            val a = (md.getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
                ?: md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                ?: "").trim()
            val art = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: md.getBitmap(MediaMetadata.METADATA_KEY_ART)
                ?: md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
            val dur = md.getLong(MediaMetadata.METADATA_KEY_DURATION).coerceAtLeast(0L)
            if (!t.isNullOrEmpty()) {
                val mdKey = "$t|$a|$dur|" + (art?.let { artSig(it) } ?: "")
                if (mdKey != lastMdKey || t != cacheTitle || a != cacheArtist) {
                    lastMdKey = mdKey
                    dbg("poll importa metadata: $t - $a (${dur}ms)")
                    applyTrack(t, a, art)
                }
                if (dur > 0L) {
                    cacheDuration = dur
                }
            }
        }

        val notifs = mediaNotifs(null)
        if (notifs.isNotEmpty()) {
            syncFromNotification(notifs)
        }

        if (controller != null || notifs.isNotEmpty() || cachePkg != null) {
            render()
        }
    }

    fun refreshNow() = pollCurrentPlayback()

    fun handle(action: String) {
        val t = controller?.transportControls
        if (t == null) {
            val key = when (action) {
                ACT_PREV -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                ACT_NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
                ACT_TOGGLE -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                else -> return
            }
            sendMediaKey(key)
            return
        }
        when (action) {
            ACT_PREV -> t.skipToPrevious()
            ACT_NEXT -> t.skipToNext()
            ACT_TOGGLE -> if (isPlaying()) t.pause() else t.play()
            ACT_LIKE -> likeAction?.let { t.sendCustomAction(it.action, it.extras) }
            ACT_DISLIKE -> dislikeAction?.let { t.sendCustomAction(it.action, it.extras) }
            ACT_BACK10 -> seekTo(positionMs() - SEEK_STEP_MS)
            ACT_FWD10 -> seekTo(positionMs() + SEEK_STEP_MS)
        }
        main.postDelayed({ refresh(null) }, 350)
    }

    fun seekTo(posMs: Long) {
        val t = controller?.transportControls ?: return
        val max = if (cacheDuration > 0) cacheDuration else Long.MAX_VALUE
        t.seekTo(posMs.coerceIn(0L, max))
        main.postDelayed({ render() }, 250)
    }

    fun positionMs(): Long {
        val st = controller?.playbackState ?: return 0L
        var p = st.position
        if (p < 0) return 0L
        if (isPlayingState(st.state) && st.lastPositionUpdateTime > 0) {
            p += ((SystemClock.elapsedRealtime() - st.lastPositionUpdateTime) * st.playbackSpeed).toLong()
        }
        val max = if (cacheDuration > 0) cacheDuration else Long.MAX_VALUE
        return p.coerceIn(0L, max)
    }

    fun durationMs(): Long = cacheDuration

    fun isPlaying(): Boolean = isPlayingState(controller?.playbackState?.state)

    fun hasController(): Boolean = cachePkg != null

    fun hasLike(): Boolean = prefs.getBoolean("showLike", true) && likeAction != null

    fun hasDislike(): Boolean = prefs.getBoolean("showLike", true) && dislikeAction != null

    fun showSlider(): Boolean = prefs.getBoolean("showSlider", true)

    fun customActionsInfo(): String = customInfo

    fun title(): String = cacheTitle

    fun artist(): String = cacheArtist

    fun art(): Bitmap? = cachePanelArt

    fun scheduleTestPanel(delayMs: Long) {
        main.postDelayed({ postPanel() }, delayMs)
    }

    private fun isWatched(pkg: String?): Boolean {
        if (pkg == null || pkg == packageName) return false
        return prefs.getBoolean("any", false) || pkg in YT_PACKAGES
    }

    private fun isPlayingState(s: Int?): Boolean =
        s == PlaybackState.STATE_PLAYING ||
            s == PlaybackState.STATE_BUFFERING ||
            s == PlaybackState.STATE_CONNECTING ||
            s == PlaybackState.STATE_FAST_FORWARDING ||
            s == PlaybackState.STATE_REWINDING ||
            s == PlaybackState.STATE_SKIPPING_TO_NEXT ||
            s == PlaybackState.STATE_SKIPPING_TO_PREVIOUS ||
            s == PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM

    private fun sendMediaKey(code: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    private fun mediaNotifs(fresh: StatusBarNotification?): List<Pair<StatusBarNotification, MediaSession.Token>> {
        val all = ArrayList<StatusBarNotification>()
        if (fresh != null) all.add(fresh)
        try {
            activeNotifications?.let { all.addAll(it) }
        } catch (_: Exception) {
        }
        val out = ArrayList<Pair<StatusBarNotification, MediaSession.Token>>()
        for (sbn in all) {
            if (!isWatched(sbn.packageName)) continue
            @Suppress("DEPRECATION")
            val token = sbn.notification?.extras
                ?.getParcelable<MediaSession.Token>(Notification.EXTRA_MEDIA_SESSION) ?: continue
            out.add(sbn to token)
        }
        return out
    }

    private fun refresh(list: List<MediaController>?, fresh: StatusBarNotification? = null) {
        val sessions: List<MediaController> = list ?: try {
            manager?.getActiveSessions(component) ?: emptyList()
        } catch (_: SecurityException) {
            emptyList()
        }
        val candidates = sessions.filter { isWatched(it.packageName) }
        val notifs = mediaNotifs(fresh)

        var chosen: MediaController? = candidates.firstOrNull { isPlayingState(it.playbackState?.state) }
        if (chosen == null) {
            for ((_, token) in notifs) {
                val matchCandidate = candidates.firstOrNull { it.sessionToken == token }
                chosen = matchCandidate ?: if (controller?.sessionToken == token) controller else try {
                    MediaController(this, token)
                } catch (_: Exception) {
                    null
                }
                if (chosen != null) break
            }
        }
        if (chosen == null && controller != null && candidates.any { it.sessionToken == controller?.sessionToken }) {
            chosen = controller
        }
        if (chosen == null) chosen = candidates.firstOrNull()

        if (chosen?.sessionToken != controller?.sessionToken) {
            dbg("controlador: " + (chosen?.packageName ?: "ninguno"))
            controller?.unregisterCallback(callback)
            controller = chosen
            chosen?.registerCallback(callback, main)
            lastMdKey = ""
            lastNotifKey = ""
        }
        syncFromNotification(notifs)
        render()
    }

    private fun syncFromNotification(notifs: List<Pair<StatusBarNotification, MediaSession.Token>>) {
        val wanted = controller?.sessionToken
        val target = notifs.firstOrNull { (_, token) -> wanted == null || token == wanted }
            ?: notifs.firstOrNull()
            ?: return

        val (sbn, _) = target
        val n = sbn.notification ?: return
        val ex = n.extras ?: return
        val t = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val a = ex.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        if (t.isEmpty()) return

        var icon: Bitmap? = try {
            n.getLargeIcon()?.loadDrawable(this)?.let { bitmapOf(it) }
        } catch (_: Exception) {
            null
        }
        if (icon == null) {
            @Suppress("DEPRECATION")
            icon = ex.getParcelable(Notification.EXTRA_LARGE_ICON)
        }

        val sig = icon?.let { artSig(it) } ?: ""
        val key = "$t|$a|$sig|${sbn.postTime}"
        if (key != lastNotifKey) {
            lastNotifKey = key
            dbg("aplica notif: $t - $a")
            applyTrack(t, a, icon)
        }
    }

    private fun bitmapOf(d: Drawable): Bitmap? {
        if (d is BitmapDrawable && d.bitmap != null) return d.bitmap
        val w = d.intrinsicWidth.coerceAtLeast(1)
        val h = d.intrinsicHeight.coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        d.setBounds(0, 0, w, h)
        d.draw(canvas)
        return bmp
    }

    private fun artSig(b: Bitmap): String {
        val w = b.width
        val h = b.height
        return try {
            val sb = StringBuilder("${w}x$h:")
            for (iy in 1..3) for (ix in 1..3) {
                sb.append(Integer.toHexString(b.getPixel(w * ix / 4, h * iy / 4))).append(',')
            }
            sb.toString()
        } catch (_: Exception) {
            "${w}x$h"
        }
    }

    private fun scaled(b: Bitmap, size: Int): Bitmap? = try {
        Bitmap.createScaledBitmap(b, size, size, true)
    } catch (_: Exception) {
        try {
            b.copy(Bitmap.Config.ARGB_8888, false)?.let { Bitmap.createScaledBitmap(it, size, size, true) }
        } catch (_: Exception) {
            null
        }
    }

    private fun applyTrack(t: String, a: String, art: Bitmap?) {
        val nk = "$t|$a"
        val changed = nk != cacheKey || t != cacheTitle || a != cacheArtist
        if (changed) {
            dbg("pista nueva: $nk")
            cacheKey = nk
            cacheTitle = t
            cacheArtist = a
            cacheDuration = 0L
            cacheArt = null
            cachePanelArt = null
            cacheArtSig = ""
        }
        if (art != null) {
            val sig = artSig(art)
            if (changed || sig != cacheArtSig || cacheArt == null) {
                cacheArtSig = sig
                cacheArt = scaled(art, 128)
                cachePanelArt = scaled(art, 360)
            }
        } else if (changed) {
            cacheArt = null
            cachePanelArt = null
            cacheArtSig = ""
        }
    }

    private fun clearAll() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIF_CONTROLS)
        nm.cancel(NOTIF_ALT)
        nm.cancel(NOTIF_PANEL)
        cacheTitle = ""
        cacheArtist = ""
        cacheKey = ""
        cacheArt = null
        cachePanelArt = null
        cacheArtSig = ""
        cachePkg = null
        cacheDuration = 0L
        lastMdKey = ""
        lastNotifKey = ""
        postedId = 0
        postedKey = ""
        likeAction = null
        dislikeAction = null
        customInfo = ""
        wasPlaying = false
        dbg("controles retirados")
        onChanged?.invoke()
    }

    private fun pickCustomActions(st: PlaybackState?) {
        val list = st?.customActions
        if (list.isNullOrEmpty()) {
            likeAction = null
            dislikeAction = null
            customInfo = ""
            return
        }
        customInfo = list.joinToString("\n") { "${it.action} | ${it.name}" }
        fun key(a: PlaybackState.CustomAction) = "${a.action} ${a.name}".lowercase()

        val dislike = list.firstOrNull {
            val k = key(it)
            k.contains("dislike") || k.contains("thumb_down") || k.contains("thumbs_down") ||
                k.contains("thumbdown") || k.contains("no me gusta")
        }
        val like = list.firstOrNull {
            if (it == dislike) return@firstOrNull false
            val k = key(it)
            k.contains("like") || k.contains("thumb") || k.contains("me gusta")
        }
        if (dislike != null || like != null) {
            dislikeAction = dislike
            likeAction = like
        } else if (list.size >= 2) {
            dislikeAction = list.first()
            likeAction = list.last()
        } else {
            dislikeAction = null
            likeAction = null
        }
    }

    private fun render() {
        val c = controller
        if (c == null) {
            if (cachePkg != null) {
                main.removeCallbacks(removeRunnable)
                main.postDelayed(removeRunnable, REMOVE_GRACE_MS)
            }
            onChanged?.invoke()
            return
        }
        main.removeCallbacks(removeRunnable)

        val md = c.metadata
        if (md != null) {
            val t = (md.getString(MediaMetadata.METADATA_KEY_TITLE)
                ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE))?.trim()
            if (!t.isNullOrEmpty()) {
                val a = (md.getString(MediaMetadata.METADATA_KEY_ARTIST)
                    ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
                    ?: md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                    ?: "").trim()
                val art = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                    ?: md.getBitmap(MediaMetadata.METADATA_KEY_ART)
                    ?: md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
                val dur = md.getLong(MediaMetadata.METADATA_KEY_DURATION).coerceAtLeast(0L)
                val mdKey = "$t|$a|$dur|" + (art?.let { artSig(it) } ?: "")
                if (mdKey != lastMdKey || "$t|$a" != cacheKey) {
                    lastMdKey = mdKey
                    dbg("aplica metadata: $t - $a (${dur}ms)")
                    applyTrack(t, a, art)
                }
                if ("$t|$a" == cacheKey && dur > 0L) {
                    cacheDuration = dur
                }
            }
        }
        cachePkg = c.packageName
        pickCustomActions(c.playbackState)

        val playing = isPlaying()
        postControls(c, playing)

        if (playing && !wasPlaying && prefs.getBoolean("panel", false)) {
            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            if (km.isKeyguardLocked) postPanel()
        }
        wasPlaying = playing
        onChanged?.invoke()

        main.removeCallbacks(pollRunnable)
        main.postDelayed(pollRunnable, POLL_INTERVAL_MS)
    }

    private fun bindCustom(
        rv: RemoteViews, viewId: Int, a: PlaybackState.CustomAction?,
        pkg: String, act: String, fallbackIcon: Int
    ) {
        if (a == null) {
            rv.setViewVisibility(viewId, View.GONE)
            return
        }
        rv.setViewVisibility(viewId, View.VISIBLE)
        if (a.icon != 0) {
            rv.setImageViewIcon(viewId, Icon.createWithResource(pkg, a.icon))
        } else {
            rv.setImageViewResource(viewId, fallbackIcon)
        }
        rv.setOnClickPendingIntent(viewId, pending(act))
    }

    private fun fillViews(rv: RemoteViews, playing: Boolean, pkg: String, title: String, big: Boolean) {
        val showLike = prefs.getBoolean("showLike", true)
        val showSlider = showSlider()

        val artistText = cacheArtist.ifEmpty { pkg }
        rv.setTextViewText(R.id.nc_title, title)
        rv.setTextViewText(R.id.nc_artist, artistText)

        val bmp = cacheArt
        if (bmp != null) {
            rv.setViewVisibility(R.id.nc_art, View.VISIBLE)
            rv.setImageViewBitmap(R.id.nc_art, bmp)
        } else {
            rv.setViewVisibility(R.id.nc_art, View.GONE)
        }

        rv.setImageViewResource(
            R.id.nc_toggle,
            if (playing) R.drawable.ic_pause else R.drawable.ic_play
        )
        rv.setOnClickPendingIntent(R.id.nc_prev, pending(ACT_PREV))
        rv.setOnClickPendingIntent(R.id.nc_toggle, pending(ACT_TOGGLE))
        rv.setOnClickPendingIntent(R.id.nc_next, pending(ACT_NEXT))
        bindCustom(rv, R.id.nc_like, if (showLike) likeAction else null, pkg, ACT_LIKE, R.drawable.ic_like)
        bindCustom(rv, R.id.nc_dislike, if (showLike) dislikeAction else null, pkg, ACT_DISLIKE, R.drawable.ic_dislike)

        val dur = cacheDuration
        val pos = positionMs()
        if (showSlider && dur > 0) {
            rv.setViewVisibility(R.id.nc_progress, View.VISIBLE)
            rv.setProgressBar(R.id.nc_progress, 1000, ((pos * 1000) / dur).toInt().coerceIn(0, 1000), false)
        } else {
            rv.setViewVisibility(R.id.nc_progress, View.GONE)
        }

        if (big) {
            rv.setViewVisibility(R.id.nc_seek_row, if (showSlider) View.VISIBLE else View.GONE)
            rv.setTextViewText(
                R.id.nc_time,
                if (dur > 0) "${formatTime(pos)} / ${formatTime(dur)}" else formatTime(pos)
            )
            rv.setOnClickPendingIntent(R.id.nc_back, pending(ACT_BACK10))
            rv.setOnClickPendingIntent(R.id.nc_fwd, pending(ACT_FWD10))
        }
    }

    private fun postControls(c: MediaController, playing: Boolean) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val kgLocked = try { km.isKeyguardLocked } catch (_: Exception) { false }
        val interactive = try { pm.isInteractive } catch (_: Exception) { true }
        val locked = kgLocked || !interactive
        val showAlways = prefs.getBoolean("showUnlocked", false)
        if (!locked && !showAlways) {
            if (postedId != 0) {
                dbg("oculta notif (desbloqueado)")
                nm.cancel(NOTIF_CONTROLS)
                nm.cancel(NOTIF_ALT)
                postedId = 0
                postedKey = ""
            }
                return
        }

        val pkg = c.packageName
        val title = cacheTitle.ifEmpty {
            c.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
                ?: c.metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
                ?: "Reproduciendo"
        }
        val artist = cacheArtist.ifEmpty {
            c.metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?: c.metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
                ?: pkg
        }

        val builder = Notification.Builder(this, CHANNEL_CONTROLS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(artist)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setShowWhen(false)

        if (prefs.getBoolean("mediastyle", false)) {
            builder
                .setLargeIcon(cacheArt)
                .addAction(action(android.R.drawable.ic_media_previous, "Anterior", ACT_PREV))
                .addAction(
                    if (playing) action(android.R.drawable.ic_media_pause, "Pausa", ACT_TOGGLE)
                    else action(android.R.drawable.ic_media_play, "Reproducir", ACT_TOGGLE)
                )
                .addAction(action(android.R.drawable.ic_media_next, "Siguiente", ACT_NEXT))
                .setStyle(
                    Notification.MediaStyle()
                        .setMediaSession(c.sessionToken)
                        .setShowActionsInCompactView(0, 1, 2)
                )
        } else {
            val small = RemoteViews(packageName, R.layout.notification_controls)
            fillViews(small, playing, pkg, title, false)
            val big = RemoteViews(packageName, R.layout.notification_controls_big)
            fillViews(big, playing, pkg, title, true)
            builder
                .setStyle(Notification.DecoratedCustomViewStyle())
                .setCustomContentView(small)
                .setCustomBigContentView(big)
        }

        packageManager.getLaunchIntentForPackage(pkg)?.let { launch ->
            builder.setContentIntent(
                PendingIntent.getActivity(
                    this, 0, launch,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
        }

        var id = if (postedId == 0) NOTIF_CONTROLS else postedId
        if (postedId != 0 && cacheKey != postedKey) {
            id = if (postedId == NOTIF_CONTROLS) NOTIF_ALT else NOTIF_CONTROLS
            dbg("repost con id nuevo ($id): $cacheTitle")
        }
        try {
            nm.notify(id, builder.build())
            dbg("notif publicada id=$id locked=$kgLocked inter=$interactive playing=$playing title=$title")
        } catch (e: Exception) {
            dbg("error notify: ${e.message}")
        }
        if (postedId != 0 && postedId != id) nm.cancel(postedId)
        postedId = id
        postedKey = cacheKey
    }

    private fun pending(act: String): PendingIntent {
        val intent = Intent(this, ActionReceiver::class.java).setAction(act)
        return PendingIntent.getBroadcast(
            this, act.hashCode(), intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun action(icon: Int, title: String, act: String): Notification.Action =
        Notification.Action.Builder(Icon.createWithResource(this, icon), title, pending(act)).build()

    private fun postPanel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val intent = Intent(this, LockScreenActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pi = PendingIntent.getActivity(
            this, 1, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(this, CHANNEL_PANEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Controles de musica")
            .setContentText("Toca para abrir el panel")
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setFullScreenIntent(pi, true)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setTimeoutAfter(20_000)
            .build()
        nm.notify(NOTIF_PANEL, n)
    }

    private fun createChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val controls = NotificationChannel(
            CHANNEL_CONTROLS, "Controles de reproduccion", NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Notificacion con botones de reproduccion"
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        nm.createNotificationChannel(controls)

        val panel = NotificationChannel(
            CHANNEL_PANEL, "Panel en pantalla bloqueada", NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Abre el panel de controles sobre el bloqueo"
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setSound(null, null)
            enableVibration(false)
        }
        nm.createNotificationChannel(panel)
    }
}

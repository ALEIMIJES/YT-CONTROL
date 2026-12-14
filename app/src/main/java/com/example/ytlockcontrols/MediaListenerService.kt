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
import android.graphics.Color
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

/**
 * Se conecta a las sesiones multimedia (YouTube Music / YouTube) y publica
 * una notificacion propia con controles. Por defecto solo se muestra con el
 * telefono bloqueado, y se mantiene mientras la app de origen conserve su
 * notificacion multimedia.
 */
class MediaListenerService : NotificationListenerService() {

    companion object {
        const val CHANNEL_CONTROLS = "controls"
        const val CHANNEL_PANEL = "panel"
        const val NOTIF_CONTROLS = 4242
        const val NOTIF_PANEL = 4243

        const val ACT_PREV = "com.example.ytlockcontrols.PREV"
        const val ACT_TOGGLE = "com.example.ytlockcontrols.TOGGLE"
        const val ACT_NEXT = "com.example.ytlockcontrols.NEXT"
        const val ACT_LIKE = "com.example.ytlockcontrols.LIKE"
        const val ACT_DISLIKE = "com.example.ytlockcontrols.DISLIKE"
        const val ACT_BACK10 = "com.example.ytlockcontrols.BACK10"
        const val ACT_FWD10 = "com.example.ytlockcontrols.FWD10"

        const val SEEK_STEP_MS = 10_000L
        const val DEFAULT_COLOR = 0xFF2A2F3A.toInt()

        /** Tiempo que se espera antes de retirar los controles si la app de origen desaparece. */
        const val REMOVE_GRACE_MS = 4000L

        val YT_PACKAGES = setOf(
            "com.google.android.apps.youtube.music",
            "app.revanced.android.apps.youtube.music",
            "com.google.android.youtube",
            "app.revanced.android.youtube"
        )

        @Volatile
        var instance: MediaListenerService? = null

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

    // Ultimos datos conocidos: evitan parpadeos cuando la sesion cambia de cancion o se desactiva.
    private var cacheTitle = ""
    private var cacheArtist = ""
    private var cacheArt: Bitmap? = null
    private var cachePkg: String? = null
    private var cacheDuration = 0L
    private var cacheColor = DEFAULT_COLOR

    // Claves para saber si la sesion o la notificacion de la app han cambiado desde la ultima lectura.
    private var lastMdKey = ""
    private var lastMdArt: Bitmap? = null
    private var lastNotifKey = ""

    private var likeAction: PlaybackState.CustomAction? = null
    private var dislikeAction: PlaybackState.CustomAction? = null
    private var customInfo = ""

    /** La LockScreenActivity se suscribe aqui para refrescar su UI. */
    var onChanged: (() -> Unit)? = null

    private val removeRunnable = Runnable { clearAll() }
    private val tickRunnable = Runnable { refresh(null) }

    private val sessionsListener =
        MediaSessionManager.OnActiveSessionsChangedListener { list -> refresh(list) }

    private val callback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            render()
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            render()
        }

        override fun onSessionDestroyed() {
            refresh(null)
        }
    }

    // Pantalla encendida/apagada y desbloqueo: decide si hay que mostrar u ocultar la notificacion.
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            render()
            main.postDelayed({ render() }, 600)
            main.postDelayed({ render() }, 2500)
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
        val m = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        manager = m
        try {
            m.addOnActiveSessionsChangedListener(sessionsListener, component, main)
        } catch (e: SecurityException) {
            // Sin acceso a notificaciones todavia.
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
        main.removeCallbacks(tickRunnable)
        controller?.unregisterCallback(callback)
        controller = null
        instance = null
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    // Cuando la app de musica publica o retira su notificacion, reevaluamos.
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (isWatched(sbn?.packageName)) refresh(null)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (isWatched(sbn?.packageName)) refresh(null)
    }

    // ---- API publica usada por la UI ----

    fun refreshNow() = refresh(null)

    fun handle(action: String) {
        val t = controller?.transportControls
        if (t == null) {
            // Sin sesion accesible: enviamos la tecla multimedia al sistema.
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
    }

    fun seekTo(posMs: Long) {
        val t = controller?.transportControls ?: return
        val max = if (cacheDuration > 0) cacheDuration else Long.MAX_VALUE
        t.seekTo(posMs.coerceIn(0L, max))
    }

    fun positionMs(): Long {
        val st = controller?.playbackState ?: return 0L
        var p = st.position
        if (p < 0) return 0L
        if (isPlayingState(st.state) && st.lastPositionUpdateTime > 0) {
            p += ((SystemClock.elapsedRealtime() - st.lastPositionUpdateTime) * st.playbackSpeed).toLong()
        }
        return p.coerceAtLeast(0L)
    }

    fun durationMs(): Long = cacheDuration

    fun isPlaying(): Boolean = isPlayingState(controller?.playbackState?.state)

    fun hasController(): Boolean = cachePkg != null

    fun hasLike(): Boolean = prefs.getBoolean("showLike", true) && likeAction != null

    fun hasDislike(): Boolean = prefs.getBoolean("showLike", true) && dislikeAction != null

    fun showSlider(): Boolean = prefs.getBoolean("showSlider", true)

    fun isDynamic(): Boolean = prefs.getString("view", "regular") == "dynamic"

    /** Color predominante de la portada (ya ajustado para fondo oscuro con texto blanco). */
    fun color(): Int = cacheColor

    fun customActionsInfo(): String = customInfo

    fun title(): String = cacheTitle

    fun artist(): String = cacheArtist

    fun art(): Bitmap? = cacheArt

    /** Programa el panel de prueba para ver si aparece sobre el bloqueo. */
    fun scheduleTestPanel(delayMs: Long) {
        main.postDelayed({ postPanel() }, delayMs)
    }

    // ---- Logica interna ----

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

    /** Busca el token de sesion en la notificacion multimedia de la app (sirve aunque la sesion este inactiva). */
    private fun controllerFromNotifications(): MediaController? {
        val notifs: Array<StatusBarNotification>? = try {
            activeNotifications
        } catch (e: Exception) {
            null
        }
        if (notifs == null) return null
        for (sbn in notifs) {
            if (!isWatched(sbn.packageName)) continue
            @Suppress("DEPRECATION")
            val token = sbn.notification?.extras
                ?.getParcelable<MediaSession.Token>(Notification.EXTRA_MEDIA_SESSION)
                ?: continue
            return try {
                MediaController(this, token)
            } catch (e: Exception) {
                null
            }
        }
        return null
    }

    private fun refresh(list: List<MediaController>?) {
        val sessions: List<MediaController> = list ?: try {
            manager?.getActiveSessions(component) ?: emptyList()
        } catch (e: SecurityException) {
            emptyList()
        }

        val candidates = sessions.filter { isWatched(it.packageName) }
        // 1) lo que esta sonando; 2) la sesion de la notificacion multimedia de la app
        // (es la que ella misma muestra); 3) cualquier sesion activa.
        val chosen: MediaController? =
            candidates.firstOrNull { isPlayingState(it.playbackState?.state) }
                ?: controllerFromNotifications()
                ?: candidates.firstOrNull()

        if (chosen?.sessionToken != controller?.sessionToken) {
            controller?.unregisterCallback(callback)
            controller = chosen
            chosen?.registerCallback(callback, main)
            lastMdKey = ""
        }
        syncFromNotification()
        render()
    }

    /**
     * La notificacion multimedia de la app (titulo, artista, portada) se actualiza siempre al cambiar
     * de pista, aunque la sesion tarde o falle en avisar. La usamos como segunda fuente.
     */
    private fun syncFromNotification() {
        val notifs: Array<StatusBarNotification>? = try {
            activeNotifications
        } catch (e: Exception) {
            null
        }
        if (notifs == null) return
        val wantedToken = controller?.sessionToken
        for (sbn in notifs) {
            if (!isWatched(sbn.packageName)) continue
            val n = sbn.notification ?: continue
            val ex = n.extras ?: continue
            @Suppress("DEPRECATION")
            val token = ex.getParcelable<MediaSession.Token>(Notification.EXTRA_MEDIA_SESSION) ?: continue
            if (wantedToken != null && token != wantedToken) continue

            val t = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            val a = ex.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
            if (t.isNullOrEmpty()) continue

            val key = "$t|$a|${sbn.postTime}"
            if (key == lastNotifKey) return
            lastNotifKey = key

            val trackChanged = t != cacheTitle || a != cacheArtist
            val icon: Bitmap? = try {
                n.getLargeIcon()?.loadDrawable(this)?.let { bitmapOf(it) }
            } catch (e: Exception) {
                null
            }
            cacheTitle = t
            cacheArtist = a
            if (icon != null || trackChanged) {
                cacheArt = icon
                cacheColor = computeColor(icon)
            }
            return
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

    private fun clearAll() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIF_CONTROLS)
        nm.cancel(NOTIF_PANEL)
        main.removeCallbacks(tickRunnable)
        cacheTitle = ""
        cacheArtist = ""
        cacheArt = null
        cachePkg = null
        cacheDuration = 0L
        cacheColor = DEFAULT_COLOR
        lastMdKey = ""
        lastMdArt = null
        lastNotifKey = ""
        likeAction = null
        dislikeAction = null
        customInfo = ""
        wasPlaying = false
        onChanged?.invoke()
    }

    /** Detecta cuales de las acciones personalizadas de la sesion son "me gusta" / "no me gusta". */
    private fun pickCustomActions(st: PlaybackState?) {
        val list = st?.customActions ?: return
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
            // Sin pistas en los nombres: asumimos orden "no me gusta" primero, "me gusta" al final.
            dislikeAction = list.first()
            likeAction = list.last()
        } else {
            dislikeAction = null
            likeAction = null
        }
    }

    /** Color predominante: el tono mas frecuente entre los pixeles saturados, oscurecido para fondo. */
    private fun computeColor(bmp: Bitmap?): Int {
        if (bmp == null) return DEFAULT_COLOR
        return try {
            val small = Bitmap.createScaledBitmap(bmp, 24, 24, true)
            val hsv = FloatArray(3)
            val bw = FloatArray(12)
            val br = FloatArray(12)
            val bg = FloatArray(12)
            val bb = FloatArray(12)
            var tr = 0f
            var tg = 0f
            var tb = 0f
            var n = 0
            for (y in 0 until 24) {
                for (x in 0 until 24) {
                    val px = small.getPixel(x, y)
                    val r = Color.red(px).toFloat()
                    val g = Color.green(px).toFloat()
                    val b = Color.blue(px).toFloat()
                    tr += r; tg += g; tb += b; n++
                    Color.colorToHSV(px, hsv)
                    if (hsv[1] >= 0.25f && hsv[2] >= 0.25f) {
                        val k = (hsv[0] / 30f).toInt().coerceIn(0, 11)
                        val w = hsv[1] * hsv[2]
                        bw[k] += w; br[k] += r * w; bg[k] += g * w; bb[k] += b * w
                    }
                }
            }
            var best = 0
            for (i in 1 until 12) if (bw[i] > bw[best]) best = i
            val colorful = bw[best] > 0f
            val base = if (colorful) {
                Color.rgb((br[best] / bw[best]).toInt(), (bg[best] / bw[best]).toInt(), (bb[best] / bw[best]).toInt())
            } else {
                Color.rgb((tr / n).toInt(), (tg / n).toInt(), (tb / n).toInt())
            }
            Color.colorToHSV(base, hsv)
            if (colorful) hsv[1] = hsv[1].coerceAtLeast(0.4f)
            hsv[2] = hsv[2].coerceIn(0.28f, 0.5f)
            Color.HSVToColor(hsv)
        } catch (e: Exception) {
            DEFAULT_COLOR
        }
    }

    private fun render() {
        val c = controller
        if (c == null) {
            // La app de origen ya no esta: retiramos los controles tras un pequeno margen
            // (evita parpadeos si la sesion solo se esta recreando).
            if (cachePkg != null) {
                main.removeCallbacks(removeRunnable)
                main.postDelayed(removeRunnable, REMOVE_GRACE_MS)
            }
            onChanged?.invoke()
            return
        }
        main.removeCallbacks(removeRunnable)

        // Metadatos de la sesion (aceptando tambien los campos "DISPLAY_*"). Solo mandan si cambiaron
        // desde la ultima lectura: asi un metadato viejo no pisa datos mas recientes de la notificacion.
        val md = c.metadata
        if (md != null) {
            val t = md.getString(MediaMetadata.METADATA_KEY_TITLE)
                ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            if (!t.isNullOrEmpty()) {
                val a = md.getString(MediaMetadata.METADATA_KEY_ARTIST)
                    ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
                    ?: md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                    ?: ""
                val art = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                    ?: md.getBitmap(MediaMetadata.METADATA_KEY_ART)
                    ?: md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
                val key = "$t|$a"
                if (key != lastMdKey || art !== lastMdArt) {
                    val trackChanged = t != cacheTitle || a != cacheArtist
                    lastMdKey = key
                    lastMdArt = art
                    cacheTitle = t
                    cacheArtist = a
                    // Si cambio la cancion, jamas conservamos la portada anterior.
                    if (art != null || trackChanged) {
                        if (art !== cacheArt) {
                            cacheArt = art
                            cacheColor = computeColor(art)
                        }
                    }
                }
                cacheDuration = md.getLong(MediaMetadata.METADATA_KEY_DURATION)
            }
        }
        cachePkg = c.packageName
        pickCustomActions(c.playbackState)

        val playing = isPlaying()
        postControls(c, playing)

        // Panel sobre el bloqueo: solo al empezar a reproducir con el telefono bloqueado.
        if (playing && !wasPlaying && prefs.getBoolean("panel", false)) {
            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            if (km.isKeyguardLocked) postPanel()
        }
        wasPlaying = playing
        onChanged?.invoke()

        // Mientras suena y la pantalla esta encendida, releemos cada 2 s: avanza la barra
        // y se corrige cualquier cambio de pista que el sistema no haya notificado.
        main.removeCallbacks(tickRunnable)
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (playing && pm.isInteractive) main.postDelayed(tickRunnable, 2000)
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
        val dynamic = isDynamic()
        val showLike = prefs.getBoolean("showLike", true)
        val showSlider = showSlider()

        rv.setTextViewText(R.id.nc_title, title)
        rv.setTextViewText(R.id.nc_artist, cacheArtist)

        val bmp = cacheArt
        if (bmp != null) {
            rv.setViewVisibility(R.id.nc_art, View.VISIBLE)
            rv.setImageViewBitmap(R.id.nc_art, Bitmap.createScaledBitmap(bmp, 128, 128, true))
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

        // Vista dinamica: fondo con el color predominante de la portada, texto e iconos blancos.
        if (dynamic) {
            rv.setInt(R.id.nc_root, "setBackgroundColor", cacheColor)
            rv.setTextColor(R.id.nc_title, Color.WHITE)
            rv.setTextColor(R.id.nc_artist, 0xCCFFFFFF.toInt())
            for (id in intArrayOf(R.id.nc_prev, R.id.nc_toggle, R.id.nc_next, R.id.nc_like, R.id.nc_dislike)) {
                rv.setInt(id, "setColorFilter", Color.WHITE)
            }
            if (big) {
                rv.setInt(R.id.nc_big_root, "setBackgroundColor", cacheColor)
                rv.setTextColor(R.id.nc_time, 0xCCFFFFFF.toInt())
                rv.setTextColor(R.id.nc_back, Color.WHITE)
                rv.setTextColor(R.id.nc_fwd, Color.WHITE)
            }
        }
    }

    private fun postControls(c: MediaController, playing: Boolean) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        // Solo en pantalla bloqueada (salvo que el usuario active la opcion contraria).
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val showAlways = prefs.getBoolean("showUnlocked", false)
        if (!km.isKeyguardLocked && !showAlways) {
            nm.cancel(NOTIF_CONTROLS)
            main.removeCallbacks(tickRunnable)
            return
        }

        val title = cacheTitle.ifEmpty { "Reproduciendo" }
        val pkg = c.packageName

        val builder = Notification.Builder(this, CHANNEL_CONTROLS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(cacheArtist)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setOnlyAlertOnce(true)
            .setOngoing(true) // Siempre fija: no se pierde al pausar.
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

        if (isDynamic()) {
            // Vista dinamica: tocar la notificacion abre el panel grande (sobre el bloqueo).
            val panelIntent = Intent(this, LockScreenActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            builder.setContentIntent(
                PendingIntent.getActivity(
                    this, 2, panelIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
        } else {
            packageManager.getLaunchIntentForPackage(pkg)?.let { launch ->
                builder.setContentIntent(
                    PendingIntent.getActivity(
                        this, 0, launch,
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                )
            }
        }

        nm.notify(NOTIF_CONTROLS, builder.build())

    }

    private fun pending(act: String): PendingIntent {
        // Intent explicito al receptor (el receptor no declara intent-filter).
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

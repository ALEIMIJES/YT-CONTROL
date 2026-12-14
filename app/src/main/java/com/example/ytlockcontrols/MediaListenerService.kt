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

/**
 * Se conecta a las sesiones multimedia (YouTube Music / YouTube) y publica
 * una notificacion propia con controles. Por defecto solo se muestra con el
 * telefono bloqueado (o con la pantalla apagada, para que ya este lista al encender),
 * y se mantiene mientras la app de origen conserve su notificacion multimedia.
 */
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

        // Registro de diagnostico en memoria (se puede ver y copiar desde la app).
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

    // Ultimos datos conocidos: evitan parpadeos cuando la sesion cambia de cancion o se desactiva.
    private var cacheTitle = ""
    private var cacheArtist = ""
    private var cacheKey = ""
    private var cacheArt: Bitmap? = null      // 128 px, para la notificacion
    private var cachePanelArt: Bitmap? = null // 360 px, para el panel
    private var cacheArtSig = ""
    private var cachePkg: String? = null
    private var cacheDuration = 0L

    // Claves de contenido (no de identidad de objeto) para detectar cambios reales por fuente.
    private var lastMdKey = ""
    private var lastNotifKey = ""

    // Notificacion publicada actualmente (se alterna el id al cambiar de cancion).
    private var postedId = 0
    private var postedKey = ""

    private var likeAction: PlaybackState.CustomAction? = null
    private var dislikeAction: PlaybackState.CustomAction? = null
    private var customInfo = ""

    /** La LockScreenActivity se suscribe aqui para refrescar su UI. */
    var onChanged: (() -> Unit)? = null

    private val removeRunnable = Runnable { clearAll() }
    private val tickRunnable = Runnable { refresh(null) }

    private val sessionsListener =
        MediaSessionManager.OnActiveSessionsChangedListener { list ->
            dbg("sesiones activas cambiaron (${list?.size ?: 0})")
            refresh(list)
        }

    private val callback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            refresh(null)
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            dbg("metadata cambio: " + (metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "null"))
            refresh(null)
        }

        override fun onSessionDestroyed() {
            dbg("sesion destruida")
            refresh(null)
        }
    }

    // Pantalla encendida/apagada y desbloqueo: decide si hay que mostrar u ocultar la notificacion.
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            dbg("pantalla: " + intent?.action?.substringAfterLast('.'))
            // Inmediato: la notificacion ya queda publicada al apagar la pantalla,
            // asi al encender ya esta lista sin esperar nada.
            refresh(null)
            main.postDelayed({ render() }, 400)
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

    // Cuando la app de musica publica o retira su notificacion, reevaluamos usando la notificacion recibida
    // (activeNotifications puede tardar en reflejarla).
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

    fun customActionsInfo(): String = customInfo

    fun title(): String = cacheTitle

    fun artist(): String = cacheArtist

    fun art(): Bitmap? = cachePanelArt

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

    /** Notificaciones multimedia de las apps vigiladas (la recien recibida va primero). */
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
        } catch (e: SecurityException) {
            emptyList()
        }
        val candidates = sessions.filter { isWatched(it.packageName) }
        val notifs = mediaNotifs(fresh)

        // 1) lo que esta sonando; 2) la sesion de la notificacion de la app; 3) cualquier sesion activa.
        var chosen: MediaController? = candidates.firstOrNull { isPlayingState(it.playbackState?.state) }
        if (chosen == null) {
            for ((_, token) in notifs) {
                chosen = if (controller?.sessionToken == token) controller else try {
                    MediaController(this, token)
                } catch (e: Exception) {
                    null
                }
                if (chosen != null) break
            }
        }
        if (chosen == null) chosen = candidates.firstOrNull()

        if (chosen?.sessionToken != controller?.sessionToken) {
            dbg("controlador: " + (chosen?.packageName ?: "ninguno"))
            controller?.unregisterCallback(callback)
            controller = chosen
            chosen?.registerCallback(callback, main)
            lastMdKey = ""
        }
        syncFromNotification(notifs)
        render()
    }

    /**
     * La notificacion multimedia de la app (titulo, artista, portada) se actualiza siempre al cambiar
     * de pista. Se usa como fuente principal; solo se aplica cuando su contenido cambia.
     */
    private fun syncFromNotification(notifs: List<Pair<StatusBarNotification, MediaSession.Token>>) {
        val wanted = controller?.sessionToken
        for ((sbn, token) in notifs) {
            if (wanted != null && token != wanted) continue
            val n = sbn.notification ?: continue
            val ex = n.extras ?: continue
            val t = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            val a = ex.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
            if (t.isNullOrEmpty()) continue

            val key = "$t|$a|${sbn.postTime}"
            if (key == lastNotifKey) return
            lastNotifKey = key

            var icon: Bitmap? = try {
                n.getLargeIcon()?.loadDrawable(this)?.let { bitmapOf(it) }
            } catch (e: Exception) {
                null
            }
            if (icon == null) {
                @Suppress("DEPRECATION")
                icon = ex.getParcelable(Notification.EXTRA_LARGE_ICON)
            }
            dbg("aplica notif: $t - $a")
            applyTrack(t, a, icon)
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

    /** Firma del contenido de una imagen (tamano + 9 pixeles), independiente de la instancia del Bitmap. */
    private fun artSig(b: Bitmap): String {
        val w = b.width
        val h = b.height
        return try {
            val sb = StringBuilder("${w}x$h:")
            for (iy in 1..3) for (ix in 1..3) {
                sb.append(Integer.toHexString(b.getPixel(w * ix / 4, h * iy / 4))).append(',')
            }
            sb.toString()
        } catch (e: Exception) {
            "${w}x$h"
        }
    }

    private fun scaled(b: Bitmap, size: Int): Bitmap? = try {
        Bitmap.createScaledBitmap(b, size, size, true)
    } catch (e: Exception) {
        try {
            b.copy(Bitmap.Config.ARGB_8888, false)?.let { Bitmap.createScaledBitmap(it, size, size, true) }
        } catch (e2: Exception) {
            null
        }
    }

    /**
     * Aplica titulo/artista/portada. Si la pista es otra, NUNCA se conserva la portada ni la duracion anteriores.
     */
    private fun applyTrack(t: String, a: String, art: Bitmap?) {
        val nk = "$t|$a"
        val changed = nk != cacheKey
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
            if (changed || sig != cacheArtSig) {
                cacheArtSig = sig
                cacheArt = scaled(art, 128)
                cachePanelArt = scaled(art, 360)
            }
        }
    }

    private fun clearAll() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIF_CONTROLS)
        nm.cancel(NOTIF_ALT)
        nm.cancel(NOTIF_PANEL)
        main.removeCallbacks(tickRunnable)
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

        // Metadatos de la sesion. Solo se aplican si su CONTENIDO cambio desde la ultima lectura
        // (la instancia de Bitmap cambia en cada lectura, por eso no se compara por identidad).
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
                val mdKey = "$t|$a|" + (art?.let { artSig(it) } ?: "")
                if (mdKey != lastMdKey) {
                    lastMdKey = mdKey
                    dbg("aplica metadata: $t - $a")
                    applyTrack(t, a, art)
                }
                // La duracion solo vale si la metadata corresponde a la pista mostrada.
                cacheDuration = if ("$t|$a" == cacheKey) md.getLong(MediaMetadata.METADATA_KEY_DURATION) else 0L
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
        val showLike = prefs.getBoolean("showLike", true)
        val showSlider = showSlider()

        rv.setTextViewText(R.id.nc_title, title)
        rv.setTextViewText(R.id.nc_artist, cacheArtist)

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

        // "Bloqueado" incluye pantalla apagada: se publica ANTES de que el usuario encienda
        // el telefono, asi el control ya esta ahi al despertar (sin retraso).
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val locked = km.isKeyguardLocked || !pm.isInteractive
        val showAlways = prefs.getBoolean("showUnlocked", false)
        if (!locked && !showAlways) {
            if (postedId != 0) {
                nm.cancel(NOTIF_CONTROLS)
                nm.cancel(NOTIF_ALT)
                postedId = 0
                postedKey = ""
            }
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

        packageManager.getLaunchIntentForPackage(pkg)?.let { launch ->
            builder.setContentIntent(
                PendingIntent.getActivity(
                    this, 0, launch,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
        }

        // Al cambiar de cancion se publica con OTRO id y se retira el anterior: algunos sistemas
        // (EMUI) conservan en cache el contenido de una notificacion actualizada en el mismo id.
        var id = if (postedId == 0) NOTIF_CONTROLS else postedId
        if (postedId != 0 && cacheKey != postedKey) {
            id = if (postedId == NOTIF_CONTROLS) NOTIF_ALT else NOTIF_CONTROLS
            dbg("repost con id nuevo ($id): $cacheTitle")
        }
        nm.notify(id, builder.build())
        if (postedId != 0 && postedId != id) nm.cancel(postedId)
        postedId = id
        postedKey = cacheKey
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

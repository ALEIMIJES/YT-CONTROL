package com.example.ytlockcontrols

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService

/**
 * Se conecta a las sesiones multimedia activas (YouTube Music) y publica
 * una notificacion propia con controles de reproduccion.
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

        val YT_PACKAGES = setOf(
            "com.google.android.apps.youtube.music",
            "app.revanced.android.apps.youtube.music"
        )

        @Volatile
        var instance: MediaListenerService? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private var manager: MediaSessionManager? = null
    private var controller: MediaController? = null
    private var wasPlaying = false

    /** La LockScreenActivity se suscribe aqui para refrescar su UI. */
    var onChanged: (() -> Unit)? = null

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
        refresh(null)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        try {
            manager?.removeOnActiveSessionsChangedListener(sessionsListener)
        } catch (_: Exception) {
        }
        controller?.unregisterCallback(callback)
        controller = null
        instance = null
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    // ---- API publica usada por la UI ----

    fun refreshNow() = refresh(null)

    fun handle(action: String) {
        val t = controller?.transportControls ?: return
        when (action) {
            ACT_PREV -> t.skipToPrevious()
            ACT_NEXT -> t.skipToNext()
            ACT_TOGGLE -> if (isPlaying()) t.pause() else t.play()
        }
    }

    fun isPlaying(): Boolean = controller?.playbackState?.state == PlaybackState.STATE_PLAYING

    fun hasController(): Boolean = controller != null

    fun title(): String =
        controller?.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: ""

    fun artist(): String =
        controller?.metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: ""

    fun art(): Bitmap? {
        val md = controller?.metadata ?: return null
        return md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
    }

    /** Programa el panel de prueba para ver si aparece sobre el bloqueo. */
    fun scheduleTestPanel(delayMs: Long) {
        main.postDelayed({ postPanel() }, delayMs)
    }

    // ---- Logica interna ----

    private fun refresh(list: List<MediaController>?) {
        val sessions: List<MediaController> = list ?: try {
            manager?.getActiveSessions(component) ?: emptyList()
        } catch (e: SecurityException) {
            emptyList()
        }

        val any = prefs.getBoolean("any", false)
        val candidates = sessions.filter { any || it.packageName in YT_PACKAGES }
        val chosen = candidates.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: candidates.firstOrNull()

        if (chosen?.sessionToken != controller?.sessionToken) {
            controller?.unregisterCallback(callback)
            controller = chosen
            chosen?.registerCallback(callback, main)
        }
        render()
    }

    private fun render() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val c = controller
        val state = c?.playbackState?.state
        val active = c != null && state != null &&
            state != PlaybackState.STATE_NONE && state != PlaybackState.STATE_STOPPED

        if (!active) {
            nm.cancel(NOTIF_CONTROLS)
            nm.cancel(NOTIF_PANEL)
            wasPlaying = false
            onChanged?.invoke()
            return
        }

        val playing = isPlaying()

        val prev = action(android.R.drawable.ic_media_previous, "Anterior", ACT_PREV)
        val toggle = if (playing)
            action(android.R.drawable.ic_media_pause, "Pausa", ACT_TOGGLE)
        else
            action(android.R.drawable.ic_media_play, "Reproducir", ACT_TOGGLE)
        val next = action(android.R.drawable.ic_media_next, "Siguiente", ACT_NEXT)

        val builder = Notification.Builder(this, CHANNEL_CONTROLS)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title().ifEmpty { "Reproduciendo" })
            .setContentText(artist())
            .setLargeIcon(art())
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setOnlyAlertOnce(true)
            .setOngoing(playing)
            .setShowWhen(false)
            .addAction(prev)
            .addAction(toggle)
            .addAction(next)
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(c!!.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )

        packageManager.getLaunchIntentForPackage(c.packageName)?.let { launch ->
            builder.setContentIntent(
                PendingIntent.getActivity(
                    this, 0, launch,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
        }

        nm.notify(NOTIF_CONTROLS, builder.build())

        // Panel sobre el bloqueo: solo al empezar a reproducir con el telefono bloqueado.
        if (playing && !wasPlaying && prefs.getBoolean("panel", false)) {
            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            if (km.isKeyguardLocked) postPanel()
        }
        wasPlaying = playing
        onChanged?.invoke()
    }

    private fun action(icon: Int, title: String, act: String): Notification.Action {
        val intent = Intent(act).setPackage(packageName)
        val pi = PendingIntent.getBroadcast(
            this, act.hashCode(), intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Action.Builder(Icon.createWithResource(this, icon), title, pi).build()
    }

    private fun postPanel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val intent = Intent(this, LockScreenActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pi = PendingIntent.getActivity(
            this, 1, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(this, CHANNEL_PANEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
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

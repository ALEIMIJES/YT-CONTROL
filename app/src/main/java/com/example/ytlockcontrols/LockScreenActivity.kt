package com.example.ytlockcontrols

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextClock
import android.widget.TextView

/**
 * Panel de controles sobre la pantalla bloqueada.
 *  - Vista "dinamica": estilo iOS (reloj, portada grande y tarjeta translucida con controles).
 *  - Vista "regular": panel sencillo sobre fondo negro.
 */
class LockScreenActivity : Activity() {

    private lateinit var art: ImageView
    private lateinit var title: TextView
    private lateinit var artist: TextView
    private lateinit var toggle: ImageButton
    private lateinit var like: ImageButton
    private lateinit var dislike: ImageButton
    private lateinit var seek: SeekBar
    private lateinit var timeLeft: TextView
    private lateinit var timeRight: TextView
    private lateinit var seekGroup: View
    private lateinit var back: TextView
    private lateinit var fwd: TextView
    private var bg: ImageView? = null
    private lateinit var frame: FrameLayout

    private val ui = Handler(Looper.getMainLooper())
    private var dragging = false
    private var dynamicMode = false
    private var lastBgArt: Bitmap? = null
    private var lastBgColor = 0

    private val ticker = object : Runnable {
        override fun run() {
            updateProgress()
            ui.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        dynamicMode = getSharedPreferences("prefs", MODE_PRIVATE).getString("view", "regular") == "dynamic"

        frame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        if (dynamicMode) buildDynamic() else buildRegular()
        setContentView(frame)
    }

    // ---------------------------------------------------------------- vista dinamica (estilo iOS)

    private fun buildDynamic() {
        val bgView = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        bg = bgView
        frame.addView(bgView, FrameLayout.LayoutParams(-1, -1))
        // Velo ligero para que el texto se lea sobre cualquier portada
        frame.addView(View(this).apply { setBackgroundColor(0x22000000) }, FrameLayout.LayoutParams(-1, -1))

        val side = dp(16)
        val coverSize = resources.displayMetrics.widthPixels - 2 * side

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(side, dp(36), side, dp(28))
        }
        frame.addView(content, FrameLayout.LayoutParams(-1, -1))

        // Fecha y hora, como en la pantalla de bloqueo de iOS
        content.addView(TextClock(this).apply {
            format12Hour = "EEEE, d 'de' MMMM"
            format24Hour = "EEEE, d 'de' MMMM"
            setTextColor(0xDDFFFFFF.toInt())
            textSize = 19f
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-1, -2))
        content.addView(TextClock(this).apply {
            format12Hour = "h:mm"
            format24Hour = "H:mm"
            setTextColor(0xEEFFFFFF.toInt())
            textSize = 84f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            includeFontPadding = false
        }, LinearLayout.LayoutParams(-1, -2))

        // Portada grande con esquinas redondeadas y sombra
        art = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0x22FFFFFF)
            elevation = dp(12).toFloat()
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(22).toFloat())
                }
            }
            clipToOutline = true
        }
        content.addView(art, LinearLayout.LayoutParams(coverSize, coverSize).apply {
            topMargin = dp(20)
            gravity = Gravity.CENTER_HORIZONTAL
        })

        // Espacio flexible
        content.addView(View(this), LinearLayout.LayoutParams(-1, 0, 1f))

        // Tarjeta translucida con titulo, progreso y controles
        val dark = 0xFF1C1C1E.toInt()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(0x73FFFFFF)
            }
        }
        title = TextView(this).apply {
            setTextColor(dark)
            textSize = 20f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        artist = TextView(this).apply {
            setTextColor(0xAA1C1C1E.toInt())
            textSize = 18f
            gravity = Gravity.CENTER
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        card.addView(title, LinearLayout.LayoutParams(-1, -2))
        card.addView(artist, LinearLayout.LayoutParams(-1, -2))

        // Progreso: tiempo transcurrido | barra | tiempo restante
        val progressRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        timeLeft = TextView(this).apply {
            setTextColor(0x99000000.toInt())
            textSize = 13f
        }
        timeRight = TextView(this).apply {
            setTextColor(0x99000000.toInt())
            textSize = 13f
            gravity = Gravity.END
        }
        seek = makeSeekBar(dark, 0x33000000)
        progressRow.addView(timeLeft, LinearLayout.LayoutParams(dp(42), -2))
        progressRow.addView(seek, LinearLayout.LayoutParams(0, -2, 1f))
        progressRow.addView(timeRight, LinearLayout.LayoutParams(dp(46), -2))
        seekGroup = progressRow
        card.addView(progressRow, LinearLayout.LayoutParams(-1, -2))

        // Controles: no me gusta | atras | play | adelante | me gusta
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        dislike = iconButton(R.drawable.ic_dislike, 40, dark) { MediaListenerService.instance?.handle(MediaListenerService.ACT_DISLIKE) }
        val prev = iconButton(R.drawable.ic_rw, 64, dark) { MediaListenerService.instance?.handle(MediaListenerService.ACT_PREV) }
        toggle = iconButton(R.drawable.ic_play, 84, dark) { MediaListenerService.instance?.handle(MediaListenerService.ACT_TOGGLE) }
        val next = iconButton(R.drawable.ic_ff, 64, dark) { MediaListenerService.instance?.handle(MediaListenerService.ACT_NEXT) }
        like = iconButton(R.drawable.ic_like, 40, dark) { MediaListenerService.instance?.handle(MediaListenerService.ACT_LIKE) }
        for (v in listOf<View>(dislike, prev, toggle, next, like)) {
            controls.addView(v, LinearLayout.LayoutParams(0, -2, 1f))
        }
        card.addView(controls, LinearLayout.LayoutParams(-1, -2))
        content.addView(card, LinearLayout.LayoutParams(-1, -2))

        // Vistas que solo existen en la vista regular (se crean sin adjuntar)
        back = TextView(this)
        fwd = TextView(this)
    }

    // ---------------------------------------------------------------- vista regular

    private fun buildRegular() {
        val pad = dp(24)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(48), pad, dp(36))
        }
        frame.addView(root, FrameLayout.LayoutParams(-1, -1))

        art = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0x22FFFFFF)
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(20).toFloat())
                }
            }
            clipToOutline = true
        }
        root.addView(art, LinearLayout.LayoutParams(dp(200), dp(200)).apply { gravity = Gravity.CENTER_HORIZONTAL })

        title = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 22f
            gravity = Gravity.CENTER
            setPadding(0, dp(20), 0, 0)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        artist = TextView(this).apply {
            setTextColor(0xCCFFFFFF.toInt())
            textSize = 16f
            gravity = Gravity.CENTER
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        root.addView(title)
        root.addView(artist)

        val group = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        seek = makeSeekBar(Color.WHITE, 0x55FFFFFF)
        timeLeft = TextView(this).apply {
            setTextColor(0xCCFFFFFF.toInt())
            textSize = 13f
            gravity = Gravity.CENTER
        }
        timeRight = TextView(this) // no se usa en la vista regular
        group.addView(seek)
        group.addView(timeLeft)
        seekGroup = group
        root.addView(group)

        root.addView(View(this), LinearLayout.LayoutParams(-1, 0, 1f))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        back = textButton("« 10 s") { MediaListenerService.instance?.handle(MediaListenerService.ACT_BACK10) }
        dislike = iconButton(R.drawable.ic_dislike, 40, Color.WHITE) { MediaListenerService.instance?.handle(MediaListenerService.ACT_DISLIKE) }
        val prev = iconButton(R.drawable.ic_prev, 56, Color.WHITE) { MediaListenerService.instance?.handle(MediaListenerService.ACT_PREV) }
        toggle = iconButton(R.drawable.ic_play, 72, Color.WHITE) { MediaListenerService.instance?.handle(MediaListenerService.ACT_TOGGLE) }
        val next = iconButton(R.drawable.ic_next, 56, Color.WHITE) { MediaListenerService.instance?.handle(MediaListenerService.ACT_NEXT) }
        like = iconButton(R.drawable.ic_like, 40, Color.WHITE) { MediaListenerService.instance?.handle(MediaListenerService.ACT_LIKE) }
        fwd = textButton("10 s »") { MediaListenerService.instance?.handle(MediaListenerService.ACT_FWD10) }
        for (v in listOf<View>(back, dislike, prev, toggle, next, like, fwd)) {
            row.addView(v, LinearLayout.LayoutParams(0, -2, 1f))
        }
        root.addView(row)
    }

    // ---------------------------------------------------------------- comun

    override fun onResume() {
        super.onResume()
        MediaListenerService.instance?.onChanged = { runOnUiThread { update() } }
        update()
        ui.post(ticker)
    }

    override fun onPause() {
        ui.removeCallbacks(ticker)
        MediaListenerService.instance?.onChanged = null
        super.onPause()
    }

    private fun update() {
        val s = MediaListenerService.instance
        if (s == null || !s.hasController()) {
            title.text = "Sin reproduccion"
            artist.text = ""
            art.setImageDrawable(null)
            return
        }
        title.text = s.title()
        artist.text = s.artist()
        art.setImageBitmap(s.art())
        toggle.setImageResource(if (s.isPlaying()) R.drawable.ic_pause else R.drawable.ic_play)

        // En la vista dinamica se conserva el hueco (INVISIBLE) para que los controles queden centrados.
        val hidden = if (dynamicMode) View.INVISIBLE else View.GONE
        like.visibility = if (s.hasLike()) View.VISIBLE else hidden
        dislike.visibility = if (s.hasDislike()) View.VISIBLE else hidden

        val slider = if (s.showSlider()) View.VISIBLE else View.GONE
        seekGroup.visibility = slider
        back.visibility = slider
        fwd.visibility = slider

        updateBackground(s.art(), s.color())
        updateProgress()
    }

    /** Fondo de la vista dinamica: la propia portada muy difuminada, como el fondo de iOS. */
    private fun updateBackground(artBmp: Bitmap?, color: Int) {
        val bgView = bg ?: return
        if (artBmp === lastBgArt && color == lastBgColor) return
        lastBgArt = artBmp
        lastBgColor = color
        if (artBmp != null) {
            try {
                val tiny = Bitmap.createScaledBitmap(artBmp, 16, 16, true)
                bgView.setImageBitmap(Bitmap.createScaledBitmap(tiny, 64, 64, true))
                return
            } catch (_: Exception) {
            }
        }
        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        hsv[2] = (hsv[2] * 0.4f).coerceAtLeast(0.06f)
        bgView.setImageDrawable(
            GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(color, Color.HSVToColor(hsv)))
        )
    }

    private fun updateProgress() {
        if (dragging) return
        val s = MediaListenerService.instance ?: return
        val dur = s.durationMs()
        val pos = s.positionMs()
        if (dur > 0) {
            seek.isEnabled = true
            seek.progress = ((pos * 1000) / dur).toInt().coerceIn(0, 1000)
            setTimes(pos, dur)
        } else {
            seek.isEnabled = false
            seek.progress = 0
            timeLeft.text = MediaListenerService.formatTime(pos)
            timeRight.text = ""
        }
    }

    private fun setTimes(pos: Long, dur: Long) {
        if (dynamicMode) {
            timeLeft.text = MediaListenerService.formatTime(pos)
            timeRight.text = "-" + MediaListenerService.formatTime((dur - pos).coerceAtLeast(0))
        } else {
            timeLeft.text = MediaListenerService.formatTime(pos) + " / " + MediaListenerService.formatTime(dur)
        }
    }

    private fun makeSeekBar(fill: Int, track: Int): SeekBar =
        SeekBar(this).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(fill)
            progressBackgroundTintList = ColorStateList.valueOf(track)
            thumbTintList = ColorStateList.valueOf(fill)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val dur = MediaListenerService.instance?.durationMs() ?: 0L
                        setTimes(dur * progress / 1000, dur)
                    }
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {
                    dragging = true
                }

                override fun onStopTrackingTouch(sb: SeekBar?) {
                    val s = MediaListenerService.instance
                    val dur = s?.durationMs() ?: 0L
                    if (s != null && dur > 0 && sb != null) s.seekTo(dur * sb.progress / 1000)
                    dragging = false
                }
            })
        }

    private fun iconButton(res: Int, sizeDp: Int, tint: Int, onClick: () -> Unit): ImageButton =
        ImageButton(this).apply {
            setImageResource(res)
            background = null
            scaleType = ImageView.ScaleType.FIT_CENTER
            setColorFilter(tint)
            val p = dp(sizeDp / 5)
            setPadding(p, p, p, p)
            minimumHeight = dp(sizeDp)
            setOnClickListener { onClick() }
        }

    private fun textButton(label: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, dp(16))
            setOnClickListener { onClick() }
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}

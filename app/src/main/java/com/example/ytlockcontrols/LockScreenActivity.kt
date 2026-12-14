package com.example.ytlockcontrols

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

/**
 * Panel de controles sobre la pantalla bloqueada.
 * Vista "dinamica": portada grande, fondo con el color predominante y controles abajo.
 * Vista "regular": mismo panel con portada pequena y fondo negro.
 */
class LockScreenActivity : Activity() {

    private lateinit var root: LinearLayout
    private lateinit var art: ImageView
    private lateinit var title: TextView
    private lateinit var artist: TextView
    private lateinit var toggle: ImageButton
    private lateinit var like: ImageButton
    private lateinit var dislike: ImageButton
    private lateinit var seek: SeekBar
    private lateinit var time: TextView
    private lateinit var seekGroup: LinearLayout
    private lateinit var back: TextView
    private lateinit var fwd: TextView

    private val ui = Handler(Looper.getMainLooper())
    private var dragging = false
    private var dynamicMode = false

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

        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        dynamicMode = prefs.getString("view", "regular") == "dynamic"

        val pad = dp(24)
        val screenW = resources.displayMetrics.widthPixels
        val coverSize = if (dynamicMode) screenW - 2 * pad else dp(200)

        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(48), pad, dp(36))
        }

        // Portada con esquinas redondeadas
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
        root.addView(art, LinearLayout.LayoutParams(coverSize, coverSize).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })

        // Titulo / artista + me gusta / no me gusta
        val textRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(24), 0, 0)
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        title = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 22f
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        artist = TextView(this).apply {
            setTextColor(0xCCFFFFFF.toInt())
            textSize = 16f
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        texts.addView(title)
        texts.addView(artist)
        textRow.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        dislike = iconButton(R.drawable.ic_dislike, 44) { MediaListenerService.instance?.handle(MediaListenerService.ACT_DISLIKE) }
        like = iconButton(R.drawable.ic_like, 44) { MediaListenerService.instance?.handle(MediaListenerService.ACT_LIKE) }
        textRow.addView(dislike)
        textRow.addView(like)
        root.addView(textRow)

        // Slider y tiempos
        seekGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        seek = SeekBar(this).apply {
            max = 1000
            setPadding(dp(4), dp(16), dp(4), dp(4))
            progressTintList = ColorStateList.valueOf(Color.WHITE)
            progressBackgroundTintList = ColorStateList.valueOf(0x55FFFFFF)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val dur = MediaListenerService.instance?.durationMs() ?: 0L
                        time.text = MediaListenerService.formatTime(dur * progress / 1000) +
                            " / " + MediaListenerService.formatTime(dur)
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
        time = TextView(this).apply {
            setTextColor(0xCCFFFFFF.toInt())
            textSize = 13f
            gravity = Gravity.CENTER
        }
        seekGroup.addView(seek)
        seekGroup.addView(time)
        root.addView(seekGroup)

        // Espacio flexible: empuja los controles al borde inferior
        root.addView(View(this), LinearLayout.LayoutParams(0, 0, 1f).apply {
            width = LinearLayout.LayoutParams.MATCH_PARENT
        })

        // Controles inferiores
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        back = textButton("« 10 s") { MediaListenerService.instance?.handle(MediaListenerService.ACT_BACK10) }
        val prev = iconButton(R.drawable.ic_prev, 64) { MediaListenerService.instance?.handle(MediaListenerService.ACT_PREV) }
        toggle = iconButton(R.drawable.ic_play, 84) { MediaListenerService.instance?.handle(MediaListenerService.ACT_TOGGLE) }
        val next = iconButton(R.drawable.ic_next, 64) { MediaListenerService.instance?.handle(MediaListenerService.ACT_NEXT) }
        fwd = textButton("10 s »") { MediaListenerService.instance?.handle(MediaListenerService.ACT_FWD10) }
        for (v in listOf<View>(back, prev, toggle, next, fwd)) {
            controls.addView(v, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(controls)

        setContentView(root)
    }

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

        like.visibility = if (s.hasLike()) View.VISIBLE else View.GONE
        dislike.visibility = if (s.hasDislike()) View.VISIBLE else View.GONE

        val slider = if (s.showSlider()) View.VISIBLE else View.GONE
        seekGroup.visibility = slider
        back.visibility = slider
        fwd.visibility = slider

        // Fondo: degradado con el color predominante de la portada (vista dinamica) o negro.
        if (dynamicMode) {
            val c = s.color()
            val hsv = FloatArray(3)
            Color.colorToHSV(c, hsv)
            hsv[2] = (hsv[2] * 0.3f).coerceAtLeast(0.06f)
            val bottom = Color.HSVToColor(hsv)
            root.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(c, bottom))
        } else {
            root.setBackgroundColor(Color.BLACK)
        }
        updateProgress()
    }

    private fun updateProgress() {
        if (dragging) return
        val s = MediaListenerService.instance ?: return
        val dur = s.durationMs()
        val pos = s.positionMs()
        if (dur > 0) {
            seek.isEnabled = true
            seek.progress = ((pos * 1000) / dur).toInt().coerceIn(0, 1000)
            time.text = MediaListenerService.formatTime(pos) + " / " + MediaListenerService.formatTime(dur)
        } else {
            seek.isEnabled = false
            seek.progress = 0
            time.text = MediaListenerService.formatTime(pos)
        }
    }

    private fun iconButton(res: Int, sizeDp: Int, onClick: () -> Unit): ImageButton =
        ImageButton(this).apply {
            setImageResource(res)
            background = null
            scaleType = ImageView.ScaleType.FIT_CENTER
            setColorFilter(Color.WHITE)
            val p = dp(sizeDp / 5)
            setPadding(p, p, p, p)
            minimumWidth = dp(sizeDp)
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

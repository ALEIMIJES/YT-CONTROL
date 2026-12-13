package com.example.ytlockcontrols

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

/** Panel de controles que se dibuja encima de la pantalla bloqueada (con slider real de busqueda). */
class LockScreenActivity : Activity() {

    private lateinit var art: ImageView
    private lateinit var title: TextView
    private lateinit var artist: TextView
    private lateinit var toggle: Button
    private lateinit var like: Button
    private lateinit var dislike: Button
    private lateinit var seek: SeekBar
    private lateinit var time: TextView

    private val ui = Handler(Looper.getMainLooper())
    private var dragging = false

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

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }

        art = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        root.addView(art, LinearLayout.LayoutParams(dp(240), dp(240)))

        title = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, 0)
        }
        root.addView(title)

        artist = TextView(this).apply {
            setTextColor(Color.LTGRAY)
            textSize = 15f
            gravity = Gravity.CENTER
        }
        root.addView(artist)

        seek = SeekBar(this).apply {
            max = 1000
            setPadding(dp(8), dp(20), dp(8), dp(4))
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
                    if (s != null && dur > 0 && sb != null) {
                        s.seekTo(dur * sb.progress / 1000)
                    }
                    dragging = false
                }
            })
        }
        root.addView(
            seek,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        time = TextView(this).apply {
            setTextColor(Color.LTGRAY)
            textSize = 13f
            gravity = Gravity.CENTER
        }
        root.addView(time)

        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        }
        dislike = btn("👎") { MediaListenerService.instance?.handle(MediaListenerService.ACT_DISLIKE) }
        val prev = btn("⏮") { MediaListenerService.instance?.handle(MediaListenerService.ACT_PREV) }
        toggle = btn("⏯") { MediaListenerService.instance?.handle(MediaListenerService.ACT_TOGGLE) }
        val next = btn("⏭") { MediaListenerService.instance?.handle(MediaListenerService.ACT_NEXT) }
        like = btn("👍") { MediaListenerService.instance?.handle(MediaListenerService.ACT_LIKE) }
        row1.addView(dislike)
        row1.addView(prev)
        row1.addView(toggle)
        row1.addView(next)
        row1.addView(like)
        root.addView(row1)

        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        row2.addView(btn("« 10 s") { MediaListenerService.instance?.handle(MediaListenerService.ACT_BACK10) })
        row2.addView(btn("10 s »") { MediaListenerService.instance?.handle(MediaListenerService.ACT_FWD10) })
        root.addView(row2)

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
        toggle.text = if (s.isPlaying()) "⏸" else "▶"
        like.visibility = if (s.hasLike()) View.VISIBLE else View.GONE
        dislike.visibility = if (s.hasDislike()) View.VISIBLE else View.GONE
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

    private fun btn(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 20f
            setOnClickListener { onClick() }
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}

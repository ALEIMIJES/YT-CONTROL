package com.example.ytlockcontrols

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** Panel de controles que se dibuja encima de la pantalla bloqueada. */
class LockScreenActivity : Activity() {

    private lateinit var art: ImageView
    private lateinit var title: TextView
    private lateinit var artist: TextView
    private lateinit var toggle: Button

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

        art = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        root.addView(art, LinearLayout.LayoutParams(dp(260), dp(260)))

        title = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding(0, dp(20), 0, 0)
        }
        root.addView(title)

        artist = TextView(this).apply {
            setTextColor(Color.LTGRAY)
            textSize = 15f
            gravity = Gravity.CENTER
        }
        root.addView(artist)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(24), 0, 0)
        }
        val prev = Button(this).apply {
            text = "⏮"
            textSize = 24f
            setOnClickListener { MediaListenerService.instance?.handle(MediaListenerService.ACT_PREV) }
        }
        toggle = Button(this).apply {
            text = "⏯"
            textSize = 24f
            setOnClickListener { MediaListenerService.instance?.handle(MediaListenerService.ACT_TOGGLE) }
        }
        val next = Button(this).apply {
            text = "⏭"
            textSize = 24f
            setOnClickListener { MediaListenerService.instance?.handle(MediaListenerService.ACT_NEXT) }
        }
        row.addView(prev)
        row.addView(toggle)
        row.addView(next)
        root.addView(row)

        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        MediaListenerService.instance?.onChanged = { runOnUiThread { update() } }
        update()
    }

    override fun onPause() {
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
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}

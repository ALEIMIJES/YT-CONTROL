package com.example.ytlockcontrols

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.view.View
import android.widget.Button
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var actionsInfo: TextView
    private val prefs by lazy { getSharedPreferences("prefs", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(32), dp(20), dp(32))
        }

        col.addView(TextView(this).apply {
            text = "YT Lock Controls"
            textSize = 24f
        })

        status = TextView(this).apply {
            textSize = 15f
            setPadding(0, dp(12), 0, dp(12))
        }
        col.addView(status)

        actionsInfo = TextView(this).apply {
            textSize = 12f
            setPadding(0, 0, 0, dp(12))
        }
        col.addView(actionsInfo)

        col.addView(button("1. Dar acceso a notificaciones") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        })
        col.addView(button("2. Permitir notificaciones") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            }
        })
        col.addView(button("3. Quitar limite de bateria") {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        })
        col.addView(button("4. Reiniciar conexion") {
            NotificationListenerService.requestRebind(
                ComponentName(this, MediaListenerService::class.java)
            )
            Toast.makeText(this, "Reconectando...", Toast.LENGTH_SHORT).show()
            status.postDelayed({ updateStatus() }, 1500)
        })

        col.addView(section("Vista"))
        val group = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val rReg = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Regular: notificacion compacta en el bloqueo"
        }
        val rDyn = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Dinamica: portada grande y colores de la cancion (toca la notificacion para abrirla)"
        }
        group.addView(rReg)
        group.addView(rDyn)
        if (prefs.getString("view", "regular") == "dynamic") rDyn.isChecked = true else rReg.isChecked = true
        group.setOnCheckedChangeListener { _, checkedId ->
            prefs.edit().putString("view", if (checkedId == rDyn.id) "dynamic" else "regular").apply()
            MediaListenerService.instance?.refreshNow()
        }
        col.addView(group)

        col.addView(section("Controles"))
        col.addView(switch("Mostrar slider / barra de progreso y saltos de 10 s", "showSlider", true))
        col.addView(switch("Mostrar botones de me gusta y no me gusta", "showLike", true))

        col.addView(section("Comportamiento"))
        col.addView(switch("Controlar cualquier app de musica (no solo YouTube)", "any", false))
        col.addView(switch("Mostrar tambien con el telefono desbloqueado", "showUnlocked", false))
        col.addView(switch("Abrir el panel automaticamente al reproducir con el telefono bloqueado (experimental)", "panel", false))
        col.addView(switch("Usar estilo multimedia del sistema (botones solo al expandir)", "mediastyle", false))

        col.addView(section("Pruebas"))
        col.addView(button("Permiso de pantalla completa (Android 14)") {
            if (Build.VERSION.SDK_INT >= 34) {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                        Uri.parse("package:$packageName")
                    )
                )
            } else {
                Toast.makeText(this, "No hace falta en esta version", Toast.LENGTH_SHORT).show()
            }
        })
        col.addView(button("Probar panel en 10 s (bloquea el telefono)") {
            val s = MediaListenerService.instance
            if (s == null) {
                Toast.makeText(this, "El servicio no esta conectado", Toast.LENGTH_LONG).show()
            } else {
                s.scheduleTestPanel(10_000)
                Toast.makeText(this, "Bloquea el telefono ahora", Toast.LENGTH_LONG).show()
            }
        })

        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    private fun updateStatus() {
        val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
            ?.contains(packageName) == true
        val notif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else true
        val running = MediaListenerService.instance != null
        val session = MediaListenerService.instance?.hasController() == true

        status.text = buildString {
            append("Acceso a notificaciones: ").append(if (enabled) "SI" else "NO").append('\n')
            append("Permiso de notificar: ").append(if (notif) "SI" else "NO").append('\n')
            append("Servicio conectado: ").append(if (running) "SI" else "NO").append('\n')
            append("Sesion de musica detectada: ").append(if (session) "SI" else "NO")
        }

        val info = MediaListenerService.instance?.customActionsInfo().orEmpty()
        actionsInfo.text = "Acciones personalizadas de la sesion (like/dislike):\n" +
            if (info.isEmpty()) "(ninguna detectada; abre la app con musica sonando)" else info
    }

    private fun button(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            transformationMethod = null
            setOnClickListener { onClick() }
        }

    private fun switch(label: String, key: String, def: Boolean): Switch =
        Switch(this).apply {
            text = label
            isChecked = prefs.getBoolean(key, def)
            setPadding(0, dp(12), 0, dp(12))
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(key, checked).apply()
                MediaListenerService.instance?.refreshNow()
            }
        }

    private fun section(label: String): TextView =
        TextView(this).apply {
            text = label
            textSize = 17f
            setPadding(0, dp(20), 0, dp(4))
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}

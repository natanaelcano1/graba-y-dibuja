package com.yudy.grabaydibuja

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Pantalla principal: pide los permisos y arranca la grabación.
 * La grabación y el dibujo ocurren en RecorderService.
 */
class MainActivity : Activity() {

    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        val pad = (24 * d).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad * 2, pad, pad)
            setBackgroundColor(Color.parseColor("#F5F7FA"))
        }

        root.addView(TextView(this).apply {
            text = "Graba y Dibuja"
            textSize = 28f
            setTextColor(Color.parseColor("#1E3A5F"))
            gravity = Gravity.CENTER
        })

        root.addView(TextView(this).apply {
            text = "Graba la pantalla con tu voz y dibuja encima mientras explicas.\n\n" +
                "1. Toca «Iniciar grabación» y acepta los permisos.\n" +
                "2. Aparecerá una barra flotante:\n" +
                "   ✏️ activar/desactivar el lápiz\n" +
                "   ● cambiar color\n" +
                "   ↩ deshacer   🗑 borrar todo\n" +
                "   ⏸ pausar   ⏹ detener y guardar\n" +
                "   ⠿ arrastrar la barra\n\n" +
                "Los videos se guardan en Películas/GrabaYDibuja."
            textSize = 16f
            setTextColor(Color.parseColor("#333333"))
            setPadding(0, pad, 0, pad)
        })

        root.addView(Button(this).apply {
            text = "Iniciar grabación"
            textSize = 18f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = 16 * d
                setColor(Color.parseColor("#E53935"))
            }
            setPadding(pad, pad / 2, pad, pad / 2)
            setOnClickListener { startFlow() }
        })

        status = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.parseColor("#B71C1C"))
            gravity = Gravity.CENTER
            setPadding(0, pad, 0, 0)
        }
        root.addView(status)

        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        if (RecorderService.isRunning) status.text = "Grabación en curso. Usa la barra flotante para detenerla."
    }

    private fun startFlow() {
        if (RecorderService.isRunning) {
            status.text = "Ya hay una grabación en curso."
            return
        }

        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) needed += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT <= 28) needed += Manifest.permission.WRITE_EXTERNAL_STORAGE
        val missing = needed.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQ_PERMS)
            return
        }

        if (!Settings.canDrawOverlays(this)) {
            status.text = "Activa «Mostrar sobre otras apps» para Graba y Dibuja, vuelve y toca Iniciar otra vez."
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }

        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return
        val required = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT <= 28) required += Manifest.permission.WRITE_EXTERNAL_STORAGE
        val ok = required.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        if (ok) startFlow() else status.text = "Sin permiso de micrófono no se puede grabar tu voz."
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode == RESULT_OK && data != null) {
            val i = Intent(this, RecorderService::class.java)
                .setAction(RecorderService.ACTION_START)
                .putExtra(RecorderService.EXTRA_CODE, resultCode)
                .putExtra(RecorderService.EXTRA_DATA, data)
            startForegroundService(i)
            status.text = ""
            moveTaskToBack(true)
        } else {
            status.text = "Cancelaste el permiso para grabar la pantalla."
        }
    }

    companion object {
        private const val REQ_PERMS = 1
        private const val REQ_CAPTURE = 2
    }
}

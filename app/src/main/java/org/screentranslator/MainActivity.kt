package org.screentranslator

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val reqCapture = 1
    private val reqNotifications = 2
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = dp(24)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad * 2, pad, pad)
        }

        root.addView(TextView(this).apply {
            text = "Traductor de pantalla"
            textSize = 26f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })

        root.addView(TextView(this).apply {
            text = "Traduce al español el texto en inglés que aparezca en cualquier app.\n\n" +
                "1. Toca «Iniciar» y concede los permisos.\n" +
                "2. Al compartir pantalla, elige «Pantalla completa» si te lo pregunta.\n" +
                "3. Abre la app que quieras y toca el botón flotante 文A.\n" +
                "4. Toca cualquier parte para cerrar la traducción."
            textSize = 16f
            setPadding(0, pad, 0, pad)
        })

        root.addView(Button(this).apply {
            text = "Iniciar"
            setOnClickListener { start() }
        })

        root.addView(Button(this).apply {
            text = "Detener"
            setOnClickListener {
                startService(
                    Intent(this@MainActivity, CaptureService::class.java)
                        .setAction(CaptureService.ACTION_STOP)
                )
                status.text = "Detenido"
            }
        })

        status = TextView(this).apply {
            textSize = 14f
            setPadding(0, pad, 0, 0)
        }
        root.addView(status)

        setContentView(root)
    }

    private fun start() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Activa «Mostrar sobre otras apps» para esta app y vuelve a tocar Iniciar.",
                Toast.LENGTH_LONG
            ).show()
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), reqNotifications)
            return
        }
        requestCapture()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == reqNotifications) requestCapture()
    }

    private fun requestCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(mpm.createScreenCaptureIntent(), reqCapture)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != reqCapture) return
        if (resultCode == RESULT_OK && data != null) {
            val intent = Intent(this, CaptureService::class.java)
                .putExtra(CaptureService.EXTRA_CODE, resultCode)
                .putExtra(CaptureService.EXTRA_DATA, data)
            startForegroundService(intent)
            status.text = "Activo: usa el botón flotante 文A"
            moveTaskToBack(true)
        } else {
            status.text = "No se concedió el permiso para capturar la pantalla."
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}

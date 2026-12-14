package org.screentranslator

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.math.abs
import kotlin.math.max

class CaptureService : Service() {

    companion object {
        const val ACTION_STOP = "org.screentranslator.STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL = "traductor"
        private const val NOTIF_ID = 1
    }

    private class Item(val box: Rect, val text: String)

    private lateinit var wm: WindowManager
    private val handler = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var button: TextView? = null
    private var resultView: View? = null
    private var busy = false

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private val translator by lazy {
        Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.ENGLISH)
                .setTargetLanguage(TranslateLanguage.SPANISH)
                .build()
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (projection != null) return START_NOT_STICKY

        startForegroundCompat()

        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        val data = intent?.let { readData(it) }
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(code, data)
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                handler.post { stopSelf() }
            }
        }, handler)

        startCapture(mp)
        showButton()
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun readData(i: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else i.getParcelableExtra(EXTRA_DATA)

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Traductor activo", NotificationManager.IMPORTANCE_LOW)
        )
        val stopPi = PendingIntent.getService(
            this, 0,
            Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            "Detener", stopPi
        ).build()
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("Traductor de pantalla activo")
            .setContentText("Toca el botón flotante para traducir")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .addAction(stopAction)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    @Suppress("DEPRECATION")
    private fun startCapture(mp: MediaProjection) {
        val m = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(m)
        val r = ImageReader.newInstance(m.widthPixels, m.heightPixels, PixelFormat.RGBA_8888, 2)
        reader = r
        virtualDisplay = mp.createVirtualDisplay(
            "traductor", m.widthPixels, m.heightPixels, m.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler
        )
    }

    private fun toBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val fullWidth = plane.rowStride / plane.pixelStride
        val bmp = Bitmap.createBitmap(fullWidth, image.height, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(plane.buffer)
        return if (fullWidth != image.width) {
            Bitmap.createBitmap(bmp, 0, 0, image.width, image.height)
        } else bmp
    }

    private fun onButtonTap() {
        if (busy) return
        busy = true
        button?.visibility = View.INVISIBLE
        try { reader?.acquireLatestImage()?.close() } catch (_: Exception) {}
        handler.postDelayed({ grab(0) }, 350)
    }

    private fun grab(attempt: Int) {
        val img = try { reader?.acquireLatestImage() } catch (_: Exception) { null }
        if (img == null) {
            if (attempt < 10) {
                handler.postDelayed({ grab(attempt + 1) }, 120)
            } else {
                toast("No pude capturar la pantalla. Intenta de nuevo.")
                restore()
            }
            return
        }
        val bmp = try { toBitmap(img) } finally { img.close() }
        recognize(bmp)
    }

    private fun recognize(bmp: Bitmap) {
        recognizer.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { text ->
                val blocks = text.textBlocks.filter {
                    it.boundingBox != null && it.text.isNotBlank()
                }
                if (blocks.isEmpty()) {
                    toast("No encontré texto en la pantalla.")
                    restore()
                } else {
                    translateBlocks(blocks.map {
                        Item(it.boundingBox!!, it.text.replace("\n", " "))
                    })
                }
            }
            .addOnFailureListener {
                toast("Error al leer el texto.")
                restore()
            }
    }

    private fun translateBlocks(items: List<Item>) {
        toast("Traduciendo…")
        translator.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener {
                val results = arrayOfNulls<String>(items.size)
                var pending = items.size
                items.forEachIndexed { i, item ->
                    translator.translate(item.text)
                        .addOnSuccessListener { results[i] = it }
                        .addOnFailureListener { results[i] = item.text }
                        .addOnCompleteListener {
                            pending--
                            if (pending == 0) {
                                showResults(items.mapIndexed { idx, it ->
                                    Item(it.box, results[idx] ?: it.text)
                                })
                            }
                        }
                }
            }
            .addOnFailureListener {
                toast("Necesito internet la primera vez para descargar el idioma.")
                restore()
            }
    }

    private fun showButton() {
        val size = dp(56)
        val tv = TextView(this).apply {
            text = "文A"
            gravity = Gravity.CENTER
            textSize = 18f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xDD1565C0.toInt())
            }
        }
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8)
            y = dp(200)
        }

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false
        tv.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = lp.x; startY = lp.y
                    touchX = e.rawX; touchY = e.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - touchX).toInt()
                    val dy = (e.rawY - touchY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) moved = true
                    if (moved) {
                        lp.x = startX + dx
                        lp.y = startY + dy
                        wm.updateViewLayout(v, lp)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) onButtonTap()
                    true
                }
                else -> false
            }
        }
        wm.addView(tv, lp)
        button = tv
    }

    private fun showResults(items: List<Item>) {
        val root = FrameLayout(this)
        root.setOnClickListener { dismissResults() }

        for (item in items) {
            val tv = TextView(this)
            tv.text = item.text
            tv.setTextColor(Color.BLACK)
            tv.setBackgroundColor(0xF2FFFDE7.toInt())
            tv.setPadding(dp(3), dp(1), dp(3), dp(1))
            tv.setAutoSizeTextTypeUniformWithConfiguration(
                8, 20, 1, TypedValue.COMPLEX_UNIT_SP
            )
            val lp = FrameLayout.LayoutParams(
                max(item.box.width(), dp(48)),
                max(item.box.height(), dp(20))
            )
            lp.leftMargin = item.box.left
            lp.topMargin = item.box.top
            root.addView(tv, lp)
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        if (Build.VERSION.SDK_INT >= 28) {
            params.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        wm.addView(root, params)
        resultView = root
    }

    private fun dismissResults() {
        resultView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        resultView = null
        restore()
    }

    private fun restore() {
        button?.visibility = View.VISIBLE
        busy = false
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        resultView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        button?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        virtualDisplay?.release()
        reader?.close()
        projection?.stop()
        recognizer.close()
        translator.close()
        super.onDestroy()
    }
}

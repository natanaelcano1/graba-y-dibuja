package com.yudy.grabaydibuja

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Servicio en primer plano que:
 *  - graba la pantalla + micrófono en un MP4,
 *  - muestra la capa de dibujo y la barra flotante de herramientas.
 */
class RecorderService : Service() {

    private lateinit var wm: WindowManager
    private val handler = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var recorder: MediaRecorder? = null
    private var pfd: ParcelFileDescriptor? = null
    private var outputUri: Uri? = null
    private var outputFile: File? = null

    // Composición: pantalla (ImageReader) + dibujos -> superficie del codificador
    private var imageReader: ImageReader? = null
    private var renderThread: HandlerThread? = null
    private var renderHandler: Handler? = null
    private var encoderSurface: Surface? = null
    private val frameLock = Any()
    private var frameBitmap: Bitmap? = null
    private var copyBuffer: ByteBuffer? = null
    private var videoW = 0
    private var videoH = 0
    private var scaleX = 1f
    private var scaleY = 1f
    @Volatile private var rendering = false

    private var drawingView: DrawingView? = null
    private var drawingParams: WindowManager.LayoutParams? = null
    private var toolbar: LinearLayout? = null
    private var toolbarParams: WindowManager.LayoutParams? = null
    private var timerText: TextView? = null
    private var recText: TextView? = null
    private var blinkOn = true

    private var drawMode = false
    private var paused = false
    private var elapsedMs = 0L
    private var lastTick = 0L
    private var stopping = false

    private val colors = intArrayOf(
        Color.parseColor("#E53935"), // rojo
        Color.parseColor("#FDD835"), // amarillo
        Color.parseColor("#43A047"), // verde
        Color.parseColor("#1E88E5"), // azul
        Color.BLACK,
        Color.WHITE
    )
    private var colorIndex = 0

    // Duración de la tinta: 3 s, 6 s o permanente (0)
    private val holdOptions = intArrayOf(3, 6, 0)
    private var holdIndex = 0

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            handler.post { stopRecording() }
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            if (!paused) elapsedMs += now - lastTick
            lastTick = now
            val s = elapsedMs / 1000
            timerText?.text = String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
            recText?.let { r ->
                if (paused) {
                    r.text = "PAUSA"
                    r.setTextColor(Color.LTGRAY)
                    r.alpha = 1f
                } else {
                    r.text = "● REC"
                    r.setTextColor(Color.parseColor("#FF3B30"))
                    blinkOn = !blinkOn
                    r.alpha = if (blinkOn) 1f else 0.25f
                }
            }
            handler.postDelayed(this, 500)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WindowManager::class.java)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (isRunning) return START_NOT_STICKY
                val code = intent.getIntExtra(EXTRA_CODE, 0)
                val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_DATA)
                }
                startInForeground()
                if (data == null) {
                    fail("No se recibió el permiso de grabación.")
                } else {
                    try {
                        startRecording(code, data)
                    } catch (e: Exception) {
                        fail("No se pudo iniciar la grabación: ${e.message}")
                    }
                }
            }
            ACTION_STOP -> stopRecording()
        }
        return START_NOT_STICKY
    }

    // ---------- Notificación / primer plano ----------

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Grabación", NotificationManager.IMPORTANCE_LOW)
        )
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, RecorderService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        @Suppress("DEPRECATION")
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Graba y Dibuja")
            .setContentText("Grabando pantalla y micrófono")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Detener", stopIntent).build())
            .build()

        when {
            Build.VERSION.SDK_INT >= 30 -> startForeground(
                NOTIF_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
            Build.VERSION.SDK_INT >= 29 -> startForeground(
                NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
            else -> startForeground(NOTIF_ID, notification)
        }
    }

    // ---------- Grabación ----------

    private fun screenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(m)
            m.widthPixels to m.heightPixels
        }
    }

    /** Ajusta el tamaño a algo que cualquier codificador H.264 acepte. */
    private fun videoSize(): Pair<Int, Int> {
        val (w, h) = screenSize()
        val long = maxOf(w, h).toFloat()
        val short = minOf(w, h).toFloat()
        val scale = minOf(1f, 1920f / long, 1080f / short)
        fun r16(v: Float) = maxOf(16, (v / 16).toInt() * 16)
        return r16(w * scale) to r16(h * scale)
    }

    private fun startRecording(code: Int, data: Intent) {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mp = mpm.getMediaProjection(code, data)
            ?: throw IllegalStateException("permiso de pantalla inválido")
        mp.registerCallback(projectionCallback, handler)
        projection = mp

        val (w, h) = videoSize()
        val name = "GrabaYDibuja_" +
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"

        @Suppress("DEPRECATION")
        val rec = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
        recorder = rec

        rec.setAudioSource(MediaRecorder.AudioSource.MIC)
        rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)

        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/GrabaYDibuja")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("no se pudo crear el archivo de video")
            outputUri = uri
            val fd = contentResolver.openFileDescriptor(uri, "w")
                ?: throw IllegalStateException("no se pudo abrir el archivo de video")
            pfd = fd
            rec.setOutputFile(fd.fileDescriptor)
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "GrabaYDibuja")
            dir.mkdirs()
            val f = File(dir, name)
            outputFile = f
            rec.setOutputFile(f.absolutePath)
        }

        rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        rec.setAudioSamplingRate(44100)
        rec.setAudioEncodingBitRate(128_000)
        rec.setVideoSize(w, h)
        rec.setVideoFrameRate(30)
        rec.setVideoEncodingBitRate(6_000_000)
        rec.prepare()

        videoW = w; videoH = h
        val (screenW, screenH) = screenSize()
        scaleX = w.toFloat() / screenW
        scaleY = h.toFloat() / screenH
        encoderSurface = rec.surface

        val thread = HandlerThread("GrabaYDibujaRender").also { it.start() }
        renderThread = thread
        val rh = Handler(thread.looper)
        renderHandler = rh

        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        imageReader = reader
        reader.setOnImageAvailableListener({ r -> copyFrame(r) }, rh)

        virtualDisplay = mp.createVirtualDisplay(
            "GrabaYDibuja", w, h, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, null
        )
        rec.start()
        rendering = true
        rh.post(renderTick)

        isRunning = true
        elapsedMs = 0
        lastTick = System.currentTimeMillis()
        showOverlay()
        handler.post(tick)
    }

    /** Copia el último cuadro de la pantalla a un Bitmap. */
    private fun copyFrame(r: ImageReader) {
        val img = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return
        try {
            val plane = img.planes[0]
            val bw = plane.rowStride / plane.pixelStride
            val h = videoH
            val needed = bw * h * 4
            val src = plane.buffer
            synchronized(frameLock) {
                var bmp = frameBitmap
                if (bmp == null || bmp.width != bw || bmp.height != h) {
                    bmp = Bitmap.createBitmap(bw, h, Bitmap.Config.ARGB_8888)
                    frameBitmap = bmp
                }
                if (src.remaining() >= needed) {
                    bmp!!.copyPixelsFromBuffer(src)
                } else {
                    var tmp = copyBuffer
                    if (tmp == null || tmp.capacity() != needed) {
                        tmp = ByteBuffer.allocateDirect(needed)
                        copyBuffer = tmp
                    }
                    tmp!!.clear()
                    tmp.put(src)
                    tmp.rewind()
                    bmp!!.copyPixelsFromBuffer(tmp)
                }
            }
        } catch (_: Exception) {
        } finally {
            img.close()
        }
    }

    /** Dibuja ~25 cuadros por segundo: pantalla + trazos del lápiz. */
    private val renderTick = object : Runnable {
        private val dst = Rect()
        private val srcRect = Rect()
        override fun run() {
            if (!rendering) return
            val surface = encoderSurface ?: return
            try {
                val c = surface.lockHardwareCanvas()
                try {
                    c.drawColor(Color.BLACK)
                    synchronized(frameLock) {
                        frameBitmap?.let {
                            srcRect.set(0, 0, videoW, videoH)
                            dst.set(0, 0, videoW, videoH)
                            c.drawBitmap(it, srcRect, dst, null)
                        }
                    }
                    drawingView?.drawIntoVideo(c, scaleX, scaleY)
                } finally {
                    surface.unlockCanvasAndPost(c)
                }
            } catch (_: Exception) {
            }
            renderHandler?.postDelayed(this, 40)
        }
    }

    /** Detiene el hilo de dibujo y espera a que termine el cuadro en curso. */
    private fun stopRendering() {
        rendering = false
        val rh = renderHandler ?: return
        rh.removeCallbacksAndMessages(null)
        val latch = CountDownLatch(1)
        rh.post { latch.countDown() }
        try { latch.await(1, TimeUnit.SECONDS) } catch (_: Exception) {}
    }

    private fun releaseRendering() {
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
        renderThread?.quitSafely()
        renderThread = null
        renderHandler = null
        encoderSurface = null
        synchronized(frameLock) {
            frameBitmap?.recycle()
            frameBitmap = null
        }
        copyBuffer = null
    }

    private fun stopRecording() {
        if (stopping) return
        stopping = true
        handler.removeCallbacks(tick)
        stopRendering()
        removeOverlay()

        var saved = false
        try {
            recorder?.stop()
            saved = true
        } catch (_: Exception) {
            // stop() falla si no alcanzó a grabar nada
        }
        try { recorder?.reset(); recorder?.release() } catch (_: Exception) {}
        recorder = null
        virtualDisplay?.release(); virtualDisplay = null
        releaseRendering()
        projection?.let {
            try { it.unregisterCallback(projectionCallback) } catch (_: Exception) {}
            try { it.stop() } catch (_: Exception) {}
        }
        projection = null
        try { pfd?.close() } catch (_: Exception) {}
        pfd = null

        outputUri?.let { uri ->
            if (saved) {
                val v = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                contentResolver.update(uri, v, null, null)
            } else {
                contentResolver.delete(uri, null, null)
            }
        }
        outputFile?.let { f ->
            if (saved) {
                @Suppress("DEPRECATION")
                sendBroadcast(Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, Uri.fromFile(f)))
            } else f.delete()
        }

        Toast.makeText(
            this,
            if (saved) "Video guardado en Películas/GrabaYDibuja" else "La grabación quedó vacía y no se guardó",
            Toast.LENGTH_LONG
        ).show()

        isRunning = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun fail(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        stopRendering()
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        virtualDisplay?.release(); virtualDisplay = null
        releaseRendering()
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        try { pfd?.close() } catch (_: Exception) {}
        outputUri?.let { contentResolver.delete(it, null, null) }
        isRunning = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---------- Capa de dibujo y barra flotante ----------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun overlayType() = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

    @SuppressLint("ClickableViewAccessibility")
    private fun showOverlay() {
        // 1) Capa de dibujo a pantalla completa (deja pasar los toques cuando el lápiz está apagado)
        val dv = DrawingView(this).apply {
            color = colors[colorIndex]
            holdSeconds = holdOptions[holdIndex]
        }
        val dParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            drawingFlags(false),
            PixelFormat.TRANSLUCENT
        )
        wm.addView(dv, dParams)
        drawingView = dv
        drawingParams = dParams

        // 2) Barra de herramientas
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.argb(200, 20, 20, 30))
            }
        }

        val handle = tool("⠿")
        val timer = TextView(this).apply {
            text = "00:00"; textSize = 12f; setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        timerText = timer
        val rec = TextView(this).apply {
            text = "● REC"; textSize = 11f
            setTextColor(Color.parseColor("#FF3B30"))
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, 0)
        }
        recText = rec
        val pen = tool("✏️")
        val color = tool("●").apply { setTextColor(colors[colorIndex]) }
        val ink = tool(holdLabel()).apply { textSize = 14f }
        val undo = tool("↩")
        val clear = tool("🗑")
        val pause = tool("⏸")
        val stop = tool("⏹")

        pen.setOnClickListener {
            drawMode = !drawMode
            setDrawMode(drawMode)
            (pen.background as GradientDrawable).setColor(
                if (drawMode) Color.parseColor("#E53935") else Color.TRANSPARENT
            )
        }
        color.setOnClickListener {
            colorIndex = (colorIndex + 1) % colors.size
            color.setTextColor(colors[colorIndex])
            drawingView?.color = colors[colorIndex]
        }
        ink.setOnClickListener {
            holdIndex = (holdIndex + 1) % holdOptions.size
            ink.text = holdLabel()
            drawingView?.holdSeconds = holdOptions[holdIndex]
            Toast.makeText(
                this,
                if (holdOptions[holdIndex] == 0) "Tinta permanente"
                else "La tinta se borra a los ${holdOptions[holdIndex]} segundos",
                Toast.LENGTH_SHORT
            ).show()
        }
        undo.setOnClickListener { drawingView?.undo() }
        clear.setOnClickListener { drawingView?.clear() }
        pause.setOnClickListener {
            val r = recorder ?: return@setOnClickListener
            try {
                if (paused) { r.resume(); paused = false; pause.text = "⏸" }
                else { r.pause(); paused = true; pause.text = "▶" }
            } catch (_: Exception) {}
        }
        stop.setOnClickListener { stopRecording() }

        listOf(handle, rec, timer, pen, color, ink, undo, clear, pause, stop).forEach { bar.addView(it) }

        val tParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8); y = dp(120)
        }

        // Arrastrar la barra desde el asa ⠿
        var startX = 0; var startY = 0; var touchX = 0f; var touchY = 0f
        handle.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = tParams.x; startY = tParams.y
                    touchX = e.rawX; touchY = e.rawY
                }
                MotionEvent.ACTION_MOVE -> {
                    tParams.x = startX + (e.rawX - touchX).toInt()
                    tParams.y = startY + (e.rawY - touchY).toInt()
                    wm.updateViewLayout(bar, tParams)
                }
            }
            true
        }

        wm.addView(bar, tParams)
        toolbar = bar
        toolbarParams = tParams
    }

    private fun holdLabel() = if (holdOptions[holdIndex] == 0) "∞" else "${holdOptions[holdIndex]}s"

    private fun tool(label: String) = TextView(this).apply {
        text = label
        textSize = 20f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        val s = dp(44)
        layoutParams = LinearLayout.LayoutParams(s, s).apply { topMargin = dp(2) }
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.TRANSPARENT)
        }
    }

    private fun drawingFlags(touchable: Boolean): Int {
        var f = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (!touchable) f = f or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        return f
    }

    private fun setDrawMode(on: Boolean) {
        val dv = drawingView ?: return
        val p = drawingParams ?: return
        p.flags = drawingFlags(on)
        wm.updateViewLayout(dv, p)
    }

    private fun removeOverlay() {
        drawingView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        toolbar?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        drawingView = null
        toolbar = null
        timerText = null
        recText = null
    }

    override fun onDestroy() {
        if (isRunning) stopRecording()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.yudy.grabaydibuja.START"
        const val ACTION_STOP = "com.yudy.grabaydibuja.STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL_ID = "grabacion"
        private const val NOTIF_ID = 1

        @Volatile
        var isRunning = false
            private set
    }
}

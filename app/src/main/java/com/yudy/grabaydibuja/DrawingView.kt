package com.yudy.grabaydibuja

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View

/**
 * Capa transparente sobre toda la pantalla donde se dibuja con el dedo.
 * En modo "tinta que se borra" cada trazo dura [holdMs] y luego se desvanece en [fadeMs].
 */
class DrawingView(context: Context) : View(context) {

    private class Stroke(
        val path: Path,
        val color: Int,
        val width: Float,
        val fades: Boolean,
        val holdMs: Long
    ) {
        var endTime = 0L // 0 mientras se está dibujando
    }

    private val strokes = mutableListOf<Stroke>()
    private var current: Stroke? = null
    private var lastX = 0f
    private var lastY = 0f

    var color: Int = Color.RED
    var strokeWidthPx: Float = 6f * resources.displayMetrics.density

    /** Segundos que dura el trazo antes de borrarse; 0 = permanente. */
    var holdSeconds: Int = 3
    private val fadeMs = 800L

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    /** Posición de esta capa en la pantalla (para ubicar los trazos en el video). */
    @Volatile var screenOffX = 0f
        private set
    @Volatile var screenOffY = 0f
        private set

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        screenOffX = loc[0].toFloat()
        screenOffY = loc[1].toFloat()
    }

    /** Dibuja los trazos. Devuelve true si hay trazos que se están desvaneciendo. */
    private fun drawStrokes(canvas: Canvas, p: Paint, removeExpired: Boolean): Boolean {
        val now = SystemClock.uptimeMillis()
        var animating = false
        synchronized(strokes) {
            val it = strokes.iterator()
            while (it.hasNext()) {
                val s = it.next()
                var alpha = 1f
                if (s.fades && s.endTime > 0) {
                    val age = now - s.endTime
                    if (age >= s.holdMs + fadeMs) {
                        if (removeExpired) it.remove()
                        continue
                    }
                    if (age > s.holdMs) alpha = 1f - (age - s.holdMs).toFloat() / fadeMs
                    animating = true
                } else if (s.fades) {
                    animating = true
                }
                // Halo suave (efecto marcador/láser) + trazo principal
                p.color = s.color
                p.alpha = (70 * alpha).toInt()
                p.strokeWidth = s.width * 2.6f
                canvas.drawPath(s.path, p)
                p.color = s.color
                p.alpha = (255 * alpha).toInt()
                p.strokeWidth = s.width
                canvas.drawPath(s.path, p)
            }
        }
        return animating
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (drawStrokes(canvas, paint, true)) postInvalidateOnAnimation()
    }

    private val videoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    /**
     * Pinta los trazos dentro de un cuadro del video (se llama desde el hilo de grabación).
     * sx/sy convierten coordenadas de pantalla a coordenadas del video.
     */
    fun drawIntoVideo(canvas: Canvas, sx: Float, sy: Float) {
        canvas.save()
        canvas.scale(sx, sy)
        canvas.translate(screenOffX, screenOffY)
        drawStrokes(canvas, videoPaint, false)
        canvas.restore()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val s = Stroke(
                    Path().apply { moveTo(x, y) }, color, strokeWidthPx,
                    holdSeconds > 0, holdSeconds * 1000L
                )
                current = s
                synchronized(strokes) { strokes.add(s) }
                lastX = x; lastY = y
            }
            MotionEvent.ACTION_MOVE -> {
                synchronized(strokes) {
                    current?.path?.quadTo(lastX, lastY, (x + lastX) / 2, (y + lastY) / 2)
                }
                lastX = x; lastY = y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                synchronized(strokes) {
                    current?.let {
                        it.path.lineTo(x, y)
                        it.endTime = SystemClock.uptimeMillis()
                    }
                }
                current = null
            }
        }
        invalidate()
        return true
    }

    fun undo() {
        synchronized(strokes) {
            if (strokes.isNotEmpty()) strokes.removeAt(strokes.lastIndex)
        }
        invalidate()
    }

    fun clear() {
        synchronized(strokes) { strokes.clear() }
        invalidate()
    }
}

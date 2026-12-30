package com.example.clicker

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.*
import android.os.Handler
import android.os.Looper
import android.view.*
import android.view.accessibility.AccessibilityEvent
import android.widget.*
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import java.util.concurrent.Executors

class ClickService : AccessibilityService() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var windows: WindowManager
    private lateinit var panel: LinearLayout
    private lateinit var startButton: Button
    private var target: Bitmap? = null
    private var selector: View? = null
    private var running = false
    private var session = 0

    override fun onServiceConnected() {
        OpenCVLoader.initLocal()
        windows = getSystemService(WindowManager::class.java)
        startButton = Button(this).apply { text = "Start"; setOnClickListener { toggle() } }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(Button(context).apply { text = "Target"; setOnClickListener { selectTarget() } })
            addView(startButton)
        }
        val params = overlayParams(WindowManager.LayoutParams.WRAP_CONTENT)
        params.gravity = Gravity.END or Gravity.CENTER_VERTICAL
        windows.addView(panel, params)
    }

    private fun overlayParams(size: Int) = WindowManager.LayoutParams(
        size, size,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    ).apply {
        layoutInDisplayCutoutMode =
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }

    private fun capture(done: (Bitmap?) -> Unit) {
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                val buffer = result.hardwareBuffer
                val bitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                    ?.copy(Bitmap.Config.ARGB_8888, false)
                buffer.close()
                done(bitmap)
            }
            override fun onFailure(errorCode: Int) = done(null)
        })
    }

    private fun selectTarget() {
        if (running) toggle()
        if (selector != null) return
        panel.visibility = View.INVISIBLE
        main.postDelayed({
            capture { shot ->
                if (shot == null) {
                    panel.visibility = View.VISIBLE
                    toast("Screenshot failed, try again")
                } else showSelector(shot)
            }
        }, 500)
    }

    private fun showSelector(shot: Bitmap) {
        val view = object : View(this) {
            val box = RectF()
            val crop = Rect()
            var startX = 0
            var startY = 0
            val paint = Paint().apply {
                color = Color.RED; style = Paint.Style.STROKE; strokeWidth = 4f
            }
            override fun onDraw(canvas: Canvas) {
                canvas.drawBitmap(shot, 0f, 0f, null)
                canvas.drawRect(box, paint)
            }
            override fun onTouchEvent(e: MotionEvent): Boolean {
                val x = e.rawX.toInt().coerceIn(0, shot.width)
                val y = e.rawY.toInt().coerceIn(0, shot.height)
                if (e.action == MotionEvent.ACTION_DOWN) {
                    startX = x; startY = y; box.set(e.x, e.y, e.x, e.y)
                }
                box.right = e.x; box.bottom = e.y
                crop.set(minOf(startX, x), minOf(startY, y), maxOf(startX, x), maxOf(startY, y))
                invalidate()
                if (e.action == MotionEvent.ACTION_UP) {
                    if (crop.width() > 10 && crop.height() > 10) {
                        target = Bitmap.createBitmap(shot, crop.left, crop.top, crop.width(), crop.height())
                        toast("Target saved")
                    }
                    windows.removeView(this)
                    selector = null
                    panel.visibility = View.VISIBLE
                }
                return true
            }
        }
        selector = view
        val params = overlayParams(WindowManager.LayoutParams.MATCH_PARENT)
        params.gravity = Gravity.TOP or Gravity.START
        windows.addView(view, params)
    }

    private fun toggle() {
        if (!running && target == null) return toast("Select a target first")
        running = !running
        session++
        startButton.text = if (running) "Stop" else "Start"
        if (running) scan(session)
    }

    private fun scan(id: Int) {
        if (!running || id != session) return
        val template = target ?: return
        capture { shot ->
            if (shot != null) worker.execute {
                val spot = find(shot, template)
                main.post { if (running && id == session && spot != null) tap(spot) }
            }
            main.postDelayed({ scan(id) }, 1500)
        }
    }

    private fun gray(bitmap: Bitmap) = Mat().also {
        Utils.bitmapToMat(bitmap, it)
        Imgproc.cvtColor(it, it, Imgproc.COLOR_RGBA2GRAY)
    }

    private fun find(shot: Bitmap, template: Bitmap): PointF? {
        if (template.width > shot.width || template.height > shot.height) return null
        val screen = gray(shot)
        val wanted = gray(template)
        val result = Mat()
        Imgproc.matchTemplate(screen, wanted, result, Imgproc.TM_CCOEFF_NORMED)
        val best = Core.minMaxLoc(result)
        screen.release(); wanted.release(); result.release()
        if (best.maxVal < 0.85) return null
        return PointF(
            best.maxLoc.x.toFloat() + template.width / 2f,
            best.maxLoc.y.toFloat() + template.height / 2f
        )
    }

    private fun tap(point: PointF) {
        val path = Path().apply { moveTo(point.x, point.y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 60)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    override fun onUnbind(intent: Intent?): Boolean {
        running = false
        main.removeCallbacksAndMessages(null)
        selector?.let { windows.removeView(it) }
        selector = null
        windows.removeView(panel)
        return false
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
}

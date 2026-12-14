package com.nautymac.picostereo

import android.app.Activity
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * A self-test for the stereo screen that needs no PC and no video file.
 *
 * It draws a moving test picture into the screen's surface, either as a side-by-side pair
 * (the left eye should see only "L" on red, the right eye only "R" on blue) or as a flat
 * picture handed to the headset's own 2D-to-3D converter. Started from the app's settings, or
 * with: adb shell am start -n <package>/com.nautymac.picostereo.PicoStereoTestActivity --es mode sbs
 * (modes: sbs, tb, mono, convert).
 */
class PicoStereoTestActivity : Activity() {

    private var screen: PicoScreen? = null
    private var painter: HandlerThread? = null
    private var status: TextView? = null
    @Volatile private var drawing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val column =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setBackgroundColor(Color.BLACK)
                setPadding(48, 48, 48, 48)
            }
        status =
            TextView(this).apply {
                setTextColor(Color.WHITE)
                textSize = 18f
                gravity = Gravity.CENTER
                setText(R.string.picostereo_test_intro)
            }
        column.addView(status)
        for ((mode, label) in MODES) {
            column.addView(
                Button(this).apply {
                    setText(label)
                    setOnClickListener { start(mode) }
                }
            )
        }
        column.addView(
            Button(this).apply {
                setText(R.string.picostereo_test_close)
                setOnClickListener { finish() }
            }
        )
        setContentView(column)
        intent.getStringExtra("mode")?.let { start(it) }
    }

    private fun start(mode: String) {
        stop()
        val convert = mode == "convert"
        val layout =
            when (mode) {
                "sbs" -> PicoScreen.LAYOUT_SBS
                "tb" -> PicoScreen.LAYOUT_TB
                else -> PicoScreen.LAYOUT_MONO
            }
        val config =
            PicoScreen.Config(WIDTH, HEIGHT, WIDTH.toFloat() / HEIGHT, layout, convert, true, RATE)
        Log.i(PicoStereo.TAG, "self-test: $mode")
        status?.text = getString(R.string.picostereo_test_running, mode)
        screen =
            PicoStereo.open(
                this,
                config,
                object : PicoScreen.Listener {
                    override fun onSurfaceReady(surface: Surface, width: Int, height: Int) {
                        paint(surface, width, height, layout)
                    }

                    override fun onSurfaceLost() {
                        stopPainting()
                    }

                    override fun onScreenClosed() {
                        stopPainting()
                        screen = null
                        status?.setText(R.string.picostereo_test_intro)
                    }

                    override fun onConverterFailed(reason: String): Boolean {
                        Log.w(PicoStereo.TAG, "self-test: converter failed: $reason")
                        runOnUiThread {
                            status?.text = getString(R.string.picostereo_test_no_converter, reason)
                        }
                        return true
                    }

                    override fun onKeyEvent(event: KeyEvent) = false

                    override fun onMotionEvent(event: MotionEvent) = false
                },
            )
    }

    /** Draws the test picture on a thread of its own until told to stop. */
    private fun paint(surface: Surface, width: Int, height: Int, layout: Int) {
        stopPainting()
        val thread = HandlerThread("pico-test-paint").apply { start() }
        painter = thread
        drawing = true
        val handler = Handler(thread.looper)
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
        val fill = Paint()
        var frame = 0
        val period = (1000f / RATE).toLong()
        handler.post(
            object : Runnable {
                override fun run() {
                    if (!drawing || !surface.isValid) return
                    try {
                        val canvas = surface.lockHardwareCanvas()
                        try {
                            draw(canvas, width, height, layout, frame, text, fill)
                        } finally {
                            surface.unlockCanvasAndPost(canvas)
                        }
                        frame++
                        if (frame == 1 || frame % 300 == 0) {
                            Log.i(PicoStereo.TAG, "self-test: $frame frames drawn")
                        }
                    } catch (e: Throwable) {
                        Log.w(PicoStereo.TAG, "self-test: drawing stopped", e)
                        drawing = false
                        return
                    }
                    handler.postDelayed(this, period)
                }
            }
        )
    }

    private fun draw(
        canvas: Canvas,
        width: Int,
        height: Int,
        layout: Int,
        frame: Int,
        text: Paint,
        fill: Paint,
    ) {
        when (layout) {
            PicoScreen.LAYOUT_SBS -> {
                eye(canvas, 0f, 0f, width / 2f, height.toFloat(), "L", LEFT, frame, -1, text, fill)
                eye(canvas, width / 2f, 0f, width / 2f, height.toFloat(), "R", RIGHT, frame, 1, text, fill)
            }
            PicoScreen.LAYOUT_TB -> {
                eye(canvas, 0f, 0f, width.toFloat(), height / 2f, "L", LEFT, frame, -1, text, fill)
                eye(canvas, 0f, height / 2f, width.toFloat(), height / 2f, "R", RIGHT, frame, 1, text, fill)
            }
            else -> eye(canvas, 0f, 0f, width.toFloat(), height.toFloat(), "2D", FLAT, frame, 0, text, fill)
        }
    }

    /**
     * One eye's picture: a label, a counter, a bar that moves, and a disc that sits a little to
     * one side in each eye so that the pair shows depth.
     */
    private fun eye(
        canvas: Canvas,
        left: Float,
        top: Float,
        w: Float,
        h: Float,
        label: String,
        colour: Int,
        frame: Int,
        side: Int,
        text: Paint,
        fill: Paint,
    ) {
        canvas.save()
        canvas.clipRect(left, top, left + w, top + h)
        canvas.drawColor(colour)
        fill.color = Color.WHITE
        val bar = left + (frame * 6 % w.toInt())
        canvas.drawRect(bar, top, bar + w * 0.02f, top + h, fill)
        // An eye that is half as wide (or half as tall) as the picture is stretched back when
        // shown, so shapes and letters are drawn squeezed by the same amount.
        val squeeze = (w / h) / (16f / 9f)
        fill.color = Color.YELLOW
        val cx = left + w / 2f + side * w * 0.015f
        val cy = top + h * 0.72f
        val radius = h * 0.12f
        canvas.drawOval(cx - radius * squeeze, cy - radius, cx + radius * squeeze, cy + radius, fill)
        text.color = Color.WHITE
        text.textSize = h * 0.3f
        text.textScaleX = squeeze
        canvas.drawText(label, left + w / 2f, top + h * 0.42f, text)
        text.textSize = h * 0.08f
        canvas.drawText("frame $frame", left + w / 2f, top + h * 0.56f, text)
        canvas.restore()
    }

    private fun stopPainting() {
        drawing = false
        painter?.quitSafely()
        painter = null
    }

    private fun stop() {
        stopPainting()
        screen?.close()
        screen = null
    }

    override fun onDestroy() {
        stop()
        super.onDestroy()
    }

    private companion object {
        const val WIDTH = 1920
        const val HEIGHT = 1080
        const val RATE = 30f
        const val LEFT = 0xFF8A1C1C.toInt()
        const val RIGHT = 0xFF1C2E8A.toInt()
        const val FLAT = 0xFF1C5A2E.toInt()

        val MODES =
            listOf(
                "sbs" to R.string.picostereo_test_sbs,
                "tb" to R.string.picostereo_test_tb,
                "mono" to R.string.picostereo_test_mono,
                "convert" to R.string.picostereo_test_convert,
            )
    }
}

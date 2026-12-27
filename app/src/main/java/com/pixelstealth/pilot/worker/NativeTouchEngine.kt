package com.pixelstealth.pilot.worker

import android.os.Handler
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.webkit.WebView
import java.security.SecureRandom
import kotlin.math.pow

class NativeTouchEngine(private val handler: Handler) {
    private val rng = SecureRandom()
    private val pending = mutableListOf<Runnable>()

    fun cancelAll() {
        pending.forEach { handler.removeCallbacks(it) }
        pending.clear()
    }

    private fun schedule(delayMs: Long, block: () -> Unit) {
        lateinit var r: Runnable
        r = Runnable {
            pending.remove(r)
            block()
        }
        pending.add(r)
        handler.postDelayed(r, delayMs)
    }

    private fun buildFingerEvent(
        downTime: Long,
        eventTime: Long,
        action: Int,
        x: Float,
        y: Float,
        pressure: Float
    ): MotionEvent {
        val props = arrayOf(
            MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        )
        val coords = arrayOf(
            MotionEvent.PointerCoords().apply {
                this.x = x
                this.y = y
                this.pressure = pressure
                this.size = 0.09f + rng.nextFloat() * 0.07f
                this.touchMajor = 18f + rng.nextFloat() * 14f
                this.touchMinor = 14f + rng.nextFloat() * 10f
            }
        )
        return MotionEvent.obtain(
            downTime,
            eventTime,
            action,
            1,
            props,
            coords,
            0,
            0,
            1.0f,
            1.0f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        )
    }

    private fun dispatchSafe(webView: WebView, ev: MotionEvent) {
        try {
            webView.dispatchTouchEvent(ev)
        } finally {
            ev.recycle()
        }
    }

    fun dispatchCurvedSwipe(
        webView: WebView,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = (240L + rng.nextInt(190)),
        onComplete: () -> Unit
    ) {
        val steps = 10 + rng.nextInt(6)
        val ctrlX = ((startX + endX) * 0.5f) + ((rng.nextFloat() - 0.5f) * 68f)
        val ctrlY = ((startY + endY) * 0.5f) + ((rng.nextFloat() - 0.5f) * 30f)
        val basePressure = 0.42f + rng.nextFloat() * 0.24f
        val downTime = SystemClock.uptimeMillis()

        dispatchSafe(webView, buildFingerEvent(downTime, downTime, MotionEvent.ACTION_DOWN, startX, startY, basePressure))

        for (i in 1..steps) {
            val frac = i.toFloat() / steps.toFloat()
            val t = 1f - (1f - frac).pow(3)
            val omt = 1f - t
            val bx = (omt * omt * startX) + (2f * omt * t * ctrlX) + (t * t * endX) + ((rng.nextFloat() - 0.5f) * 2.2f)
            val by = (omt * omt * startY) + (2f * omt * t * ctrlY) + (t * t * endY) + ((rng.nextFloat() - 0.5f) * 2.2f)
            val stepDelay = (durationMs * frac).toLong().coerceAtLeast(14L * i)
            val p = (basePressure + ((rng.nextFloat() - 0.5f) * 0.08f)).coerceIn(0.25f, 0.85f)

            schedule(stepDelay) {
                val now = SystemClock.uptimeMillis()
                dispatchSafe(webView, buildFingerEvent(downTime, now, MotionEvent.ACTION_MOVE, bx, by, p))
            }
        }

        val upDelay = durationMs + 18L + rng.nextInt(25)
        schedule(upDelay) {
            val now = SystemClock.uptimeMillis()
            dispatchSafe(webView, buildFingerEvent(downTime, now, MotionEvent.ACTION_UP, endX, endY, 0.0f))
            schedule(90L + rng.nextInt(70)) {
                onComplete()
            }
        }
    }

    fun dispatchHumanTap(
        webView: WebView,
        viewX: Float,
        viewY: Float,
        onComplete: () -> Unit
    ) {
        val downTime = SystemClock.uptimeMillis()
        val p0 = 0.45f + rng.nextFloat() * 0.28f
        val jitterX = viewX + ((rng.nextFloat() - 0.5f) * 3.0f)
        val jitterY = viewY + ((rng.nextFloat() - 0.5f) * 3.0f)
        val moveDelay = 20L + rng.nextInt(32)
        val upDelay = moveDelay + 25L + rng.nextInt(55)

        dispatchSafe(webView, buildFingerEvent(downTime, downTime, MotionEvent.ACTION_DOWN, viewX, viewY, p0))

        schedule(moveDelay) {
            val now = SystemClock.uptimeMillis()
            dispatchSafe(webView, buildFingerEvent(downTime, now, MotionEvent.ACTION_MOVE, jitterX, jitterY, p0))
        }

        schedule(upDelay) {
            val now = SystemClock.uptimeMillis()
            dispatchSafe(webView, buildFingerEvent(downTime, now, MotionEvent.ACTION_UP, jitterX, jitterY, 0.0f))
            schedule(80L + rng.nextInt(60)) {
                onComplete()
            }
        }
    }
}

package com.ottojimb.locker

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.ImageView
import java.io.File
import java.util.concurrent.Executors

/**
 * Shows the user's image in an accessibility overlay when Bigme's sleep screen appears, so the
 * e-ink panel keeps it. By default the overlay is an opaque, recent "screenshot + image" composite;
 * in direct mode it is just the image, translucent over the live screen, with no screenshots.
 */
class LockerService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val loader = Executors.newSingleThreadExecutor()
    private lateinit var power: PowerManager
    private lateinit var keyguard: KeyguardManager
    private lateinit var windowManager: WindowManager

    private var overlay: Bitmap? = null
    private var composite: Bitmap? = null
    private var overlayView: View? = null
    private var captureInFlight = false
    private var screenOffAt = 0L
    private var sleepPending = false

    private val captureRunnable = Runnable { capture(force = false, onDone = null) }
    private val sleepFallback = Runnable { showForSleep("fallback timeout") }
    private val periodicRunnable = object : Runnable {
        override fun run() {
            if (canCaptureNow()) capture(force = false, onDone = null)
            handler.postDelayed(this, PERIODIC_MS)
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> onScreenOff()
                Intent.ACTION_SCREEN_ON -> onScreenOn()
                Intent.ACTION_USER_PRESENT -> scheduleCapture()
            }
        }
    }

    override fun onServiceConnected() {
        power = getSystemService(PowerManager::class.java)
        keyguard = getSystemService(KeyguardManager::class.java)
        windowManager = getSystemService(WindowManager::class.java)
        reloadOverlay()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            priority = IntentFilter.SYSTEM_HIGH_PRIORITY
        }
        registerReceiver(screenReceiver, filter, RECEIVER_EXPORTED)
        instance = this
        applyMode()
        Log.i(TAG, "connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString() ?: return
        if (pkg == STANDBY_PKG) {
            // The same package also hosts Bigme's sleep screen settings, which must stay usable.
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                event.className == STANDBY_ACTIVITY
            ) {
                Log.i(TAG, "standby window seen ${sinceScreenOff()}")
                onStandbyWindow()
            }
            return
        }
        if (pkg == packageName || pkg == SYSTEMUI_PKG) return
        scheduleCapture()
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        instance = null
        handler.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(screenReceiver) }
        hideOverlay("destroy")
        loader.shutdownNow()
        super.onDestroy()
    }

    /** Starts or stops capturing to match the direct mode setting; the UI calls it when that changes. */
    fun applyMode() {
        val direct = OverlayStore.isDirectMode(this)
        handler.removeCallbacks(periodicRunnable)
        handler.removeCallbacks(captureRunnable)
        // Content and scroll events only matter for refreshing the screenshot.
        serviceInfo?.let {
            it.eventTypes = if (direct) DIRECT_EVENTS else CAPTURE_EVENTS
            serviceInfo = it
        }
        if (direct) {
            composite = null
        } else {
            handler.postDelayed(periodicRunnable, PERIODIC_MS)
            scheduleCapture()
        }
        Log.i(TAG, "direct mode: $direct")
    }

    /**
     * Loads the overlay (a new random one in folder mode) off the main thread.
     * The UI calls it after the image changes.
     */
    fun reloadOverlay() {
        loader.execute {
            val next = OverlayStore.load(this)
            handler.post {
                overlay = next
                scheduleCapture()
                Log.i(TAG, "overlay loaded: ${next?.let { "${it.width}x${it.height}" }}")
            }
        }
    }

    /** Quick Settings fallback: show the sleep image (capturing first unless in direct mode) and lock. */
    fun lockNow() {
        if (overlayView != null) return
        performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
        handler.postDelayed({
            if (OverlayStore.isDirectMode(this)) showAndLock() else capture(force = true) { showAndLock() }
        }, SHADE_CLOSE_MS)
    }

    private fun showAndLock() {
        showOverlay("manual")
        handler.postDelayed({ performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) }, LOCK_DELAY_MS)
    }

    private fun canCaptureNow() =
        OverlayStore.isEnabled(this) && !OverlayStore.isDirectMode(this) && overlayView == null &&
            power.isInteractive && !keyguard.isKeyguardLocked

    private fun scheduleCapture() {
        if (!canCaptureNow()) return
        handler.removeCallbacks(captureRunnable)
        handler.postDelayed(captureRunnable, DEBOUNCE_MS)
    }

    private fun onScreenOff() {
        screenOffAt = SystemClock.uptimeMillis()
        handler.removeCallbacks(captureRunnable)
        if (!OverlayStore.isEnabled(this) || OverlayStore.isDirectMode(this) || overlayView != null) return
        // Bigme's light standby (5 s idle) also sends SCREEN_OFF; only refresh the cache here.
        // Showing the overlay now would flash it when the user touches the screen again.
        Log.i(TAG, "screen off, refreshing cache")
        capture(force = true, onDone = null)
    }

    /**
     * Bigme's sleep dialog appeared (super standby): show the image over the live screen in direct
     * mode, otherwise capture what is under the dialog and show the composite.
     */
    private fun onStandbyWindow() {
        if (!OverlayStore.isEnabled(this) || overlayView != null) return
        handler.removeCallbacks(captureRunnable)
        sleepPending = true
        if (OverlayStore.isDirectMode(this)) {
            showForSleep("direct")
            return
        }
        handler.postDelayed(sleepFallback, FRESH_TIMEOUT_MS)
        capture(force = true) { showForSleep("fresh capture") }
    }

    private fun onScreenOn() {
        sleepPending = false
        handler.removeCallbacks(sleepFallback)
        hideOverlay("screen on")
    }

    /** Shows the sleep image unless the screen already woke up while it was being prepared. */
    private fun showForSleep(reason: String) {
        if (!sleepPending) return
        sleepPending = false
        handler.removeCallbacks(sleepFallback)
        showOverlay(reason)
    }

    private fun capture(force: Boolean, onDone: (() -> Unit)?) {
        if (captureInFlight) {
            if (onDone != null) handler.postDelayed({ onDone() }, 50)
            return
        }
        captureInFlight = true
        val requestedAt = SystemClock.uptimeMillis()
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                captureInFlight = false
                val shot = Compositor.toBitmap(result.hardwareBuffer, result.colorSpace)
                // A non-forced capture that lands after the screen went off may contain the standby screen.
                val stale = !force && (overlayView != null || !power.isInteractive)
                // Direct mode may have been turned on while this capture was running.
                val unwanted = stale || overlayView != null || OverlayStore.isDirectMode(this@LockerService)
                if (shot != null && !unwanted) {
                    composite = Compositor.compose(shot, overlay, invert = invertMode())
                } else {
                    shot?.recycle()
                }
                if (force) Log.i(TAG, "capture took ${SystemClock.uptimeMillis() - requestedAt}ms ${sinceScreenOff()}")
                onDone?.invoke()
            }

            override fun onFailure(errorCode: Int) {
                captureInFlight = false
                Log.w(TAG, "screenshot failed: $errorCode ${sinceScreenOff()}")
                if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && onDone == null) {
                    scheduleCapture()
                }
                onDone?.invoke()
            }
        })
    }

    private fun showOverlay(reason: String) {
        if (overlayView != null) return
        val direct = OverlayStore.isDirectMode(this)
        val bitmap = (if (direct) overlay else composite) ?: run {
            Log.w(TAG, "nothing to show ($reason)")
            return
        }
        val view = if (direct) {
            DirectView(this, bitmap, invertMode())
        } else {
            ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_XY
                setImageBitmap(bitmap)
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            if (direct) PixelFormat.TRANSLUCENT else PixelFormat.OPAQUE,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
        }
        windowManager.addView(view, params)
        overlayView = view
        Log.i(TAG, "overlay shown ($reason) ${sinceScreenOff()}")
        if (!direct) dumpForDebug(bitmap)
    }

    /** Debug builds: save what the sleep screen shows, for `adb pull`. */
    private fun dumpForDebug(bitmap: Bitmap) {
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        val dir = getExternalFilesDir(null) ?: return
        loader.execute {
            runCatching {
                File(dir, DEBUG_DUMP_NAME).outputStream().use {
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
            }.onFailure { Log.w(TAG, "debug dump failed", it) }
        }
    }

    private fun hideOverlay(reason: String) {
        val view = overlayView ?: return
        runCatching { windowManager.removeView(view) }
        overlayView = null
        Log.i(TAG, "overlay hidden ($reason)")
        // Prepare the next random image for the following lock.
        if (reason != "destroy" && OverlayStore.folder(this) != null) reloadOverlay()
    }

    /**
     * Inverts the overlay when color inversion (Bigme's dark mode) is on, if the setting allows it.
     * A plain dark theme does not transform the display, so the image is left untouched.
     */
    private fun invertMode(): Compositor.Invert {
        if (!OverlayStore.invertInDarkMode(this)) return Compositor.Invert.NONE
        val colorInversion = runCatching {
            Settings.Secure.getInt(contentResolver, DISPLAY_INVERSION_KEY, 0) == 1
        }.getOrDefault(false)
        return when {
            !colorInversion -> Compositor.Invert.NONE
            OverlayStore.keepOriginalColors(this) -> Compositor.Invert.MATCH_SYSTEM
            else -> Compositor.Invert.NEGATE
        }
    }

    private fun sinceScreenOff() =
        if (screenOffAt == 0L) "" else "(+${SystemClock.uptimeMillis() - screenOffAt}ms after screen off)"

    /** Draws only the user's image, placed for the actual window size; the rest stays transparent. */
    private class DirectView(
        context: Context,
        private val image: Bitmap,
        private val invert: Compositor.Invert,
    ) : View(context) {
        override fun onDraw(canvas: Canvas) = Compositor.draw(canvas, width, height, image, invert)
    }

    companion object {
        private const val TAG = "LockerService"
        private const val STANDBY_PKG = "com.xrz.standby"
        private const val STANDBY_ACTIVITY = "com.xrz.settings.screensaver.ScreenSaveActivity"
        private const val SYSTEMUI_PKG = "com.android.systemui"
        private const val DIRECT_EVENTS = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        private const val CAPTURE_EVENTS = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
            AccessibilityEvent.TYPE_VIEW_SCROLLED
        private const val DEBOUNCE_MS = 600L
        private const val PERIODIC_MS = 5_000L
        private const val FRESH_TIMEOUT_MS = 250L
        private const val SHADE_CLOSE_MS = 700L
        private const val LOCK_DELAY_MS = 300L
        private const val DEBUG_DUMP_NAME = "last_sleep.png"
        private const val DISPLAY_INVERSION_KEY = "accessibility_display_inversion_enabled"

        @Volatile
        var instance: LockerService? = null
            private set
    }
}

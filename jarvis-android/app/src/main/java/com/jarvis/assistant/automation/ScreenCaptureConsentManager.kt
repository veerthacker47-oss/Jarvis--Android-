package com.jarvis.assistant.automation

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import com.jarvis.assistant.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Tracks explicit user MediaProjection consent and performs strictly on-demand
 * single-frame screen captures inside an Android 16 mediaProjection foreground service.
 */
object ScreenCaptureConsentManager {

    private val _consentGranted = MutableStateFlow(false)
    val consentGranted: StateFlow<Boolean> = _consentGranted.asStateFlow()

    private val _needsReauth = MutableStateFlow(false)
    val needsReauth: StateFlow<Boolean> = _needsReauth.asStateFlow()

    private val _lastStatusMessage = MutableStateFlow<String?>(null)
    val lastStatusMessage: StateFlow<String?> = _lastStatusMessage.asStateFlow()

    @Volatile
    private var resultCode: Int? = null

    @Volatile
    private var consentData: Intent? = null

    fun createCaptureIntent(context: Context): Intent {
        val mgr = context.getSystemService(MediaProjectionManager::class.java)
        return mgr.createScreenCaptureIntent()
    }

    fun onConsentResult(resCode: Int, data: Intent?) {
        if (resCode == Activity.RESULT_OK && data != null) {
            resultCode = resCode
            consentData = data
            _consentGranted.value = true
            _needsReauth.value = false
            _lastStatusMessage.value = "MediaProjection authorized for next capture frame."
        } else {
            clearConsent()
            _lastStatusMessage.value = "Screen capture permission was not granted."
        }
    }

    fun clearConsent() {
        resultCode = null
        consentData = null
        _consentGranted.value = false
        _needsReauth.value = false
    }

    internal fun consumeToken(): Pair<Int, Intent>? {
        val code = resultCode ?: return null
        val intent = consentData ?: return null
        // Single-use on Android 14+: clear after claiming so user re-confirms cleanly
        resultCode = null
        consentData = null
        _consentGranted.value = false
        _needsReauth.value = true
        _lastStatusMessage.value = "Single-use capture token used; re-authorize Screen Capture if another fallback frame is needed."
        return code to intent
    }

    suspend fun captureSingleFrame(context: Context): ScreenshotOutcome = withContext(Dispatchers.Main) {
        val token = consumeToken()
            ?: return@withContext ScreenshotOutcome.Unavailable(
                if (_needsReauth.value) {
                    "Single-use MediaProjection screen capture permission expired after the previous frame; tap Authorize Session to re-grant."
                } else {
                    "MediaProjection screen capture consent has not been granted for this session."
                }
            )

        val ready = CompletableDeferred<Service>()
        ScreenCaptureService.attachStartWaiter(ready)

        val svcIntent = Intent(context, ScreenCaptureService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svcIntent)
            } else {
                context.startService(svcIntent)
            }
        } catch (e: Exception) {
            ScreenCaptureService.clearStartWaiter()
            return@withContext ScreenshotOutcome.Unavailable(
                "Android blocked MediaProjection service start: ${e.message ?: "restricted"}"
            )
        }

        val service = withTimeoutOrNull(3_000L) { ready.await() }
        if (service == null) {
            context.stopService(svcIntent)
            return@withContext ScreenshotOutcome.Unavailable("Timed out starting screen capture service.")
        }

        var projection: MediaProjection? = null
        var reader: ImageReader? = null
        var display: VirtualDisplay? = null

        try {
            val mgr = context.getSystemService(MediaProjectionManager::class.java)
            projection = mgr.getMediaProjection(token.first, token.second)
            if (projection == null) {
                return@withContext ScreenshotOutcome.Unavailable("MediaProjection token rejected or expired.")
            }

            val dm = context.resources.displayMetrics
            val width = dm.widthPixels.coerceAtLeast(360)
            val height = dm.heightPixels.coerceAtLeast(640)
            val density = dm.densityDpi.coerceAtLeast(160)

            val frameDeferred = CompletableDeferred<Bitmap?>()
            val handler = Handler(Looper.getMainLooper())
            reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)

            projection.registerCallback(
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        if (!frameDeferred.isCompleted) {
                            frameDeferred.complete(null)
                        }
                    }
                },
                handler
            )

            reader.setOnImageAvailableListener({ r ->
                val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    val plane = image.planes.firstOrNull()
                    if (plane != null && !frameDeferred.isCompleted) {
                        val pixelStride = plane.pixelStride.coerceAtLeast(1)
                        val rowStride = plane.rowStride
                        val rowPadding = (rowStride - pixelStride * width).coerceAtLeast(0)
                        val rawBitmap = Bitmap.createBitmap(
                            width + rowPadding / pixelStride,
                            height,
                            Bitmap.Config.ARGB_8888
                        )
                        rawBitmap.copyPixelsFromBuffer(plane.buffer)
                        val cropped = Bitmap.createBitmap(rawBitmap, 0, 0, width, height)
                        if (cropped !== rawBitmap) rawBitmap.recycle()
                        frameDeferred.complete(cropped)
                    }
                } catch (_: Exception) {
                    if (!frameDeferred.isCompleted) frameDeferred.complete(null)
                } finally {
                    image.close()
                }
            }, handler)

            display = projection.createVirtualDisplay(
                "JarvisSingleFrameCapture",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler
            )

            val bitmap = withTimeoutOrNull(3_000L) { frameDeferred.await() }
            if (bitmap != null) {
                ScreenshotOutcome.Success(bitmap)
            } else {
                ScreenshotOutcome.Unavailable("No readable frame received before timeout.")
            }
        } catch (se: SecurityException) {
            ScreenshotOutcome.Unavailable("Screen capture denied by Android security policy: ${se.message}")
        } finally {
            runCatching { display?.release() }
            runCatching { reader?.close() }
            runCatching { projection?.stop() }
            context.stopService(svcIntent)
        }
    }
}

class ScreenCaptureService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        startWaiter?.complete(this)
        startWaiter = null
        return START_NOT_STICKY
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
                mgr.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "On-Demand Screen Understanding",
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = "Shown strictly while J.A.R.V.I.S. captures a single user-authorized frame for OCR."
                    }
                )
            }
        }
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("J.A.R.V.I.S. Screen Capture")
            .setContentText("Capturing a single user-authorized frame for OCR...")
            .setOngoing(true)
            .build()

    companion object {
        private const val CHANNEL_ID = "jarvis_screen_capture"
        private const val NOTIFICATION_ID = 4108

        @Volatile
        private var startWaiter: CompletableDeferred<Service>? = null

        fun attachStartWaiter(deferred: CompletableDeferred<Service>) {
            startWaiter = deferred
        }

        fun clearStartWaiter() {
            startWaiter = null
        }
    }
}

package com.bee.ibnulheysem

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.media.ExifInterface
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.OrientationEventListener
import android.view.Surface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/** Pro modda kullanıcının seçtiği değerler. null = otomatik. */
class ManualSettings {
    var iso: Int? = null
    var exposureNs: Long? = null
    var focusDiopters: Float? = null
    var awbMode: Int = CameraMetadata.CONTROL_AWB_MODE_AUTO
    var evIndex: Int = 0

    val manualExposure get() = iso != null || exposureNs != null

    fun reset() {
        iso = null; exposureNs = null; focusDiopters = null
        awbMode = CameraMetadata.CONTROL_AWB_MODE_AUTO; evIndex = 0
    }
}

/** Bütün çağrılar ana iş parçacığında gelir. */
interface CameraListener {
    fun onCameraReady(info: CameraInfo, rawActive: Boolean)
    fun onCameraError(message: String)
    fun onLiveValues(iso: Int?, exposureNs: Long?, focusDiopters: Float?)
    fun onFocusResult(success: Boolean)
    fun onCaptureStarted(exposureNs: Long)
    fun onPhotoSaved(uri: Uri?, error: String?)
    fun onRawSaved(ok: Boolean)
}

class CameraController(private val context: Context, private val listener: CameraListener) {

    companion object {
        private const val TAG = "IbnulHeysem"
        private const val MAX_PREVIEW_EXPOSURE = 100_000_000L // 1/10 s; daha uzunu önizlemeyi dondurur
    }

    private val manager = context.getSystemService(CameraManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val saver = Executors.newSingleThreadExecutor()

    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var rawInSession = false

    @Volatile var info: CameraInfo? = null
        private set

    val settings = ManualSettings()
    @Volatile var rawEnabled = false
    @Volatile var deviceOrientation = 0

    // Otomatik pozlamanın son değerleri (manuale geçerken eksik değeri bunlardan alırız)
    @Volatile private var lastIso: Int? = null
    @Volatile private var lastExposure: Long? = null
    private var lastLivePost = 0L

    // Dokunarak odak
    private var tapActive = false
    private var afRegions: Array<MeteringRectangle>? = null
    private var aeRegions: Array<MeteringRectangle>? = null
    private var awaitingAf = false
    private val resetFocus = Runnable { clearTapFocus() }

    // RAW kare ile capture sonucunu zaman damgasıyla eşleştirme
    private val pendingResults = ConcurrentHashMap<Long, TotalCaptureResult>()
    private val pendingRaw = ConcurrentHashMap<Long, Image>()
    private val jpegNames = ConcurrentLinkedQueue<String>()

    private class ShotTag(val baseName: String, val withRaw: Boolean, val orientation: Int, val info: CameraInfo)

    // ---------------------------------------------------------------- yaşam döngüsü

    fun start() {
        if (thread != null) return
        val t = HandlerThread("kamera").also { it.start() }
        thread = t
        handler = Handler(t.looper)
    }

    fun stop() {
        val h = handler ?: return
        h.post { closeInternal() }
        thread?.quitSafely()
        thread = null
        handler = null
    }

    @SuppressLint("MissingPermission")
    fun open(cameraId: String, texture: SurfaceTexture) {
        val h = handler ?: return
        h.post {
            closeInternal()
            try {
                val ci = CameraInfo(cameraId, manager.getCameraCharacteristics(cameraId))
                info = ci
                texture.setDefaultBufferSize(ci.previewSize.width, ci.previewSize.height)
                previewSurface = Surface(texture)
                jpegReader = ImageReader.newInstance(ci.jpegSize.width, ci.jpegSize.height, ImageFormat.JPEG, 4)
                    .apply { setOnImageAvailableListener({ onJpeg(it) }, h) }
                rawReader = ci.rawSize?.let { s ->
                    ImageReader.newInstance(s.width, s.height, ImageFormat.RAW_SENSOR, 4)
                        .apply { setOnImageAvailableListener({ onRaw(it) }, h) }
                }
                manager.openCamera(cameraId, deviceCallback, h)
            } catch (e: Exception) {
                Log.e(TAG, "open $cameraId", e)
                closeInternal()
                postError("Kamera $cameraId açılamadı: ${e.message}")
            }
        }
    }

    private fun closeInternal() {
        handler?.removeCallbacks(resetFocus)
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { device?.close() } catch (_: Exception) {}
        device = null
        jpegReader?.close(); jpegReader = null
        rawReader?.close(); rawReader = null
        previewSurface?.release(); previewSurface = null
        pendingResults.clear()
        pendingRaw.values.forEach { try { it.close() } catch (_: Exception) {} }
        pendingRaw.clear()
        jpegNames.clear()
        tapActive = false; afRegions = null; aeRegions = null; awaitingAf = false
        lastIso = null; lastExposure = null
        rawInSession = false
    }

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            device = camera
            createSession(withRaw = rawReader != null)
        }

        override fun onDisconnected(camera: CameraDevice) {
            camera.close()
            if (device == camera) device = null
        }

        override fun onError(camera: CameraDevice, error: Int) {
            camera.close()
            if (device == camera) device = null
            postError("Kamera hatası (kod $error)")
        }
    }

    @Suppress("DEPRECATION")
    private fun createSession(withRaw: Boolean) {
        val dev = device ?: return
        val preview = previewSurface ?: return
        val jpeg = jpegReader ?: return
        val outputs = mutableListOf(preview, jpeg.surface)
        val raw = rawReader
        if (withRaw && raw != null) outputs.add(raw.surface)
        try {
            dev.createCaptureSession(outputs, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (device != dev) { s.close(); return }
                    session = s
                    rawInSession = withRaw && raw != null
                    updatePreviewInternal()
                    val ci = info ?: return
                    val rawOk = rawInSession
                    main.post { listener.onCameraReady(ci, rawOk) }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (withRaw) {
                        Log.w(TAG, "RAW ile oturum kurulamadı, RAW'sız deneniyor")
                        createSession(withRaw = false)
                    } else {
                        postError("Kamera oturumu kurulamadı")
                    }
                }
            }, handler)
        } catch (e: Exception) {
            Log.e(TAG, "createSession", e)
            if (withRaw) createSession(false) else postError("Oturum hatası: ${e.message}")
        }
    }

    // ---------------------------------------------------------------- istekler

    fun updatePreview() {
        handler?.post { updatePreviewInternal() }
    }

    private fun updatePreviewInternal() {
        val dev = device ?: return
        val s = session ?: return
        val preview = previewSurface ?: return
        try {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(preview)
            applySettings(b, forPreview = true)
            s.setRepeatingRequest(b.build(), previewCallback, handler)
        } catch (e: Exception) {
            Log.e(TAG, "updatePreview", e)
        }
    }

    private fun applySettings(b: CaptureRequest.Builder, forPreview: Boolean) {
        val ci = info ?: return
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)

        // Odak
        val manualFocus = settings.focusDiopters
        when {
            !ci.afAvailable -> b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            manualFocus != null -> {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, manualFocus)
            }
            tapActive -> {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                afRegions?.let { b.set(CaptureRequest.CONTROL_AF_REGIONS, it) }
            }
            ci.continuousAf -> b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            else -> b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
        }

        // Pozlama
        if (settings.manualExposure && ci.manualSensor) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            val iso = settings.iso ?: lastIso ?: 100
            var exp = settings.exposureNs ?: lastExposure ?: 10_000_000L
            if (forPreview && exp > MAX_PREVIEW_EXPOSURE) exp = MAX_PREVIEW_EXPOSURE
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, exp)
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, settings.evIndex)
            if (tapActive) aeRegions?.let { b.set(CaptureRequest.CONTROL_AE_REGIONS, it) }
        }

        // Beyaz denge
        b.set(CaptureRequest.CONTROL_AWB_MODE, settings.awbMode)

        if (ci.ois) {
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
        }
        if (!forPreview) {
            if (ci.hqNoiseReduction) b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            if (ci.hqEdge) b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY)
            b.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val focus = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
            if (!settings.manualExposure) {
                if (iso != null) lastIso = iso
                if (exp != null) lastExposure = exp
            }
            if (awaitingAf) {
                when (result.get(CaptureResult.CONTROL_AF_STATE)) {
                    CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> {
                        awaitingAf = false; main.post { listener.onFocusResult(true) }
                    }
                    CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> {
                        awaitingAf = false; main.post { listener.onFocusResult(false) }
                    }
                }
            }
            val now = SystemClock.uptimeMillis()
            if (now - lastLivePost > 250) {
                lastLivePost = now
                // Manuel pozlamada önizleme kısaltılmış olabilir; kullanıcının seçtiğini göster
                val shownExp = if (settings.manualExposure) (settings.exposureNs ?: exp) else exp
                main.post { listener.onLiveValues(iso, shownExp, focus) }
            }
        }
    }

    // ---------------------------------------------------------------- dokunarak odak

    /** nx, ny: önizlemede 0..1 arası dokunma noktası. */
    fun focusAt(nx: Float, ny: Float) {
        val h = handler ?: return
        h.post {
            val ci = info ?: return@post
            val dev = device ?: return@post
            val s = session ?: return@post
            val preview = previewSurface ?: return@post

            val rect = meteringRect(ci, nx, ny)
            afRegions = if (ci.maxAfRegions > 0) arrayOf(rect) else null
            aeRegions = if (ci.maxAeRegions > 0) arrayOf(rect) else null
            tapActive = true

            val canAf = ci.afAvailable && settings.focusDiopters == null
            try {
                val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                b.addTarget(preview)
                applySettings(b, forPreview = true)
                if (canAf) {
                    b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                    s.capture(b.build(), null, h)
                    b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                    awaitingAf = true
                    s.capture(b.build(), previewCallback, h)
                } else {
                    main.post { listener.onFocusResult(true) }
                }
                updatePreviewInternal()
            } catch (e: CameraAccessException) {
                Log.e(TAG, "focusAt", e)
            }
            h.removeCallbacks(resetFocus)
            h.postDelayed(resetFocus, 6000)
        }
    }

    private fun clearTapFocus() {
        if (!tapActive) return
        tapActive = false; afRegions = null; aeRegions = null; awaitingAf = false
        val dev = device ?: return
        val s = session ?: return
        val preview = previewSurface ?: return
        try {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(preview)
            applySettings(b, forPreview = true)
            if (info?.afAvailable == true && settings.focusDiopters == null) {
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                s.capture(b.build(), null, handler)
            }
        } catch (_: Exception) {}
        updatePreviewInternal()
    }

    private fun meteringRect(ci: CameraInfo, nx: Float, ny: Float): MeteringRectangle {
        val (sx, sy) = ci.viewToSensor(nx.coerceIn(0f, 1f), ny.coerceIn(0f, 1f))
        val a: Rect = ci.activeArray
        val half = a.width() / 16
        val cx = a.left + (sx * a.width()).toInt()
        val cy = a.top + (sy * a.height()).toInt()
        val l = (cx - half).coerceIn(a.left, a.right - 2 * half)
        val t = (cy - half).coerceIn(a.top, a.bottom - 2 * half)
        return MeteringRectangle(l, t, 2 * half, 2 * half, MeteringRectangle.METERING_WEIGHT_MAX - 1)
    }

    // ---------------------------------------------------------------- çekim

    fun takePicture() {
        val h = handler ?: return
        h.post {
            val ci = info ?: return@post
            val dev = device ?: return@post
            val s = session ?: return@post
            val jpeg = jpegReader ?: return@post
            try {
                val withRaw = rawEnabled && rawInSession && rawReader != null
                val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                b.addTarget(jpeg.surface)
                if (withRaw) {
                    b.addTarget(rawReader!!.surface)
                    if (ci.shadingMap) {
                        b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                    }
                }
                applySettings(b, forPreview = false)
                val orientation = jpegOrientation(ci)
                b.set(CaptureRequest.JPEG_ORIENTATION, orientation)

                val base = "IMG_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
                b.setTag(ShotTag(base, withRaw, orientation, ci))
                jpegNames.add(base)

                val exp = if (settings.manualExposure) (settings.exposureNs ?: lastExposure ?: 0L) else (lastExposure ?: 0L)
                main.post { listener.onCaptureStarted(exp) }
                s.capture(b.build(), stillCallback, h)
            } catch (e: Exception) {
                Log.e(TAG, "takePicture", e)
                jpegNames.poll()
                main.post { listener.onPhotoSaved(null, "Çekim başlatılamadı: ${e.message}") }
            }
        }
    }

    private fun jpegOrientation(ci: CameraInfo): Int {
        val o = deviceOrientation
        if (o == OrientationEventListener.ORIENTATION_UNKNOWN) return ci.sensorOrientation
        var dev = ((o + 45) / 90 * 90) % 360
        if (ci.isFront) dev = -dev
        return (ci.sensorOrientation + dev + 360) % 360
    }

    private val stillCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val tag = request.tag as? ShotTag ?: return
            if (!tag.withRaw) return
            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            pendingResults[ts] = result
            tryPairRaw(ts)
        }

        override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            Log.e(TAG, "capture failed reason=${failure.reason}")
            jpegNames.poll()
            main.post { listener.onPhotoSaved(null, "Çekim başarısız (neden ${failure.reason})") }
        }
    }

    private fun onJpeg(reader: ImageReader) {
        val image = try { reader.acquireNextImage() } catch (e: Exception) { null } ?: return
        val bytes = try {
            val buf = image.planes[0].buffer
            ByteArray(buf.remaining()).also { buf.get(it) }
        } finally {
            image.close()
        }
        val name = jpegNames.poll() ?: ("IMG_" + System.currentTimeMillis())
        saver.execute {
            var uri: Uri? = null
            var err: String? = null
            try {
                uri = PhotoSaver.save(context.contentResolver, "$name.jpg", "image/jpeg") { it.write(bytes) }
            } catch (e: Exception) {
                Log.e(TAG, "save jpeg", e)
                err = "JPEG kaydedilemedi: ${e.message}"
            }
            main.post { listener.onPhotoSaved(uri, err) }
        }
    }

    private fun onRaw(reader: ImageReader) {
        val image = try { reader.acquireNextImage() } catch (e: Exception) { null } ?: return
        pendingRaw[image.timestamp] = image
        tryPairRaw(image.timestamp)
    }

    private fun tryPairRaw(ts: Long) {
        val result = pendingResults[ts] ?: return
        val image = pendingRaw[ts] ?: return
        pendingResults.remove(ts)
        pendingRaw.remove(ts)
        val tag = result.request.tag as? ShotTag
        if (tag == null) { image.close(); return }
        saver.execute {
            var ok = false
            try {
                DngCreator(tag.info.chars, result).use { dng ->
                    dng.setOrientation(exifOrientation(tag.orientation))
                    PhotoSaver.save(context.contentResolver, "${tag.baseName}.dng", "image/x-adobe-dng") {
                        dng.writeImage(it, image)
                    }
                }
                ok = true
            } catch (e: Exception) {
                Log.e(TAG, "save dng", e)
            } finally {
                image.close()
            }
            main.post { listener.onRawSaved(ok) }
        }
    }

    private fun exifOrientation(deg: Int): Int = when (deg) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    private fun postError(msg: String) = main.post { listener.onCameraError(msg) }

    /** Kamerayı açmadan bir kimliğin kullanılabilir olup olmadığını dener. */
    fun isAvailable(id: String): Boolean = try {
        manager.getCameraCharacteristics(id); true
    } catch (e: Exception) {
        false
    }

    @Suppress("unused")
    private fun clampExposure(ci: CameraInfo, ns: Long): Long {
        val r = ci.expRange ?: return ns
        return max(r.lower, min(r.upper, ns))
    }
}

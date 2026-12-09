package com.bee.ibnulheysem

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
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
    fun onCameraReady(info: CameraInfo, rawActive: Boolean, hdrCapable: Boolean, nightCapable: Boolean)
    fun onCameraError(message: String)
    fun onLiveValues(iso: Int?, exposureNs: Long?, focusDiopters: Float?)
    fun onFocusResult(success: Boolean)
    fun onCaptureStarted(exposureNs: Long)
    fun onPhotoSaved(uri: Uri?, error: String?)
    fun onRawSaved(ok: Boolean)
    fun onProcessing(label: String, frames: Int)
    /** Gece çekimi başladı: [frames] kare, kare başına [exposureNs], toplam yaklaşık [totalMs]. */
    fun onNightStarted(label: String, frames: Int, exposureNs: Long, iso: Int, totalMs: Long)
    fun onNightProgress(received: Int, expected: Int)
    fun onHdrDone(summary: String)
    fun onHdrUnavailable(message: String)
}

class CameraController(private val context: Context, private val listener: CameraListener) {

    companion object {
        private const val TAG = "IbnulHeysem"
        private const val MAX_PREVIEW_EXPOSURE = 100_000_000L // 1/10 s; daha uzunu önizlemeyi dondurur
        const val RING_SIZE = 8           // halka tamponda tutulan RAW kare
        private const val RAW_MAX_IMAGES = 11
        private const val HDR_EV_BIAS = -0.5f // HDR+ modunda hafif az pozlama (parlak bölgeler için pay)

        // Parlak bölge kurtarma (v0.4): referans karede kırpılmaya yakın piksel oranı bu eşiği geçerse
        // (MotionCam'deki gibi ~%0,1) deklanşörle birlikte HDR_DARK_STOPS kadar koyu bir RAW kare çekilir.
        private const val HDR_CLIP_LEVEL = 0.95f
        private const val HDR_CLIP_FRACTION = 0.001f
        private const val HDR_DARK_STOPS = 2

        // Gece modu. Kare süresi ve sayısı lense göre LensProfile.kt'de (ana kamera: kare başına en çok
        // 1/8 sn (1/5 sn bulanık çıktı), toplam 3 sn, 6–10 kare (15 karede GPU belleği yetmedi)).
        private const val NIGHT_ISO_MAX = 800                 // gerçek (analog) ISO sınırı; üstü dijital
        private const val NIGHT_BRIGHTEN = 1.0                // önizleme otomatik pozlamasına göre çarpan (v0.5'te ayarlanacak)

        // Astro (v0.8, sehpa). Kare süresi ve toplam süre lense göre LensProfile.kt'de (ana: 16 sn, toplam 2 dk).
        // Önizlemenin otomatik pozlaması karanlık gökte kendi sınırına (ISO 6400 civarı, ~1/10 sn) takılır;
        // önizleme ISO'su ASTRO_DARK_ISO ve üstündeyse ışık hedefi en az ASTRO_DARK_TARGET (ISO 800 × 16 sn).
        private const val ASTRO_BRIGHTEN = 4.0
        private const val ASTRO_DARK_ISO = 3200
        private const val ASTRO_DARK_TARGET = 800.0 * 16e9
        private const val ASTRO_MIN_FRAME_NS = 1_000_000_000L
        private const val ASTRO_MAX_GAIN = 4.0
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
    @Volatile private var lastFocus: Float? = null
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

    // HDR+: sürekli RAW akışı ve halka tampon (yalnız kamera iş parçacığında)
    val processor = HdrProcessor(context)
    /** Astro (v0.11): jiroskop (sehpa algılama, kare başına sarsıntı). MainActivity açar/kapatır. */
    val steady = Steady(context)
    @Volatile var hdrEnabled = true
    @Volatile var nightEnabled = false
    /** Gece modunun astro (sehpa) biçimi: nightEnabled ile birlikte. */
    @Volatile var astroEnabled = false
    /** Portre (v0.13): HDR+ çekiminden sonra odak taraması, derinliğe göre arka plan bulanıklığı. */
    @Volatile var portraitEnabled = false
    /** Kullanıcının seçtiği yakınlaştırma (1 ya da 2). Yalnız ana kamerada uygulanır ([zoomFor]). */
    @Volatile var zoom = 1
    private var ringMode = false
    private var rawPaused = false
    private var hdrBroken = false
    private var heldByJob = 0
    private var stillRawExpected = 0
    private var activeJob: Shot? = null
    /** Portre: odak kareleri beklenen iş (kareler GPU'ya kopyalandıktan sonra çekilir). */
    private var focusJob: HdrJob? = null
    private var focusSeqEnded = false
    private var hdrWarned = false
    private val ring = ArrayDeque<Image>()
    private val ringResults = object : LinkedHashMap<Long, TotalCaptureResult>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, TotalCaptureResult>?) = size > 40
    }

    private class ShotTag(val baseName: String, val withRaw: Boolean, val orientation: Int, val info: CameraInfo)
    private class NightTag(val job: NightJob)
    private class DarkTag(val job: HdrJob)
    private class FocusTag(val job: HdrJob, val pos: Int)

    // ---------------------------------------------------------------- yaşam döngüsü

    fun start() {
        if (thread != null) return
        val t = HandlerThread("kamera").also { it.start() }
        thread = t
        handler = Handler(t.looper)
    }

    fun release() {
        stop()
        processor.release()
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
            hdrBroken = false
            hdrWarned = false
            try {
                val ci = CameraInfo(cameraId, manager.getCameraCharacteristics(cameraId))
                info = ci
                texture.setDefaultBufferSize(ci.previewSize.width, ci.previewSize.height)
                previewSurface = Surface(texture)
                jpegReader = ImageReader.newInstance(ci.jpegSize.width, ci.jpegSize.height, ImageFormat.JPEG, 4)
                    .apply { setOnImageAvailableListener({ onJpeg(it) }, h) }
                rawReader = ci.rawSize?.let { s ->
                    ImageReader.newInstance(s.width, s.height, ImageFormat.RAW_SENSOR, RAW_MAX_IMAGES)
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
        // GPU'ya kopyalama sürüyorsa bitmesini bekler, sonra görüntüleri bırakır
        activeJob?.let { if (it is HdrJob) it.releaseAll() else it.releaseImages() }
        activeJob = null
        focusJob?.closeFocus()
        focusJob = null
        clearRing()
        ringResults.clear()
        ringMode = false; rawPaused = false; heldByJob = 0; stillRawExpected = 0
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
        lastIso = null; lastExposure = null; lastFocus = null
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
                    val hdrOk = hdrCapable(ci)
                    val nightOk = nightCapable(ci)
                    saveGpuReport()
                    main.post { listener.onCameraReady(ci, rawOk, hdrOk, nightOk) }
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

    private fun hdrCapable(ci: CameraInfo) =
        rawInSession && (ci.fullOrBetter || burstHdr(ci)) && !hdrBroken && processor.initError.let { it == null || it == "" }

    /**
     * Sürekli RAW akışı olmayan (LIMITED) makroda HDR+: deklanşörle art arda kısa pozlamalı RAW kareler
     * çekilir, gece hattıyla birleştirilir. Elle ISO/enstantane verilebilmeli ve gece shader'ları çalışmalı.
     */
    private fun burstHdr(ci: CameraInfo) =
        !ci.fullOrBetter && ci.kind == LensKind.MACRO && ci.manualSensor && processor.nightError == null

    /** Gece modu: art arda manuel pozlamalı RAW kareler (ISO ve enstantane elle verilebilmeli). */
    private fun nightCapable(ci: CameraInfo) =
        rawInSession && ci.fullOrBetter && ci.manualSensor && processor.initError.let { it == null || it == "" } &&
            processor.nightError == null

    /** Astro: gece modu + astro shader'ları; makroda yok. */
    private fun astroCapable(ci: CameraInfo) =
        nightCapable(ci) && processor.astroError == null && ci.profile.astroMaxFrameNs > 0

    /** Portre: HDR+ (halka tampon) + ana kamera + elle odak. */
    private fun portraitCapable(ci: CameraInfo) =
        hdrCapable(ci) && ci.fullOrBetter && ci.kind == LensKind.MAIN && ci.afAvailable && ci.manualSensor &&
            processor.portraitError == null

    /** Portre şu an kullanılamıyorsa nedeni. */
    fun portraitBlockReason(): String? {
        val ci = info ?: return "Kamera henüz açılmadı"
        return hdrBlockReason()
            ?: (if (!hdrEnabled) "HDR+ kapalı" else null)
            ?: (if (ci.kind != LensKind.MAIN) "yalnız ana kamerada (1x ve 2x)" else null)
            ?: (if (!ci.afAvailable || !ci.manualSensor) "bu kamerada odak elle ayarlanamıyor" else null)
            ?: processor.portraitError
    }

    /** Önizleme astro biçiminde mi (ASTRO seçili ve bu lenste kullanılabilir). */
    fun astroPreview(ci: CameraInfo? = info): Boolean {
        val c = ci ?: return false
        return nightEnabled && astroEnabled && astroCapable(c)
    }

    /** Astro şu an kullanılamıyorsa nedeni. */
    fun astroBlockReason(): String? {
        val ci = info ?: return "Kamera henüz açılmadı"
        return nightBlockReason() ?: processor.astroError
            ?: (if (ci.profile.astroMaxFrameNs <= 0) "Bu lenste astro yok" else null)
    }

    /** HDR+ şu an kullanılamıyorsa nedeni (düğmeye dokununca gösterilir). */
    fun hdrBlockReason(): String? {
        val ci = info ?: return "Kamera henüz açılmadı"
        val burst = burstHdr(ci)
        return commonBlockReason(ci, burst) ?: if (hdrBroken) {
            if (burst) "Makroda art arda RAW çekimi çalışmadı" else "Bu kamerada sürekli RAW akışı çalışmadı"
        } else null
    }

    /** Gece modu şu an kullanılamıyorsa nedeni. */
    fun nightBlockReason(): String? {
        val ci = info ?: return "Kamera henüz açılmadı"
        return commonBlockReason(ci)
            ?: (if (!ci.manualSensor) "Bu kamerada elle ISO/enstantane verilemiyor" else null)
            ?: processor.nightError
    }

    private fun commonBlockReason(ci: CameraInfo, burstOk: Boolean = false): String? = when {
        processor.initError.let { it != null && it != "" } -> processor.initError
        !ci.fullOrBetter && !burstOk -> "Bu kamera (ID ${ci.id}) FULL seviyede değil, çok kareli çekim kapalı"
        !rawInSession -> if (rawReader == null) "Bu kamera RAW vermiyor" else "RAW oturumu açılamadı (kamera RAW ile oturum kurmayı reddetti)"
        else -> null
    }

    /** GPU raporu varsa bir kez İndirilenler'e yazar. */
    private var gpuReportSaved = false
    private fun saveGpuReport() {
        val r = processor.gpuReport ?: return
        if (gpuReportSaved) return
        gpuReportSaved = true
        try { PhotoSaver.saveText(context.contentResolver, "gpu_hata.txt", r) } catch (e: Exception) { Log.e(TAG, "gpu raporu", e) }
    }

    /** HDR+ için RAW akışı şu an açık olmalı mı? */
    private fun wantRing(ci: CameraInfo): Boolean {
        if (nightEnabled || !hdrEnabled || !ci.fullOrBetter || !hdrCapable(ci) || rawPaused) return false
        val longManual = settings.manualExposure && ci.manualSensor &&
            (settings.exposureNs ?: 0L) > MAX_PREVIEW_EXPOSURE
        return !longManual
    }

    private fun updatePreviewInternal() {
        val dev = device ?: return
        val s = session ?: return
        val preview = previewSurface ?: return
        val ci = info ?: return
        val raw = rawReader
        val withRing = raw != null && wantRing(ci)
        try {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(preview)
            if (withRing) {
                b.addTarget(raw!!.surface)
                if (ci.shadingMap) {
                    b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                }
            }
            ringMode = withRing
            if (!withRing && !rawPaused) clearRing()
            applySettings(b, forPreview = true)
            s.setRepeatingRequest(b.build(), previewCallback, handler)
        } catch (e: Exception) {
            Log.e(TAG, "updatePreview", e)
            if (withRing) {
                // Bu kamera RAW akışını kaldıramıyor: HDR+ kapalı, normal önizleme
                hdrBroken = true
                ringMode = false
                clearRing()
                main.post { listener.onHdrUnavailable("Bu lenste sürekli RAW akışı açılamadı, HDR+ kapalı") }
                updatePreviewInternal()
            }
        }
    }

    private fun clearRing() {
        while (ring.isNotEmpty()) try { ring.removeFirst().close() } catch (_: Exception) {}
    }

    /** Kullanıcının EV'sine eklenen HDR+ sapması (adım cinsinden). */
    private fun hdrBiasIndex(ci: CameraInfo): Int {
        if (!ringMode && !rawPaused) return 0
        if (settings.manualExposure && ci.manualSensor) return 0
        val step = ci.evStep.toFloat()
        if (step <= 0f) return 0
        val total = (settings.evIndex + Math.round(HDR_EV_BIAS / step)).coerceIn(ci.evRange.lower, ci.evRange.upper)
        return total - settings.evIndex
    }

    /** Bu kamerada geçerli yakınlaştırma: 2x yalnız ana kamerada. */
    fun zoomFor(ci: CameraInfo): Int = if (zoom == 2 && ci.zoom2Capable) 2 else 1

    /**
     * Önizleme ve ISP çıktıları (JPEG) için yakınlaştırma. RAW akışı bundan etkilenmez (her zaman tam
     * sensör); 2x çok kareli çekimde orta bölgeyi biz keseriz. CONTROL_ZOOM_RATIO ile ölçüm bölgeleri
     * yakınlaştırılmış görüş alanına göre tanımlanır, dokunarak odak ayrıca çevrilmez.
     */
    private fun applyZoom(b: CaptureRequest.Builder, ci: CameraInfo) {
        val z = zoomFor(ci)
        val zr = ci.zoomRatioRange
        if (android.os.Build.VERSION.SDK_INT >= 30 && zr != null) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, if (z == 2) 2f else 1f.coerceIn(zr.lower, zr.upper))
        } else if (z == 2) {
            b.set(CaptureRequest.SCALER_CROP_REGION, cropRegion(ci))
        }
    }

    /** Eski yöntem (Android 10): etkin alanın ortadaki çeyreği. */
    private fun cropRegion(ci: CameraInfo): Rect {
        val a = ci.activeArray
        val w = a.width() / 2; val h = a.height() / 2
        val l = a.left + (a.width() - w) / 2; val t = a.top + (a.height() - h) / 2
        return Rect(l, t, l + w, t + h)
    }

    /** Ölçüm bölgeleri etkin alan koordinatında mı (eski kırpma yöntemiyle 2x: evet, orta bölgeye çevrilir). */
    private fun legacyCrop(ci: CameraInfo) =
        zoomFor(ci) == 2 && !(android.os.Build.VERSION.SDK_INT >= 30 && ci.zoomRatioRange != null)

    private fun applySettings(b: CaptureRequest.Builder, forPreview: Boolean) {
        val ci = info ?: return
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        applyZoom(b, ci)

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
            // Astro önizlemesi çekimle aynı odakta (sonsuz): yıldızların netliği önizlemede görülsün,
            // karanlıkta otomatik odak gidip gelmesin
            forPreview && astroPreview(ci) -> {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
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
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, settings.evIndex + hdrBiasIndex(ci))
            if (tapActive) aeRegions?.let { b.set(CaptureRequest.CONTROL_AE_REGIONS, it) }
            // Astro önizlemesi: en yavaş kare hızı, otomatik pozlama karanlıkta daha uzun süre seçebilsin
            // (ISO × süre çarpımı değişmediği için astro pozlama hesabı etkilenmez)
            if (forPreview && astroPreview(ci)) ci.slowestFps?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        }

        // Beyaz denge
        b.set(CaptureRequest.CONTROL_AWB_MODE, settings.awbMode)

        if (ci.ois) {
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
        }
        if (!forPreview) {
            if (ci.hqNoiseReduction) b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            if (ci.hqEdge) b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY)
            if (ci.hqDistortionCorrection) {
                b.set(CaptureRequest.DISTORTION_CORRECTION_MODE, CameraMetadata.DISTORTION_CORRECTION_MODE_HIGH_QUALITY)
            }
            // Tek kare (ISP) çekimde renk sapmasını telefonun kendisi düzeltsin
            if (ci.hqAberration) {
                b.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
            }
            b.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            if (ringMode) result.get(CaptureResult.SENSOR_TIMESTAMP)?.let { ringResults[it] = result }
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val focus = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
            if (!settings.manualExposure) {
                if (iso != null) lastIso = iso
                if (exp != null) lastExposure = exp
            }
            if (focus != null) lastFocus = focus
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
        val a: Rect = if (legacyCrop(ci)) cropRegion(ci) else ci.activeArray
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
            if (nightEnabled && nightCapable(ci)) {
                val astro = astroEnabled && astroCapable(ci)
                if (takeNight(ci, astro = astro)) return@post
                main.post { listener.onHdrUnavailable("Gece çekimi başlatılamadı, tek kare çekiliyor") }
            }
            if (hdrEnabled && burstHdr(ci) && hdrCapable(ci) && !(settings.manualExposure &&
                    (settings.exposureNs ?: 0L) > MAX_PREVIEW_EXPOSURE)) {
                if (takeNight(ci, night = false)) return@post
            }
            if (ringMode && takeHdr(ci)) return@post
            if (hdrEnabled && hdrCapable(ci) && ringMode && !hdrWarned) {
                hdrWarned = true
                val why = processor.initError?.takeIf { it.isNotEmpty() } ?: "yeterli kare yok"
                main.post { listener.onHdrUnavailable("HDR+ bu çekimde kullanılamadı ($why), tek kare çekiliyor") }
            }
            takeSingle(ci)
        }
    }

    private fun takeSingle(ci: CameraInfo) {
        val h = handler ?: return
        run {
            val dev = device ?: return
            val s = session ?: return
            val jpeg = jpegReader ?: return
            try {
                // RAW akışı açıkken tek karede DNG istemeyiz (halka tamponla karışır)
                val withRaw = rawEnabled && rawInSession && rawReader != null && !ringMode && !rawPaused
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
                if (withRaw) stillRawExpected++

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

    // ---------------------------------------------------------------- HDR+

    /** Halka tampondaki kareleri GPU'ya verir. Kare yetmezse false (tek kareye düşülür). */
    private fun takeHdr(ci: CameraInfo): Boolean {
        if (!processor.ready || processor.busy || activeJob != null) return false
        val frames = ring.mapNotNull { img -> ringResults[img.timestamp]?.let { RawFrame(img, it) } }.takeLast(RING_SIZE)
        if (frames.size < 2) return false
        val taken = frames.map { it.image }.toSet()
        ring.filter { it !in taken }.forEach { try { it.close() } catch (_: Exception) {} }
        ring.clear()
        heldByJob = frames.size

        val biasStops = hdrBiasIndex(ci) * ci.evStep.toFloat()
        // Kopyalama bitene kadar RAW akışını durdur (önizleme sürer)
        rawPaused = true
        updatePreviewInternal()

        val base = "IMG_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val z = zoomFor(ci)
        // 2x: süper çözünürlük; birleştirilmiş DNG ve koyu kare yok (DNG'nin gölgeleme/bozulma bilgisi tam kareye göre)
        val job = HdrJob(frames, ci, jpegOrientation(ci), base, rawEnabled && z == 1, biasStops,
            SystemClock.elapsedRealtime(), zoom = z)
        if (portraitEnabled && portraitCapable(ci)) {
            // Özne: halka referansının odağı. Yakın ve uzak odak kareleri, kareler GPU'ya kopyalanınca çekilir.
            val subj = frames.last().result.get(CaptureResult.LENS_FOCUS_DISTANCE)
            val plan = subj?.let { Portrait.plan(it, ci.minFocus) }
            if (plan != null) job.portrait = plan
            else main.post { listener.onHdrUnavailable(if (subj == null) "Portre: odak uzaklığı bilinmiyor, HDR+ çekildi"
                else "Portre: özne çok uzak (${"%.1f".format(Locale("tr"), 1f / maxOf(subj, 0.01f))} m), HDR+ çekildi") }
        }
        activeJob = job
        // Sahnede kırpılan parlak bölge varsa koyu kare iste (işlemci onu kısa bir süre bekler)
        val ref = frames.last()
        if (z == 1) {
            val clip = try { clippedFraction(ci, ref) } catch (e: Exception) { Log.w(TAG, "kırpılma ölçülemedi", e); 0f }
            Log.i(TAG, "HDR+: kırpılan piksel oranı ${"%.4f".format(Locale.US, clip)}")
            if (clip >= HDR_CLIP_FRACTION && job.steps.dark) requestDark(ci, job, ref.result)
        }
        main.post {
            listener.onCaptureStarted(0L)
            listener.onProcessing(job.label, frames.size)
        }
        processor.submit(job, hdrCallback)
        return true
    }

    /** RAW karede (seyrek örnekle) beyaz seviyesine yakın piksellerin oranı. */
    private fun clippedFraction(ci: CameraInfo, f: RawFrame): Float {
        val plane = f.image.planes[0]
        val buf = plane.buffer.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val rs = plane.rowStride
        val w = f.image.width
        val h = f.image.height
        val white = (f.result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            ?: ci.chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
        val black = f.result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.average()?.toFloat() ?: 64f
        val limit = (black + HDR_CLIP_LEVEL * (white - black)).toInt()
        var n = 0; var hit = 0
        // Her 7. satır ve sütun (tek sayı: bütün Bayer renkleri örneklenir), ~250 bin örnek
        var y = 0
        while (y < h) {
            val row = y * rs
            var x = 0
            while (x < w) {
                if ((buf.getShort(row + 2 * x).toInt() and 0xFFFF) >= limit) hit++
                n++
                x += 7
            }
            y += 7
        }
        return if (n == 0) 0f else hit.toFloat() / n
    }

    /** Referansın HDR_DARK_STOPS kadar koyu, aynı odak ve beyaz dengeli bir RAW kare çeker. */
    private fun requestDark(ci: CameraInfo, job: HdrJob, ref: TotalCaptureResult) {
        if (!ci.manualSensor) return
        val dev = device ?: return
        val s = session ?: return
        val raw = rawReader ?: return
        val preview = previewSurface ?: return
        val refIso = ref.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
        val refExp = ref.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
        val isoMin = ci.isoRange?.lower ?: 100
        val expMin = ci.expRange?.lower ?: 100_000L
        val target = refIso.toDouble() * refExp / (1 shl HDR_DARK_STOPS)
        // Önce süreyi kısalt (aynı ISO), yetmezse ISO'yu düşür
        var exp = (refExp / (1 shl HDR_DARK_STOPS)).coerceAtLeast(expMin)
        val iso = Math.round(target / exp).toInt().coerceAtLeast(isoMin)
        if (iso.toDouble() * exp > target * 1.5) exp = (target / iso).toLong().coerceAtLeast(expMin)
        if (iso.toDouble() * exp > target * 1.6) {
            Log.i(TAG, "HDR+: sahne çok parlak, daha koyu kare çekilemiyor")
            return
        }
        try {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            b.addTarget(preview)
            b.addTarget(raw.surface)
            b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
            ref.get(CaptureResult.SENSOR_FRAME_DURATION)?.let { b.set(CaptureRequest.SENSOR_FRAME_DURATION, it) }
            val focus = ref.get(CaptureResult.LENS_FOCUS_DISTANCE)
            if (ci.afAvailable && focus != null) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus)
            } else if (!ci.afAvailable) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            }
            b.set(CaptureRequest.CONTROL_AWB_MODE, settings.awbMode)
            b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
            if (ci.ois) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
            if (ci.shadingMap) b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
            applyZoom(b, ci)
            b.setTag(DarkTag(job))
            job.darkExpected = true
            stillRawExpected++
            s.capture(b.build(), darkCallback, handler)
            Log.i(TAG, "HDR+: koyu kare istendi (ISO $iso, ${exp / 1000} µs; referans ISO $refIso, ${refExp / 1000} µs)")
        } catch (e: Exception) {
            Log.w(TAG, "koyu kare istenemedi", e)
            job.darkFailed = true
            if (stillRawExpected > 0) stillRawExpected--
        }
    }

    private val darkCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            pendingResults[ts] = result
            tryPairRaw(ts)
        }

        override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            Log.w(TAG, "koyu kare alınamadı, neden ${failure.reason}")
            (request.tag as? DarkTag)?.job?.darkFailed = true
            if (stillRawExpected > 0) stillRawExpected--
        }
    }

    // ---------------------------------------------------------------- Portre (v0.13)

    /**
     * Portre: referansla aynı pozlama ve beyaz dengesinde, önce yakına sonra sonsuza odaklı RAW kareler
     * (konum başına Portrait.SETTLE_FRAMES kare: lens oturana dek; en son durağan olanı kullanılır), sonra
     * lens özneye geri döner. RAW akışı bu sırada kapalı kalır (kareler halka tampona karışmasın).
     */
    private fun requestFocus(job: HdrJob): Boolean {
        val plan = job.portrait ?: return false
        val ci = job.info
        val dev = device ?: return false
        val s = session ?: return false
        val raw = rawReader ?: return false
        val preview = previewSurface ?: return false
        val ref = job.frames.last().result
        val iso = ref.get(CaptureResult.SENSOR_SENSITIVITY) ?: return false
        val exp = ref.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return false
        try {
            fun req(focus: Float, tag: FocusTag?): CaptureRequest {
                val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                b.addTarget(preview)
                if (tag != null) b.addTarget(raw.surface)
                b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
                ref.get(CaptureResult.SENSOR_FRAME_DURATION)?.let { b.set(CaptureRequest.SENSOR_FRAME_DURATION, it) }
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus)
                b.set(CaptureRequest.CONTROL_AWB_MODE, settings.awbMode)
                b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
                if (ci.ois) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
                if (tag != null && ci.shadingMap) {
                    b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                }
                applyZoom(b, ci)
                b.setTag(tag)
                return b.build()
            }
            val n = Portrait.SETTLE_FRAMES
            val reqs = ArrayList<CaptureRequest>()
            repeat(n) { reqs.add(req(plan.near, FocusTag(job, 0))) }
            repeat(n) { reqs.add(req(plan.far, FocusTag(job, 1))) }
            reqs.add(req(plan.subject, null))   // lens özneye dönsün (önizleme)
            job.expectFocus(n)
            focusJob = job
            focusSeqEnded = false
            rawPaused = true
            stillRawExpected += 2 * n
            s.captureBurst(reqs, focusCallback, handler)
            Log.i(TAG, String.format(Locale.US, "Portre: odak kareleri istendi (yakın %.2f, uzak %.2f, özne %.2f D; ISO %d, %d µs)",
                plan.near, plan.far, plan.subject, iso, exp / 1000))
            handler?.postDelayed({ if (focusJob === job) endFocus(force = true) }, 4000)
            return true
        } catch (e: Exception) {
            Log.w(TAG, "portre odak kareleri istenemedi", e)
            if (focusJob === job) endFocus(force = true)
            return false
        }
    }

    private val focusCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            if (request.tag !is FocusTag) return
            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            pendingResults[ts] = result
            tryPairRaw(ts)
        }

        override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            val t = request.tag as? FocusTag ?: return
            Log.w(TAG, "portre odak karesi alınamadı, neden ${failure.reason}")
            t.job.focusMissed(t.pos)
            if (stillRawExpected > 0) stillRawExpected--
            maybeEndFocus()
        }

        override fun onCaptureSequenceCompleted(s: CameraCaptureSession, sequenceId: Int, frameNumber: Long) {
            focusSeqEnded = true
            maybeEndFocus()
        }

        override fun onCaptureSequenceAborted(s: CameraCaptureSession, sequenceId: Int) {
            focusJob?.focusFailed = true
            endFocus(force = true)
        }
    }

    /** Bütün odak kareleri eşleştiyse RAW akışını yeniden aç. */
    private fun maybeEndFocus() {
        if (focusJob != null && focusSeqEnded && stillRawExpected == 0) endFocus(force = false)
    }

    private fun endFocus(force: Boolean) {
        if (focusJob == null) return
        focusJob = null
        if (force) {
            stillRawExpected = 0
            pendingRaw.values.forEach { try { it.close() } catch (_: Exception) {} }
            pendingRaw.clear()
            pendingResults.clear()
        }
        if (activeJob == null) {
            rawPaused = false
            updatePreviewInternal()
        }
    }

    // ---------------------------------------------------------------- Gece

    /**
     * Gece çekimi: önizlemenin otomatik pozlamasından (ISO × süre) toplam ışık hedefi çıkarılır,
     * kare başına süre lensin sınırını (ana kamerada 1/8 sn), ISO 800'ü aşmayacak şekilde bölünür.
     * Eksik kalan parlaklık birleştirmeden sonra (gürültüsü azalmış görüntüde) dijital kazançla tamamlanır.
     * [night] = false: makroda HDR+ (aynı yol, önizleme parlaklığında, kısa kareler, gece aydınlatması yok).
     */
    private fun takeNight(ci: CameraInfo, night: Boolean = true, astro: Boolean = false): Boolean {
        if (!processor.ready || processor.busy || activeJob != null) return false
        val dev = device ?: return false
        val s = session ?: return false
        val raw = rawReader ?: return false
        val preview = previewSurface ?: return false

        val isoR = ci.isoRange
        val expR = ci.expRange
        val isoMin = isoR?.lower ?: 100
        val isoMax = minOf(NIGHT_ISO_MAX, isoR?.upper ?: NIGHT_ISO_MAX).coerceAtLeast(isoMin)
        val expMin = expR?.lower ?: 100_000L
        val expMaxDev = expR?.upper ?: 1_000_000_000L

        val prof = ci.profile
        val iso: Int
        val exp: Long
        val n: Int
        var extraGain = 1.0
        if (astro && settings.manualExposure && ci.manualSensor) {
            // Astro, Pro değerleriyle: verilmeyen değer lensin astro varsayılanından
            exp = (settings.exposureNs ?: prof.astroMaxFrameNs).coerceIn(expMin, expMaxDev)
            iso = (settings.iso ?: isoMax).coerceIn(isoMin, isoR?.upper ?: 6400)
            n = (prof.astroTotalNs / exp).toInt().coerceIn(prof.astroMinFrames, prof.astroMaxFrames)
        } else if (astro) {
            // Önce ISO 800'de uzun süre; sahne parlaksa önce ISO, sonra süre düşer
            var target = (lastIso ?: 6400).toDouble() * (lastExposure ?: 100_000_000L).toDouble() * ASTRO_BRIGHTEN
            if ((lastIso ?: 6400) >= ASTRO_DARK_ISO) target = maxOf(target, ASTRO_DARK_TARGET)
            val expMax = minOf(prof.astroMaxFrameNs, expMaxDev)
            var e = (target / isoMax).toLong().coerceIn(minOf(ASTRO_MIN_FRAME_NS, expMax), expMax)
            var i = Math.round(target / e).toInt().coerceIn(isoMin, isoMax)
            if (i.toDouble() * e > target * 1.2) e = (target / i).toLong().coerceIn(expMin, expMax)
            exp = e; iso = i
            extraGain = (target / (iso.toDouble() * exp)).coerceIn(1.0, ASTRO_MAX_GAIN)
            n = (prof.astroTotalNs / exp).toInt().coerceIn(prof.astroMinFrames, prof.astroMaxFrames)
        } else if (settings.manualExposure && ci.manualSensor) {
            // Pro modda kullanıcının değerleri (sehpada uzun pozlama için)
            iso = (settings.iso ?: lastIso ?: 800).coerceIn(isoMin, isoR?.upper ?: 6400)
            exp = (settings.exposureNs ?: lastExposure ?: 100_000_000L).coerceIn(expMin, expMaxDev)
            n = (maxOf(prof.nightTotalNs, exp * 2) / exp).toInt().coerceIn(2, prof.nightMaxFrames)
        } else {
            val brighten = if (night) NIGHT_BRIGHTEN else 1.0
            val target = (lastIso ?: 800).toDouble() * (lastExposure ?: 66_000_000L).toDouble() * brighten
            val expMax = minOf(prof.maxFrameNs(ci.ois), expMaxDev)
            exp = (target / isoMin).toLong().coerceIn(expMin, expMax)
            iso = Math.round(target / exp).toInt().coerceIn(isoMin, isoMax)
            extraGain = (target / (iso.toDouble() * exp)).coerceIn(1.0, 8.0)
            n = (prof.nightTotalNs / exp).toInt().coerceIn(prof.nightMinFrames, prof.nightMaxFrames)
        }

        val base = "IMG_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val frameMs = maxOf(exp / 1_000_000L, 33L)
        val z = zoomFor(ci)
        val job = NightJob(ci, jpegOrientation(ci), base, rawEnabled && z == 1, n, extraGain.toFloat(),
            timeoutMs = n * (frameMs + if (astro) 500L else 0L) + 6000L, startMs = SystemClock.elapsedRealtime(),
            night = night, zoom = z, astro = astro)
        if (astro && job.steps.astroShake && ci.realtimeTimestamps && steady.available) {
            val a = ci.activeArray
            val corner = (kotlin.math.hypot(a.width().toDouble(), a.height().toDouble()) / 2).toFloat()
            job.shake = { r ->
                val t0 = r.get(CaptureResult.SENSOR_TIMESTAMP)
                val e = r.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                if (t0 == null || e == null) null else steady.shakePx(t0, t0 + e, ci.focalPx, corner)
            }
        }

        try {
            val reqs = (0 until n).map {
                val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                b.addTarget(preview)
                b.addTarget(raw.surface)
                b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, exp)
                // Odağı kilitle: kareler arasında odak kaymasın. Astro: elle odak yoksa sonsuz (karanlıkta
                // otomatik odak tutmaz)
                val focus = settings.focusDiopters ?: if (astro) 0f else lastFocus
                if (ci.afAvailable && focus != null) {
                    b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                    b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus)
                } else if (!ci.afAvailable) {
                    b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                }
                b.set(CaptureRequest.CONTROL_AWB_MODE, settings.awbMode)
                b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
                // Sehpada OIS kapalı: titreme yokken kendisi görüntüyü kaydırabilir
                if (ci.ois) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    if (astro) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
                if (ci.shadingMap) b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                applyZoom(b, ci)   // önizleme çekim sırasında 1x'e sıçramasın
                b.setTag(NightTag(job))
                b.build()
            }
            // Halka tampon kapalı (gece modunda istenmez); kalan kareleri bırak
            rawPaused = true
            clearRing()
            stillRawExpected += n
            activeJob = job
            processor.submit(job, hdrCallback)
            s.stopRepeating()
            s.captureBurst(reqs, nightCallback, handler)
        } catch (e: Exception) {
            Log.e(TAG, "takeNight", e)
            stillRawExpected = 0
            job.captureEnded = true
            job.releaseImages()
            rawPaused = false
            updatePreviewInternal()
            // İşlemci kare beklerken iptali görür ve hata verir; activeJob onUploaded'da temizlenir
            return activeJob === job
        }
        val totalMs = n * frameMs
        main.post {
            listener.onCaptureStarted(0L)
            listener.onNightStarted(job.label, n, exp, iso, totalMs)
        }
        return true
    }

    private val nightCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            pendingResults[ts] = result
            tryPairRaw(ts)
        }

        override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            Log.w(TAG, "gece karesi alınamadı, neden ${failure.reason}")
            (request.tag as? NightTag)?.job?.failed?.incrementAndGet()
            if (stillRawExpected > 0) stillRawExpected--
        }

        override fun onCaptureSequenceCompleted(s: CameraCaptureSession, sequenceId: Int, frameNumber: Long) = endBurst()
        override fun onCaptureSequenceAborted(s: CameraCaptureSession, sequenceId: Int) = endBurst()
    }

    private fun endBurst() {
        (activeJob as? NightJob)?.captureEnded = true
        updatePreviewInternal()
    }

    // ---------------------------------------------------------------- birleştirme sonucu

    private val hdrCallback = object : HdrCallback {
        override fun onUploaded(job: Shot) {
            handler?.post {
                if (activeJob !== job) return@post
                activeJob = null
                heldByJob = 0
                rawPaused = focusJob != null
                if (job is NightJob || (job is HdrJob && job.darkExpected)) {
                    // Eşleşmeden kalan kareleri ve sonuçları temizle
                    stillRawExpected = 0
                    pendingRaw.values.forEach { try { it.close() } catch (_: Exception) {} }
                    pendingRaw.clear()
                    pendingResults.clear()
                }
                // Portre: halka kareleri bırakıldı (RAW tamponu boş), şimdi yakın ve uzak odak kareleri
                if (job is HdrJob && job.portrait != null && info === job.info && !requestFocus(job)) {
                    job.focusFailed = true
                }
                updatePreviewInternal()
            }
            if (job is NightJob) main.post { listener.onProcessing(job.label, job.expected - job.failed.get()) }
        }

        override fun onFrame(job: Shot, received: Int, expected: Int) {
            main.post { listener.onNightProgress(received, expected) }
        }

        override fun onDone(job: Shot, output: HdrOutput?, error: Throwable?) {
            saver.execute {
                if (output == null) {
                    if (job is NightJob && !job.night) {
                        // Makroda art arda çekim çalışmadı: bu oturumda tek kareye dön
                        handler?.post { if (info === job.info) hdrBroken = true }
                    }
                    val log = PhotoSaver.saveText(context.contentResolver, "hata_${job.baseName}.txt", errorReport(job, error))
                    val msg = "${job.label} hatası: ${error?.message ?: "bilinmiyor"}" +
                        if (log != null) " (ayrıntı: İndirilenler/IbnulHeysem)" else ""
                    main.post { listener.onPhotoSaved(null, msg) }
                    return@execute
                }
                var uri: Uri? = null
                var err: String? = null
                try {
                    uri = PhotoSaver.save(context.contentResolver, "${job.baseName}.jpg", "image/jpeg",
                        after = { writeExif(it, job) }) { out ->
                        output.bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, out)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "save hdr jpeg", e)
                    err = "JPEG kaydedilemedi: ${e.message}"
                } finally {
                    output.bitmap.recycle()
                }
                val secs = (SystemClock.elapsedRealtime() - job.startMs) / 1000.0
                val summary = String.format(Locale("tr"), "%s %d kare · %.1f sn", job.label, output.frameCount, secs) +
                    (if ((job as? HdrJob)?.darkUsed == true) " · parlak bölge kurtarıldı" else "") +
                    (if (job.superRes) " · süper çözünürlük" else "") +
                    (if (job.distortionFixed && job.info.kind != LensKind.MAIN) " · bozulma düzeltildi" else "") +
                    (job.caFixed?.let { " · renk sapması düzeltildi" + if (it != "ölçüldü") " ($it)" else "" } ?: "") +
                    (if (job.fringeFixed >= HdrProcessor.PF_REPORT_MIN) " · mor saçak bastırıldı" else "") +
                    ((job as? HdrJob)?.portraitNote?.let { " · $it" } ?: "") +
                    (job.note?.let { " · $it" } ?: "") +
                    (if (!job.steps.allOn) " · deneme, kapalı: ${job.steps.offText}" else "")
                main.post {
                    listener.onPhotoSaved(uri, err)
                    if (uri != null) listener.onHdrDone(summary)
                }
                output.depthMap?.let { m ->
                    try {
                        PhotoSaver.saveDownloadImage(context.contentResolver, "derinlik_${job.baseName}.png", m)
                    } catch (e: Exception) {
                        Log.w(TAG, "derinlik haritası kaydedilemedi", e)
                    } finally {
                        m.recycle()
                    }
                }
                output.dng?.let { buf ->
                    var ok = false
                    try {
                        DngCreator(job.info.chars, job.refResult ?: return@let).use { dng ->
                            dng.setOrientation(exifOrientation(job.rotation))
                            PhotoSaver.save(context.contentResolver, "${job.baseName}.dng", "image/x-adobe-dng") {
                                dng.writeByteBuffer(it, android.util.Size(output.rawWidth, output.rawHeight), buf, 0)
                            }
                        }
                        ok = true
                    } catch (e: Exception) {
                        Log.e(TAG, "save merged dng", e)
                    }
                    main.post { listener.onRawSaved(ok) }
                }
            }
        }
    }

    private fun writeExif(uri: Uri, job: Shot) {
        val r = job.refResult ?: return
        context.contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
            val ex = ExifInterface(pfd.fileDescriptor)
            val now = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())
            ex.setAttribute(ExifInterface.TAG_MAKE, android.os.Build.MANUFACTURER)
            ex.setAttribute(ExifInterface.TAG_MODEL, android.os.Build.MODEL)
            val extra = if ((job as? HdrJob)?.darkUsed == true) " +dark" else ""
            val sr = (if (job.superRes) " superres" else "") + (if ((job as? HdrJob)?.portraitDone == true) " portrait" else "")
            val off = job.steps.offExif.let { if (it.isEmpty()) "" else " $it" }
            ex.setAttribute(ExifInterface.TAG_SOFTWARE, "IbnulHeysem ${job.label} ${job.mergedCount} frames$extra$sr$off")
            if (job.zoom == 2) ex.setAttribute(ExifInterface.TAG_DIGITAL_ZOOM_RATIO, "2/1")
            ex.setAttribute(ExifInterface.TAG_DATETIME, now)
            ex.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, now)
            ex.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            r.get(CaptureResult.SENSOR_SENSITIVITY)?.let { ex.setAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS, it.toString()) }
            r.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { ex.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, (it / 1e9).toString()) }
            job.info.aperture?.let { ex.setAttribute(ExifInterface.TAG_F_NUMBER, it.toString()) }
            job.info.focalLength?.let { ex.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "${(it * 100).toInt()}/100") }
            ex.saveAttributes()
        }
    }

    private fun errorReport(job: Shot, error: Throwable?): String {
        val sw = java.io.StringWriter()
        error?.printStackTrace(java.io.PrintWriter(sw))
        val r = job.refResult ?: (job as? HdrJob)?.frames?.lastOrNull()?.result
        val count = when (job) {
            is HdrJob -> "${job.frames.size} kare"
            is NightJob -> "${job.expected} kare istendi, ${job.failed.get()} kare alınamadı"
            else -> ""
        }
        return buildString {
            appendLine("İbnü'l Heysem ${job.label} hata raporu")
            appendLine("Kamera ${job.info.id}, $count, döndürme ${job.rotation}, yakınlaştırma ${job.zoom}x" +
                if (job.zoom == 2) (if (job.superRes) " (süper çözünürlük)" else " (kırpma)") else "")
            if (r != null) appendLine("ISO ${r.get(CaptureResult.SENSOR_SENSITIVITY)}, pozlama ${r.get(CaptureResult.SENSOR_EXPOSURE_TIME)} ns")
            appendLine("Birleştirilen kare: ${job.mergedCount}" + (job.note?.let { " ($it)" } ?: ""))
            if (!job.steps.allOn) appendLine("Deneme menüsünde kapalı adımlar: ${job.steps.offText}")
            (job as? HdrJob)?.portrait?.let { p ->
                appendLine(String.format(Locale.US, "Portre: özne %.2f D, yakın %.2f D, uzak %.2f D", p.subject, p.near, p.far) +
                    ((job as? HdrJob)?.portraitNote?.let { " · $it" } ?: ""))
            }
            appendLine("GPU: ${processor.gpuInfo}" + (processor.initError?.takeIf { it.isNotEmpty() }?.let { " · $it" } ?: ""))
            try {
                val am = context.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                val mi = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
                appendLine("Bellek: boş ${mi.availMem / 1048576} MB / toplam ${mi.totalMem / 1048576} MB" +
                    if (mi.lowMemory) " (düşük bellek)" else "")
            } catch (_: Exception) {}
            try { appendLine("Sürüm: ${context.packageManager.getPackageInfo(context.packageName, 0).versionName}") } catch (_: Exception) {}
            appendLine()
            append(sw.toString())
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
        // Tampon dolmasın: alınabilecek yer kalmadıysa halkadaki en eski kareyi bırak
        if (ring.isNotEmpty() && ring.size + heldByJob + pendingRaw.size >= RAW_MAX_IMAGES - 1) {
            try { ring.removeFirst().close() } catch (_: Exception) {}
        }
        val image = try { reader.acquireNextImage() } catch (e: Exception) { null } ?: return
        if (stillRawExpected > 0 && !ringMode) {
            pendingRaw[image.timestamp] = image
            tryPairRaw(image.timestamp)
            // Akış durdurulmadan önce yola çıkmış (sonucu hiç gelmeyecek) kareler tamponu tıkamasın:
            // eşleşmeyi bekleyen en çok 2 kare tutulur, fazlası en eskiden bırakılır
            while (activeJob is HdrJob && pendingRaw.size > 2) {
                val oldest = pendingRaw.keys.minOrNull() ?: break
                pendingRaw.remove(oldest)?.let { try { it.close() } catch (_: Exception) {} }
            }
            return
        }
        if (!ringMode) { image.close(); return }
        ring.addLast(image)
        while (ring.size > RING_SIZE) try { ring.removeFirst().close() } catch (_: Exception) {}
    }

    private fun tryPairRaw(ts: Long) {
        val result = pendingResults[ts] ?: return
        val image = pendingRaw[ts] ?: return
        pendingResults.remove(ts)
        pendingRaw.remove(ts)
        if (stillRawExpected > 0) stillRawExpected--
        (result.request.tag as? NightTag)?.let { nt ->
            if (activeJob === nt.job && !nt.job.isCancelled) nt.job.queue.offer(RawFrame(image, result)) else image.close()
            return
        }
        (result.request.tag as? DarkTag)?.let { dt ->
            if (activeJob !== dt.job || !dt.job.offerDark(RawFrame(image, result))) image.close()
            return
        }
        (result.request.tag as? FocusTag)?.let { ft ->
            if (focusJob !== ft.job || !ft.job.offerFocus(ft.pos, RawFrame(image, result))) image.close()
            maybeEndFocus()
            return
        }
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

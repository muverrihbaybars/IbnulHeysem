package com.bee.ibnulheysem

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.util.Range
import android.util.Rational
import android.util.Size
import kotlin.math.abs

/** Bir kameranın işimize yarayan özellikleri, tek yerde. */
class CameraInfo(val id: String, val chars: CameraCharacteristics) {

    private val caps: IntArray =
        chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()

    val isFront: Boolean =
        chars.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT

    val sensorOrientation: Int = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

    val manualSensor: Boolean =
        caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)

    val isoRange: Range<Int>? = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
    val expRange: Range<Long>? = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)

    val minFocus: Float = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    private val afModes: IntArray =
        chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
    val afAvailable: Boolean = minFocus > 0f && afModes.contains(CameraMetadata.CONTROL_AF_MODE_AUTO)
    val continuousAf: Boolean = afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)

    val awbModes: IntArray =
        chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf(CameraMetadata.CONTROL_AWB_MODE_AUTO)

    val evRange: Range<Int> =
        chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
    val evStep: Rational =
        chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP) ?: Rational(1, 3)

    val activeArray: Rect =
        chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 4000, 3000)

    /** Önizlemede yakınlaştırma: Android 11+ CONTROL_ZOOM_RATIO aralığı (yoksa null: kırpma bölgesiyle). */
    val zoomRatioRange: Range<Float>? =
        if (android.os.Build.VERSION.SDK_INT >= 30) chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null
    val maxDigitalZoom: Float = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f

    /** Bu kamerada 2x (orta bölge) çekim yapılabilir mi: yalnız ana kamera. */
    val zoom2Capable: Boolean get() = kind == LensKind.MAIN &&
        ((zoomRatioRange?.contains(2f) == true) || maxDigitalZoom >= 2f)

    val maxAfRegions: Int = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
    val maxAeRegions: Int = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0

    val ois: Boolean = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true

    val hqNoiseReduction: Boolean = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
        ?.contains(CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY) == true
    val hqEdge: Boolean = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
        ?.contains(CameraMetadata.EDGE_MODE_HIGH_QUALITY) == true
    val shadingMap: Boolean = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)
        ?.contains(CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON) == true

    val aperture: Float? = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()
    val focalLength: Float? = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()

    private val hwLevel: Int = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
        ?: CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY

    /** Sürekli RAW akışı için FULL veya LEVEL_3 gerekir (LIMITED makro kamerada güvenilmez). */
    val fullOrBetter: Boolean = hwLevel == CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL ||
        hwLevel == CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3

    /** 35 mm eşdeğer odak uzaklığı (sensör boyutu bilinmiyorsa null). */
    val equivFocal: Float? = run {
        val f = focalLength ?: return@run null
        val p = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return@run null
        val diag = kotlin.math.sqrt(p.width * p.width + p.height * p.height)
        if (diag <= 0f) null else f * 43.27f / diag
    }

    /** Odak uzaklığı, piksel arrayi pikseli cinsinden (sarsıntı ölçümü için; bilinmiyorsa ~24 mm eşdeğeri). */
    val focalPx: Float = run {
        val f = focalLength
        val p = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val pa = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        if (f != null && p != null && pa != null && p.width > 0f) f / p.width * pa.width else 2600f
    }

    /** Kameranın zaman damgası jiroskopla aynı saatte mi (REALTIME). */
    val realtimeTimestamps: Boolean = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
        CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME

    /** Önizlemede en uzun pozlamaya izin veren hedef kare hızı aralığı (astro önizlemesi için). */
    val slowestFps: Range<Int>? = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        ?.filter { it.lower > 0 }?.minWithOrNull(compareBy<Range<Int>>({ it.lower }, { -it.upper }))

    /** Lens türü: işleme ayarları ([LensProfile]) buna göre seçilir. */
    val kind: LensKind = when {
        isFront -> LensKind.FRONT
        !fullOrBetter -> LensKind.MACRO                     // bu telefonda yalnız makro LIMITED
        (equivFocal ?: 24f) < 19f -> LensKind.WIDE
        else -> LensKind.MAIN
    }

    val profile: LensProfile get() = LensProfile.of(kind)

    /** Lensin geometrik bozulma katsayıları [k1, k2, k3, k4(p1), k5(p2)] (yoksa null). */
    val distortion: FloatArray? = chars.get(CameraCharacteristics.LENS_DISTORTION)?.takeIf { it.size >= 5 }

    /** Optik merkez [cx, cy] (ön düzeltme etkin alanına göre, piksel) ve o alanın boyutu. */
    val intrinsics: FloatArray? = chars.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)?.takeIf { it.size >= 5 }
    val preCorrectionArray: Rect? = chars.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)
    val pixelArray: Size? = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)

    val hqAberration: Boolean = chars.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES)
        ?.contains(CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY) == true
    val hqDistortionCorrection: Boolean = chars.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES)
        ?.contains(CameraMetadata.DISTORTION_CORRECTION_MODE_HIGH_QUALITY) == true

    private val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        ?: throw IllegalStateException("Kamera $id akış yapılandırması vermiyor")

    val jpegSize: Size = pickLargest43(map.getOutputSizes(ImageFormat.JPEG) ?: emptyArray())
        ?: throw IllegalStateException("Kamera $id JPEG desteklemiyor")

    val rawSize: Size? =
        if (caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW))
            map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height }
        else null

    val previewSize: Size = pickPreview(map.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray())

    private fun aspect(s: Size) = s.width.toDouble() / s.height

    private fun pickLargest43(sizes: Array<Size>): Size? {
        val four3 = sizes.filter { abs(aspect(it) - 4.0 / 3.0) < 0.01 }
        return (four3.ifEmpty { sizes.toList() }).maxByOrNull { it.width.toLong() * it.height }
    }

    private fun pickPreview(sizes: Array<Size>): Size {
        val target = aspect(jpegSize)
        val ok = sizes.filter { abs(aspect(it) - target) < 0.01 && it.width <= 1920 && it.height <= 1440 }
        return ok.maxByOrNull { it.width.toLong() * it.height }
            ?: sizes.filter { it.width <= 1920 }.maxByOrNull { it.width.toLong() * it.height }
            ?: Size(1440, 1080)
    }

    /** Ekrandaki (dikey, 0..1) bir noktayı sensör koordinatlarına çevirir. */
    fun viewToSensor(nxIn: Float, ny: Float): Pair<Float, Float> {
        val nx = if (isFront) 1f - nxIn else nxIn
        return when (sensorOrientation) {
            90 -> Pair(ny, 1f - nx)
            180 -> Pair(1f - nx, 1f - ny)
            270 -> Pair(1f - ny, nx)
            else -> Pair(nx, ny)
        }
    }
}

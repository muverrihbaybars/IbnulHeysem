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

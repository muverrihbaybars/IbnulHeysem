package com.bee.ibnulheysem

import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.util.Log
import kotlin.math.abs
import kotlin.math.max

/**
 * Lens geometrik bozulma düzeltmesi (özellikle geniş açıdaki fıçı bozulması). Stok kamera bunu ISP'de
 * yapar; RAW'dan işlediğimiz için biz yapmalıyız. Camera2 modeli (LENS_DISTORTION):
 * düzeltilmiş görüntüdeki (xi, yi) için girdide örneklenecek nokta
 *   xc = xi(1 + k1 r² + k2 r⁴ + k3 r⁶) + k4·2·xi·yi + k5(r² + 2xi²)
 *   yc = yi(1 + k1 r² + k2 r⁴ + k3 r⁶) + k5·2·xi·yi + k4(r² + 2yi²)
 * Koordinatların merkezi optik merkezdir; her eksende merkezden uzak kenar 1 olacak şekilde normalleştirilir.
 */
class Distortion(
    val k: FloatArray,      // k1, k2, k3, k4, k5
    val cx: Float, val cy: Float,   // optik merkez (RAW piksel)
    val nx: Float, val ny: Float,   // normalleştirme yarıçapları (RAW piksel)
    val scale: Float,               // düzeltilmiş koordinat çarpanı (<1: kenarlar kırpılır)
) {
    /** Düzeltilmiş görüntüdeki piksel → girdideki piksel. */
    fun map(px: Float, py: Float, s: Float = scale): Pair<Float, Float> {
        val xi = (px - cx) / nx * s
        val yi = (py - cy) / ny * s
        val r2 = xi * xi + yi * yi
        val rad = 1f + k[0] * r2 + k[1] * r2 * r2 + k[2] * r2 * r2 * r2
        val xc = xi * rad + k[3] * 2f * xi * yi + k[4] * (r2 + 2f * xi * xi)
        val yc = yi * rad + k[4] * 2f * xi * yi + k[3] * (r2 + 2f * yi * yi)
        return Pair(xc * nx + cx, yc * ny + cy)
    }

    companion object {
        private const val TAG = "IbnulHeysem"

        /**
         * Optik merkez ve normalleştirme yarıçapları (RAW piksel): (cx, cy, nx, ny). Kamera kalibrasyon
         * vermiyorsa merkez görüntünün ortasıdır. Renk sapması düzeltmesi (v0.9) de bu merkezi kullanır.
         */
        fun geometry(info: CameraInfo, r: TotalCaptureResult?, w: Int, h: Int): FloatArray {
            val intr = r?.get(CaptureResult.LENS_INTRINSIC_CALIBRATION)?.takeIf { it.size >= 5 } ?: info.intrinsics
            val pc = info.preCorrectionArray
            // Ön düzeltme etkin alanı → RAW görüntü koordinatları
            var sx = 1f; var sy = 1f; var ox = 0f; var oy = 0f
            var pcw = w.toFloat(); var pch = h.toFloat()
            if (pc != null && pc.width() > 0 && pc.height() > 0) {
                pcw = pc.width().toFloat(); pch = pc.height().toFloat()
                val pa = info.pixelArray
                if (pc.width() == w && pc.height() == h) {
                    // RAW zaten ön düzeltme alanı
                } else if (pa != null && pa.width == w && pa.height == h) {
                    ox = pc.left.toFloat(); oy = pc.top.toFloat()
                } else {
                    sx = w / pcw; sy = h / pch
                }
            }
            val cxp = intr?.get(2)?.takeIf { it > 0f && it < pcw } ?: (pcw / 2f)
            val cyp = intr?.get(3)?.takeIf { it > 0f && it < pch } ?: (pch / 2f)
            val cx = cxp * sx + ox
            val cy = cyp * sy + oy
            val nx = max(cxp, pcw - cxp) * sx
            val ny = max(cyp, pch - cyp) * sy
            return floatArrayOf(cx, cy, nx, ny)
        }

        /**
         * Bu kare için düzeltme parametreleri; kamera katsayı vermiyorsa, katsayılar sıfırsa ya da
         * görüntünün [minScale]'den fazla kırpılması gerekiyorsa null.
         */
        fun forFrame(info: CameraInfo, r: TotalCaptureResult?, w: Int, h: Int, minScale: Float): Distortion? {
            val k = r?.get(CaptureResult.LENS_DISTORTION)?.takeIf { it.size >= 5 } ?: info.distortion ?: return null
            if (k.all { abs(it) < 1e-6f }) return null
            val (cx, cy, nx, ny) = geometry(info, r, w, h)
            val probe = Distortion(k.copyOf(5), cx, cy, nx, ny, 1f)

            // Kenarların hepsi girdinin içine düşen en büyük ölçek (kara köşe kalmasın)
            fun fits(s: Float): Boolean {
                val n = 32
                for (i in 0..n) {
                    val t = i.toFloat() / n
                    val pts = arrayOf(
                        Pair(t * (w - 1), 0f), Pair(t * (w - 1), (h - 1).toFloat()),
                        Pair(0f, t * (h - 1)), Pair((w - 1).toFloat(), t * (h - 1)),
                    )
                    for ((px, py) in pts) {
                        val (x, y) = probe.map(px, py, s)
                        if (x.isNaN() || y.isNaN() || x < 0f || y < 0f || x > w - 1 || y > h - 1) return false
                    }
                }
                return true
            }
            if (!fits(minScale)) {
                Log.w(TAG, "Bozulma katsayıları şüpheli, düzeltme yapılmadı: ${k.joinToString()}")
                return null
            }
            var lo = minScale; var hi = 1.25f
            if (fits(hi)) lo = hi
            repeat(20) {
                val mid = (lo + hi) / 2f
                if (fits(mid)) lo = mid else hi = mid
            }
            Log.i(TAG, "Bozulma düzeltmesi: k=${k.joinToString()}, merkez ($cx, $cy), ölçek $lo")
            return Distortion(k.copyOf(5), cx, cy, nx, ny, lo)
        }
    }
}

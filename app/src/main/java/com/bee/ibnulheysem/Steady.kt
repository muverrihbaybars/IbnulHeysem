package com.bee.ibnulheysem

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.sqrt

/**
 * Astro (v0.11): jiroskopla sehpa algılama ve kare başına sarsıntı ölçümü.
 * Örnekler (zaman damgası SensorEvent.timestamp = elapsedRealtimeNanos; kameranın REALTIME zaman
 * damgasıyla aynı saat) halka tamponda tutulur.
 *  - [shakeRate]: son pencerede açısal hızın ortalamadan sapması (rad/sn). Sehpada ~0,001, elde 0,005–0,05.
 *  - [shakePx]: bir pozlama boyunca görüntünün sarsıntıyla ne kadar oynadığı (sensör pikseli). Açı,
 *    hızlar toplanarak bulunur; doğrusal eğilim (jiroskop sapması, Dünya'nın dönmesi) çıkarılır, geriye
 *    kalan oynamanın genişliği odak uzaklığıyla (piksel) çarpılır. Uzun pozlamada jiroskop sapması
 *    açıyı kaydırır; doğrusal eğilimi çıkarmak bunu büyük ölçüde siler, darbeleri ve titreşimi bırakır.
 */
class Steady(context: Context) : SensorEventListener {
    private val sm = context.getSystemService(SensorManager::class.java)
    private val gyro: Sensor? = sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    val available get() = gyro != null

    private val N = 8192                      // ~40 sn (200 Hz'e kadar)
    private val ts = LongArray(N)
    private val wx = FloatArray(N); private val wy = FloatArray(N); private val wz = FloatArray(N)
    private var head = 0                      // yazılacak yer
    private var count = 0
    private var running = false

    @Synchronized fun start() {
        if (running || gyro == null) return
        running = true
        count = 0; head = 0
        sm.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME)
    }

    @Synchronized fun stop() {
        if (!running) return
        running = false
        sm.unregisterListener(this)
    }

    @Synchronized override fun onSensorChanged(e: SensorEvent) {
        ts[head] = e.timestamp
        wx[head] = e.values[0]; wy[head] = e.values[1]; wz[head] = e.values[2]
        head = (head + 1) % N
        if (count < N) count++
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    /** [t0, t1] aralığındaki örneklerin indeksleri (eskiden yeniye). */
    private fun range(t0: Long, t1: Long): IntArray {
        val out = ArrayList<Int>()
        for (k in 0 until count) {
            val i = (head - count + k + N) % N
            if (ts[i] in t0..t1) out.add(i)
        }
        return out.toIntArray()
    }

    /** Son [windowNs] içinde açısal hızın ortalamadan sapması (rad/sn); yeterli örnek yoksa null. */
    @Synchronized fun shakeRate(now: Long, windowNs: Long = 1_000_000_000L): Float? {
        if (!running) return null
        val idx = range(now - windowNs, now)
        if (idx.size < 10) return null
        var mx = 0.0; var my = 0.0; var mz = 0.0
        for (i in idx) { mx += wx[i]; my += wy[i]; mz += wz[i] }
        mx /= idx.size; my /= idx.size; mz /= idx.size
        var v = 0.0
        for (i in idx) {
            val a = wx[i] - mx; val b = wy[i] - my; val c = wz[i] - mz
            v += a * a + b * b + c * c
        }
        return sqrt(v / idx.size).toFloat()
    }

    /**
     * [t0, t1] pozlaması boyunca sarsıntı (sensör pikseli). [focalPx]: odak uzaklığı (piksel),
     * [radiusPx]: dönme ekseni (z) için görüntü merkezinden köşeye uzaklık. Örnek azsa null.
     */
    @Synchronized fun shakePx(t0: Long, t1: Long, focalPx: Float, radiusPx: Float): Float? {
        if (!running || t1 <= t0) return null
        val idx = range(t0, t1)
        val dur = (t1 - t0) / 1e9
        if (idx.size < maxOf(5, (dur * 20).toInt())) return null
        // Açı (rad): hızların zamanla toplamı
        val n = idx.size
        val ax = DoubleArray(n); val ay = DoubleArray(n); val az = DoubleArray(n); val tt = DoubleArray(n)
        for (k in 1 until n) {
            val i = idx[k]; val j = idx[k - 1]
            val dt = (ts[i] - ts[j]) / 1e9
            ax[k] = ax[k - 1] + 0.5 * (wx[i] + wx[j]) * dt
            ay[k] = ay[k - 1] + 0.5 * (wy[i] + wy[j]) * dt
            az[k] = az[k - 1] + 0.5 * (wz[i] + wz[j]) * dt
            tt[k] = (ts[i] - ts[idx[0]]) / 1e9
        }
        fun extent(a: DoubleArray): Double {
            // doğrusal eğilimi çıkar, kalanın en büyüğü - en küçüğü
            val mt = tt.average(); val ma = a.average()
            var cov = 0.0; var vt = 0.0
            for (k in 0 until n) { cov += (tt[k] - mt) * (a[k] - ma); vt += (tt[k] - mt) * (tt[k] - mt) }
            val slope = if (vt > 0) cov / vt else 0.0
            var lo = Double.MAX_VALUE; var hi = -Double.MAX_VALUE
            for (k in 0 until n) {
                val r = a[k] - ma - slope * (tt[k] - mt)
                if (r < lo) lo = r
                if (r > hi) hi = r
            }
            return hi - lo
        }
        val ex = extent(ax) * focalPx; val ey = extent(ay) * focalPx; val ez = extent(az) * radiusPx
        return sqrt(ex * ex + ey * ey + ez * ez).toFloat()
    }
}

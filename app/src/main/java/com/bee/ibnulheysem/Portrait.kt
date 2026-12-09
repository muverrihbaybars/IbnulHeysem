package com.bee.ibnulheysem

import android.graphics.Bitmap
import kotlin.math.exp
import kotlin.math.ln

/**
 * Portre modu (v0.13): odak taramasından derinlik.
 *
 * Telefonda derinlik algılayıcısı ya da ikinci kamera görüntüsü yok; derinlik, lensin bulanıklığından
 * çıkarılır. Halka tampondaki HDR+ kareleri özneye odaklıdır (S). Deklanşörden sonra iki kare daha
 * çekilir: yakına (N, öznenin iki katı diyoptri) ve sonsuza (F) odaklı. Bir noktanın bulanıklığı,
 * odak konumuyla noktanın uzaklığı arasındaki farkla (diyoptri) doğru orantılıdır; Gauss bulanıklıkta
 * bir frekans bandının enerjisinin logaritması odak konumuna göre parabol çizer, tepesi noktanın
 * uzaklığıdır. Üç karenin blok enerjisinden (pt_energy) parabolün tepesi bulunur ([estimate]).
 *
 * Dokusuz yerlerde (gök, düz duvar, ten) enerji yoktur, uzaklık ölçülemez. Bu bloklar renk kılavuzlu
 * yayılmayla doldurulur ([fill]): değer yalnız rengi benzer komşulardan, yol boyunca gelir (uzaktaki
 * aynı renkli yer sızmaz). Bulanıklık dokusuz yerde zaten görünmez; önemli olan kenarlarıdır.
 *
 * Sonra (GPU): blok derinliği her pikselin kendi rengiyle tam çözünürlüğe büyütülür (pt_coc, pt_comp),
 * derinliğe göre disk bulanıklığı çeyrek çözünürlükte yapılır (pt_bokeh) ve net görüntüyle birleştirilir.
 *
 * Sentetik sınama (sahne: 1 m'de özne (saç, az dokulu yüz, kumaş), 6,7 m'de dokulu arka plan ve ışık
 * noktaları, 2,2 m'de direk, sonsuzda gök, dokusuz duvar; ISO 400 gürültüsü; odak kareleri 2–3 px
 * kaymış): güvenilir blok %64, ortalama hata 0,11 D (doldurulmuş 0,14 D); özne içi değişim 0,1/255,
 * arka plan ayrıntısı %10'a iniyor; kenarda özne renginin arka plana taşması (R-G) 17,7 → 5,5.
 * Odak kareleri simetrik olmalı (N - S = S - F): 3 D / 0 D'de özne 1,39 D ölçüldü (fazla), 1,5 / 0'da 0,82.
 */
object Portrait {
    /** Blok kenarı (gri piksel = 2 sensör pikseli). Pencere 2 blok kenarı. */
    const val BLOCK = 8

    // Derinlik tahmini
    const val FLOOR = 0.25f           // gürültü düzeltmeli enerjinin tabanı (gürültü enerjisinin payı)
    const val CONF0 = 1f              // güven: kareler arası enerji farkı / gürültü enerjisi: 1 → 6 arası 0 → 1
    const val CONF1 = 6f

    // Doldurma: Σ c (d - t)² + ε Σ (d - p)² + λ Σ w (d_i - d_j)²
    const val LAMBDA = 4f
    const val EPS = 0.01f             // bağlantısız bölge uzak arka plana (p) gider
    const val SIGMA = 0.05f           // komşu blok renk benzerliği (sRGB)
    const val ITERS_COARSE = 60
    const val ITERS_FINE = 30

    // Büyütme ve bulanıklık
    const val JBU_SIGMA_S = 0.6f      // blok
    const val JBU_SIGMA_R = 0.08f     // sRGB
    const val TOL = 0.3f              // odak düzleminden bu kadar (odak diyoptrisinin payı) yakın/uzak net kalır
    const val REL_MAX = 1.5f          // en büyük yarıçap: sonsuzdaki arka planın bu katı (ön plan için)
    const val BLUR = 0.012f           // sonsuzdaki arka planın bulanıklık yarıçapı: görüntü genişliğinin payı (1x)
    const val BLUR_ZOOM = 1.5f        // 2x çekimde çarpan (dar açıda arka plan daha bulanık)
    const val BOOST = 8f              // kırpılmış parlak noktaların bulanıklıkta güçlendirilmesi (ışık daireleri)
    const val Z_TOL = 0.15f           // çeyrek pikselde aynı derinlik sayılan fark (odak diyoptrisinin payı)
    const val SHARP0 = 1f             // tam çözünürlük yarıçapı: 1 px'e kadar net, 3 px'ten sonra tam bulanık
    const val SHARP1 = 3f
    const val TAPS = 128              // disk bulanıklığında örnek (çeyrek çözünürlük, altın açı sarmalı)
    const val TAPS2 = 24              // ikinci geçiş (örnek grenini yumuşatma)
    const val SCALE2 = 0.3f           // ikinci geçişin yarıçapı (birincinin payı)

    // Odak kareleri
    const val SETTLE_FRAMES = 3       // her odak konumunda çekilen kare (lens oturana dek); en son durağan olan alınır
    const val FAR_SUBJECT = 0.5f      // özne bundan uzaksa (diyoptri; 2 m) bulanıklık orantılı azaltılır
    const val MIN_SUBJECT = 0.15f     // bundan uzak (6,7 m): portre yapılmaz
    const val FOCUS_TIMEOUT_MS = 2500L

    /** Odak taramasının planı: özne (halka referansı), yakın ve uzak odak (diyoptri). */
    class Plan(val subject: Float, val near: Float, val far: Float)

    /** Özneye göre yakın ve uzak odak: simetrik (N - S = S - F), uzak sonsuz. */
    fun plan(subject: Float, minFocus: Float): Plan? {
        if (subject < MIN_SUBJECT || minFocus <= 0f) return null
        val near = minOf(2f * subject, minFocus)
        if (near - subject < 0.1f) return null
        return Plan(subject, near, 0f)
    }

    private fun smoothstep(a: Float, b: Float, x: Float): Float {
        val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /**
     * Blok enerjilerinden derinlik ve güven. [e*]: blok başına (enerji, gürültü enerjisi). [x*]: karelerin
     * gerçek odak konumu (diyoptri, çekim sonucundan). [est] ve [conf]'a yazar.
     */
    fun estimate(eS: FloatArray, eN: FloatArray, eF: FloatArray, xS: Float, xN: Float, xF: Float,
                 bw: Int, bh: Int, est: FloatArray, conf: FloatArray) {
        // Sıralı: x1 < x2 < x3 (uzak, özne, yakın)
        val x1 = xF.toDouble(); val x2 = xS.toDouble(); val x3 = xN.toDouble()
        val den = (x1 - x2) * (x1 - x3) * (x2 - x3)
        val lo = maxOf(0.0, x1 - 0.5 * (x2 - x1))
        val hi = x3 + 0.5 * (x3 - x2)
        val xs = doubleArrayOf(x1, x2, x3)
        for (i in 0 until bw * bh) {
            val nz = maxOf(eS[2 * i + 1], 1e-12f).toDouble()
            val c1 = maxOf(eF[2 * i] - nz, FLOOR * nz)
            val c2 = maxOf(eS[2 * i] - nz, FLOOR * nz)
            val c3 = maxOf(eN[2 * i] - nz, FLOOR * nz)
            val y1 = ln(c1); val y2 = ln(c2); val y3 = ln(c3)
            val spread = (maxOf(c1, c2, c3) - minOf(c1, c2, c3)) / nz
            conf[i] = smoothstep(CONF0, CONF1, spread.toFloat())
            val a = (x3 * (y2 - y1) + x2 * (y1 - y3) + x1 * (y3 - y2)) / den
            val b = (x3 * x3 * (y1 - y2) + x2 * x2 * (y3 - y1) + x1 * x1 * (y2 - y3)) / den
            val v = if (a < 0) -b / (2 * a) else xs[if (y1 >= y2 && y1 >= y3) 0 else if (y2 >= y3) 1 else 2]
            est[i] = (if (v.isNaN()) x2 else v).coerceIn(lo, hi).toFloat()
        }
        // Kenar blokları: pencere görüntü dışına taşar (odak karelerinde kaydırmayla daha da), güvenilmez
        for (x in 0 until bw) { conf[x] = 0f; conf[(bh - 1) * bw + x] = 0f }
        for (y in 0 until bh) { conf[y * bw] = 0f; conf[y * bw + bw - 1] = 0f }
    }

    /** Komşu ağırlıkları: (0,1), (1,0), (1,1), (1,-1) yönlerinde; köşegen 1/√2. */
    private val OFF_Y = intArrayOf(0, 1, 1, 1)
    private val OFF_X = intArrayOf(1, 0, 1, -1)
    private val OFF_K = floatArrayOf(1f, 1f, 0.7071f, 0.7071f)

    /**
     * Renk kılavuzlu yayılma: güvenilir blokların değeri rengi benzer komşular üzerinden dokusuz
     * bloklara geçer. Kaba ızgaradan başlanır (blok sayısı yarıya inerek), her katmanda kırmızı-siyah
     * Gauss-Seidel. [guide]: blok başına sRGB (r, g, b, -). Güvenilir blok hiç yoksa null.
     */
    fun fill(est: FloatArray, conf: FloatArray, guide: FloatArray, bw: Int, bh: Int): FloatArray? {
        var csum = 0.0
        for (c in conf) csum += c
        if (csum < 1e-6) return null
        // Öncül: güvenilir blokların %10'luk dilimi (uzak arka plan)
        val ok = est.indices.filter { conf[it] > 0.5f }.map { est[it] }.sorted()
        val prior = if (ok.isNotEmpty()) ok[(ok.size * 0.1).toInt().coerceAtMost(ok.size - 1)] else est.sorted()[est.size / 2]

        // Piramit
        val levels = ArrayList<Level>()
        levels.add(Level(bw, bh, conf.copyOf(), est.copyOf(), FloatArray(bw * bh * 3) { guide[(it / 3) * 4 + it % 3] }))
        while (minOf(levels.last().w, levels.last().h) > 8) {
            val l = levels.last()
            val w = (l.w + 1) / 2; val h = (l.h + 1) / 2
            val c = FloatArray(w * h); val t = FloatArray(w * h); val g = FloatArray(w * h * 3)
            for (y in 0 until h) for (x in 0 until w) {
                var cs = 0f; var ts = 0f
                for (j in 0..1) for (i in 0..1) {
                    val yy = y * 2 + j; val xx = x * 2 + i
                    // Kenar: eksik hücrenin c'si 0, rengi kenardaki hücreninki
                    val yc = minOf(yy, l.h - 1); val xc = minOf(xx, l.w - 1)
                    val k = yc * l.w + xc
                    if (yy < l.h && xx < l.w) { cs += l.c[k]; ts += l.c[k] * l.t[k] }
                    for (ch in 0..2) g[(y * w + x) * 3 + ch] += l.g[k * 3 + ch] * 0.25f
                }
                c[y * w + x] = cs
                t[y * w + x] = if (cs > 1e-9f) ts / cs else 0f
            }
            levels.add(Level(w, h, c, t, g))
        }

        var d: FloatArray? = null
        var dw = 0
        for (li in levels.indices.reversed()) {
            val l = levels[li]
            val cur = FloatArray(l.w * l.h)
            if (d == null) cur.fill(prior) else {
                for (y in 0 until l.h) for (x in 0 until l.w) cur[y * l.w + x] = d[(y / 2) * dw + x / 2]
            }
            val scale = Math.pow(4.0, li.toDouble()).toFloat()
            gaussSeidel(cur, l, scale, prior, if (li > 0) ITERS_COARSE else ITERS_FINE)
            d = cur; dw = l.w
        }
        return d
    }

    /** Doldurma piramidinin bir katmanı: güven (toplam), güven ağırlıklı tahmin, renk (r, g, b). */
    private class Level(val w: Int, val h: Int, val c: FloatArray, val t: FloatArray, val g: FloatArray)

    private fun gaussSeidel(d: FloatArray, l: Level, scale: Float, prior: Float, iters: Int) {
        val w = l.w; val h = l.h
        // Ağırlıklar: her hücre için 4 yön (ileri); geri yön komşunun ileri ağırlığıdır
        val k = 1f / (2f * SIGMA * SIGMA)
        val wt = FloatArray(w * h * 4)
        for (y in 0 until h) for (x in 0 until w) {
            val p = y * w + x
            for (o in 0..3) {
                val yy = y + OFF_Y[o]; val xx = x + OFF_X[o]
                if (yy >= h || xx < 0 || xx >= w) continue
                val q = yy * w + xx
                var s = 0f
                for (ch in 0..2) { val dd = l.g[p * 3 + ch] - l.g[q * 3 + ch]; s += dd * dd }
                wt[p * 4 + o] = OFF_K[o] * exp(-s * k)
            }
        }
        repeat(iters) {
            for (color in 0..1) {
                for (y in 0 until h) {
                    var x = (y + color) and 1
                    while (x < w) {
                        val p = y * w + x
                        var s = 0f; var n = 0f
                        for (o in 0..3) {
                            // ileri komşu
                            val yy = y + OFF_Y[o]; val xx = x + OFF_X[o]
                            if (yy < h && xx >= 0 && xx < w) { val a = wt[p * 4 + o]; s += a * d[yy * w + xx]; n += a }
                            // geri komşu
                            val y2 = y - OFF_Y[o]; val x2 = x - OFF_X[o]
                            if (y2 >= 0 && x2 >= 0 && x2 < w) { val q = y2 * w + x2; val a = wt[q * 4 + o]; s += a * d[q]; n += a }
                        }
                        val c = l.c[p] / scale
                        d[p] = (c * l.t[p] + EPS * prior + LAMBDA * s) / (c + EPS + LAMBDA * n)
                        x += 2
                    }
                }
            }
        }
    }

    /**
     * Derinlik haritası (deneme için İndirilenler'e kaydedilir): solda ölçülen (güvensiz bloklar koyu
     * kırmızı), ortada doldurulmuş, sağda güven. Yakın: açık. Döndürülmüş (fotoğrafla aynı yönde).
     */
    fun debugBitmap(est: FloatArray, conf: FloatArray, filled: FloatArray, bw: Int, bh: Int, top: Float, rotation: Int): Bitmap {
        val s = 3
        val panelW = bw * s; val panelH = bh * s
        val px = IntArray(panelW * 3 * panelH)
        fun gray(v: Float): Int { val g = (v / top * 255f).toInt().coerceIn(0, 255); return (0xFF shl 24) or (g shl 16) or (g shl 8) or g }
        for (y in 0 until panelH) for (x in 0 until panelW) {
            val i = (y / s) * bw + x / s
            val row = y * panelW * 3
            px[row + x] = if (conf[i] > 0.5f) gray(est[i]) else 0xFF400000.toInt()
            px[row + panelW + x] = gray(filled[i])
            val c = (conf[i] * 255f).toInt().coerceIn(0, 255)
            px[row + 2 * panelW + x] = (0xFF shl 24) or (c shl 8) or (c / 2)
        }
        val bmp = Bitmap.createBitmap(px, panelW * 3, panelH, Bitmap.Config.ARGB_8888)
        if (rotation == 0) return bmp
        val m = android.graphics.Matrix().apply { postRotate(rotation.toFloat()) }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, false).also { if (it !== bmp) bmp.recycle() }
    }

    /** Özet için: güvenilir blok payı (%). */
    fun confidentPercent(conf: FloatArray): Int = if (conf.isEmpty()) 0 else (100f * conf.count { it > 0.5f } / conf.size).toInt()
}

package com.bee.ibnulheysem

import android.content.Context
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLES31
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.pow

/** Halka tampondan ya da gece çekiminden alınmış tek bir RAW kare ve onun çekim sonucu. */
class RawFrame(val image: Image, val result: TotalCaptureResult)

/** Çok kareli bir çekim: HDR+ (halka tampon) ya da Gece (art arda manuel pozlama). */
abstract class Shot(
    val info: CameraInfo,
    val rotation: Int,
    val baseName: String,
    val saveDng: Boolean,
    val startMs: Long,
    /** 1: normal; 2: 2x yakınlaştırma (sensörün ortadaki çeyreği; HDR+'da süper çözünürlük). */
    val zoom: Int = 1,
) {
    /** İşlemede seçilen referans karenin çekim sonucu (EXIF ve DNG için). */
    @Volatile var refResult: TotalCaptureResult? = null
    /** Birleştirilen kare sayısı. */
    @Volatile var mergedCount = 0
    /** İşlemede olağan dışı bir durum (ör. GPU belleği doldu, daha az kareyle devam edildi). */
    @Volatile var note: String? = null
    /** Bitirmede lens bozulması düzeltildi. */
    @Volatile var distortionFixed = false
    /** Bitirmede yanal renk sapması düzeltildi: "ölçüldü" ya da "önceki çekimden" (null: düzeltilmedi). */
    @Volatile var caFixed: String? = null
    /** Bitirmede mor saçak bastırıldı (etkilenen dörtlü sayısı; 0: bastırılmadı). */
    @Volatile var fringeFixed = 0
    /** 2x çekim süper çözünürlükle birleştirildi (değilse kırpılıp büyütüldü). */
    @Volatile var superRes = false
    /** Deneme menüsündeki adım seçimi (v0.12), çekim anındaki hâli. */
    val steps: Steps = Steps.snapshot()
    abstract val label: String
    /** Görüntüleri bırakır (kamera kapanırken). */
    abstract fun releaseImages()
}

/**
 * Bir HDR+ çekimi. Son kare referanstır. Sahnede kırpılan parlak bölge varsa kamera ayrıca bir
 * koyu kare ([darkExpected]) çeker; o kare [offerDark] ile gelir.
 */
class HdrJob(
    val frames: List<RawFrame>,
    info: CameraInfo,
    rotation: Int,
    baseName: String,
    saveDng: Boolean,
    val evBiasStops: Float,
    startMs: Long,
    zoom: Int = 1,
) : Shot(info, rotation, baseName, saveDng, startMs, zoom) {
    private val lock = Object()
    private var released = false
    override val label get() = (if (portrait != null) "Portre" else "HDR+") + if (zoom == 2) " 2x" else ""

    // Portre (v0.13): deklanşörden sonra yakına ve sonsuza odaklı RAW kareler (konum 0: yakın, 1: uzak)
    /** Odak taraması planı (null: portre değil). Kamera iş parçacığında, iş gönderilmeden önce verilir. */
    @Volatile var portrait: Portrait.Plan? = null
    /** Özet satırı için portre sonucu ("özne 1,2 m · derinlik %64 ölçüldü" ya da neden yapılamadığı). */
    @Volatile var portraitNote: String? = null
    /** Portre bulanıklığı uygulandı. */
    @Volatile var portraitDone = false
    private val focusKept = arrayOfNulls<RawFrame>(2)
    private val focusStill = BooleanArray(2)
    private val focusSeen = IntArray(2)
    private val focusExpected = IntArray(2)
    private var focusClosed = false
    @Volatile var focusFailed = false

    /** Kamera iş parçacığından: odak kareleri istendi. */
    fun expectFocus(perPosition: Int) = synchronized(lock) { focusExpected[0] = perPosition; focusExpected[1] = perPosition }

    /**
     * Kamera iş parçacığından: bir odak karesi. Konum başına en son durağan (LENS_STATE) kare tutulur, diğerleri
     * kapatılır. İş kapandıysa false (görüntüyü çağıran kapatır).
     */
    fun offerFocus(pos: Int, f: RawFrame): Boolean = synchronized(lock) {
        if (focusClosed) false else keepFocus(pos, f)
    }

    private fun keepFocus(pos: Int, f: RawFrame): Boolean {
        val still = f.result.get(CaptureResult.LENS_STATE) == CaptureResult.LENS_STATE_STATIONARY
        val old = focusKept[pos]
        if (old == null || still || !focusStill[pos]) {
            if (old != null) try { old.image.close() } catch (_: Exception) {}
            focusKept[pos] = f
            focusStill[pos] = still
        } else {
            try { f.image.close() } catch (_: Exception) {}
        }
        focusSeen[pos]++
        return true
    }

    /** Kamera iş parçacığından: bir odak karesi alınamadı. */
    fun focusMissed(pos: Int) = synchronized(lock) { focusSeen[pos]++ }

    /**
     * GPU iş parçacığından: odak karelerini en çok [timeoutMs] bekler; ikisi de geldiyse (yakın, uzak) döner,
     * görüntülerin sahipliği çağırana geçer. Gelmeyen varsa null (gelenler kapatılır).
     */
    fun awaitFocus(timeoutMs: Long): Pair<RawFrame, RawFrame>? {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            synchronized(lock) {
                val done = focusExpected[0] > 0 && focusSeen[0] >= focusExpected[0] && focusSeen[1] >= focusExpected[1]
                if (done || focusFailed || focusClosed || SystemClock.elapsedRealtime() >= end) {
                    val n = focusKept[0]; val f = focusKept[1]
                    focusKept[0] = null; focusKept[1] = null
                    focusClosed = true
                    if (n != null && f != null) return Pair(n, f)
                    n?.let { try { it.image.close() } catch (_: Exception) {} }
                    f?.let { try { it.image.close() } catch (_: Exception) {} }
                    return null
                }
            }
            Thread.sleep(20)
        }
    }

    /** Odak karelerinin kabulünü kapatır, tutulanları bırakır. */
    fun closeFocus() = synchronized(lock) {
        focusClosed = true
        for (i in 0..1) {
            focusKept[i]?.let { try { it.image.close() } catch (_: Exception) {} }
            focusKept[i] = null
        }
    }

    // Koyu kare (parlak bölge kurtarma)
    @Volatile var darkExpected = false
    @Volatile var darkFailed = false
    /** Koyu kare birleştirmeye girdi. */
    @Volatile var darkUsed = false
    private val darkQueue = java.util.concurrent.LinkedBlockingQueue<RawFrame>()
    private var darkClosed = false

    /** Kamera iş parçacığından: koyu kareyi işlemciye verir. İş kapandıysa false (görüntüyü çağıran kapatır). */
    fun offerDark(f: RawFrame): Boolean = synchronized(lock) { if (darkClosed) false else darkQueue.offer(f) }

    /** GPU iş parçacığından: koyu kareyi en çok [timeoutMs] bekler. */
    fun awaitDark(timeoutMs: Long): RawFrame? {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (!darkFailed && !synchronized(lock) { darkClosed }) {
            val left = end - SystemClock.elapsedRealtime()
            if (left <= 0) return null
            darkQueue.poll(minOf(left, 50L), java.util.concurrent.TimeUnit.MILLISECONDS)?.let { return it }
        }
        return darkQueue.poll()
    }

    /** Koyu kare kabulünü kapatır, bekleyeni bırakır. */
    fun closeDark() {
        synchronized(lock) { darkClosed = true }
        while (true) { val f = darkQueue.poll() ?: break; try { f.image.close() } catch (_: Exception) {} }
    }

    /** Görüntü verisini kilit altında kullanır. Görüntüler zaten bırakıldıysa false döner. */
    fun <T> withImages(block: () -> T): T? = synchronized(lock) { if (released) null else block() }

    override fun releaseImages() = synchronized(lock) {
        if (!released) {
            frames.forEach { try { it.image.close() } catch (_: Exception) {} }
            released = true
        }
    }

    /** Kamera kapanırken: halka kareleri ve koyu kare. */
    fun releaseAll() {
        releaseImages()
        closeDark()
        closeFocus()
    }
}

/**
 * Gece çekimi (ya da makroda art arda çekim, [night] = false). Kareler kamera tarafından geldikçe
 * [queue]'ya konur; GPU iş parçacığı her kareyi gelir gelmez kopyalayıp kamera tamponunu geri verir.
 */
class NightJob(
    info: CameraInfo,
    rotation: Int,
    baseName: String,
    saveDng: Boolean,
    val expected: Int,
    val extraGain: Float,
    val timeoutMs: Long,
    startMs: Long,
    val night: Boolean = true,
    zoom: Int = 1,
    /** Astro (v0.8): sehpada uzun pozlamalı kareler; sıcak piksel haritası ve gökyüzü hareket modeli. */
    val astro: Boolean = false,
) : Shot(info, rotation, baseName, saveDng, startMs, zoom) {
    val queue = java.util.concurrent.LinkedBlockingQueue<RawFrame>()
    val failed = java.util.concurrent.atomic.AtomicInteger(0)
    /** Kamera bütün istekleri bitirdi (başarılı ya da değil). */
    @Volatile var captureEnded = false
    /** Astro (v0.11): karenin pozlaması boyunca jiroskopla ölçülen sarsıntı (sensör pikseli; ölçülemezse null). */
    @Volatile var shake: ((TotalCaptureResult) -> Float?)? = null
    /** Sarsıntı yüzünden atılan kare sayısı ve kare başına ölçülen değerler (günlük için). */
    val shaken = java.util.concurrent.atomic.AtomicInteger(0)
    val shakeValues = java.util.Collections.synchronizedList(ArrayList<Float>())
    private val lock = Object()
    private var cancelled = false
    override val label get() = (if (astro) "Astro" else if (night) "Gece" else "${info.kind.label} HDR+") + if (zoom == 2) " 2x" else ""

    val isCancelled get() = synchronized(lock) { cancelled }

    /** Kare kilit altında kullanılır; çekim iptal edildiyse null. */
    fun <T> ifActive(block: () -> T): T? = synchronized(lock) { if (cancelled) null else block() }

    fun drain() {
        while (true) {
            val f = queue.poll() ?: break
            try { f.image.close() } catch (_: Exception) {}
        }
    }

    override fun releaseImages() {
        synchronized(lock) { cancelled = true }
        drain()
    }
}

class HdrOutput(val bitmap: Bitmap, val dng: ByteBuffer?, val rawWidth: Int, val rawHeight: Int, val frameCount: Int,
                /** Portre: derinlik haritası (deneme için İndirilenler'e kaydedilir). */
                val depthMap: Bitmap? = null)

interface HdrCallback {
    /** Kareler GPU'ya kopyalandı, görüntüler bırakıldı. GPU iş parçacığında çağrılır. */
    fun onUploaded(job: Shot)
    /** Gece çekiminde her kare GPU'ya alındıkça. GPU iş parçacığında çağrılır. */
    fun onFrame(job: Shot, received: Int, expected: Int) {}
    /** GPU iş parçacığında çağrılır. */
    fun onDone(job: Shot, output: HdrOutput?, error: Throwable?)
}

/**
 * HDR+ benzeri çok kareli birleştirme. Bütün ağır iş telefonun GPU'sunda (OpenGL ES 3.1 compute).
 * Algoritma: gri piramit → karo hizalama (4 katman) → piksel düzeyinde sağlam birleştirme →
 * gölgeleme/beyaz denge → demozaik → renk matrisi → ton → keskinleştirme.
 */
class HdrProcessor(private val context: Context) {

    companion object {
        private const val TAG = "IbnulHeysem"

        // Hizalama: en ince (0) → en kaba (3)
        private val TILE = intArrayOf(16, 16, 16, 8)
        private val RADIUS = intArrayOf(2, 4, 4, 4)
        private val FACTOR = intArrayOf(1, 2, 4, 4)

        // Birleştirme: fark/gürültü oranı bu aralıkta tam ağırlıktan sıfıra iner
        private const val THRESH_LO = 1.5f
        private const val THRESH_HI = 3.5f

        // Gece modu Wiener birleştirme gücü. Sentetik sınamada (12 kare, ISO 800):
        // 4 → gürültü 2,4 kat az; 8 → 2,95 kat, hayalet yok; 16 → 3,4 kat, hareketli nesnede hafif iz.
        const val WIENER_K = 8f

        // Gece: kareler geldikçe birleştirilir, hepsi birden GPU'da tutulmaz (kare ~25 MB, işleme ~100 MB).
        // İlk NIGHT_CANDIDATES kare içinden en neti referans olur; sonra her kare gelir gelmez birleştirilip silinir.
        // NIGHT_RESIDENT: birleştirilmeyi bekleyen en çok kare (kamera tamponlarını boşaltmak için).
        private const val NIGHT_CANDIDATES = 4
        private const val NIGHT_RESIDENT = 4

        // Bitirme (v0.5'te Bee'nin çekimleriyle ayarlanacak). Lense göre değişenler (keskinlik,
        // kontrast, doygunluk, ton eşleme gölge açma, gece kare süresi) LensProfile.kt'de.
        const val BASE_GAIN = 1.15f
        const val SHOULDER = 0.6f

        // Lens bozulma düzeltmesi: köşeler çerçeve dışına taşarsa görüntü en çok bu kadar kırpılır
        // (fazlası gerekiyorsa katsayılar şüpheli sayılır, düzeltme yapılmaz).
        const val DISTORT_MIN_SCALE = 0.85f

        // Sıcak piksel temizliği: aynı renkteki 8 komşunun en büyüğünün HOT_RATIO katı + HOT_FLOOR'dan
        // parlak piksel, 4 yakın komşusunun ortalamasıyla değiştirilir (birim: beyaz seviye = 1).
        const val HOT_RATIO = 1.5f
        const val HOT_FLOOR = 0.004f

        // Parlak bölge kurtarma (v0.4): birleştirilmiş değer bu aralıkta (beyaz = 1) koyu kareye geçer
        const val HDR_CLIP_LO = 0.85f
        const val HDR_CLIP_HI = 0.97f
        /** Koyu kare en çok bu kadar beklenir; gelmezse onsuz devam edilir. */
        const val DARK_TIMEOUT_MS = 1500L

        // Yerel ton eşleme (v0.4): üç sanal pozlamanın Laplace piramidinde birleştirilmesi (Mertens).
        // Kısa pozlama parlak bölgeleri, uzun pozlama gölgeleri taşır; orta tonlar az değişir.
        const val LTM_SHORT = 0.25f        // kısa pozlama çarpanı (-2 EV; 1/8'de pencere grileşti, kenarda hale arttı)
        // Uzun pozlama çarpanı lense göre (LensProfile.ltmLong, ana kamerada 4 = gölgeler en çok +2 EV;
        // gecede ltmLongNight = 2: gölgedeki gürültü fazla açılmasın)
        const val LTM_SIGMA = 0.2f         // iyi pozlanmışlık genişliği
        const val LTM_STRENGTH = 1f        // 0: kapalı, 1: tam
        const val LTM_LEVELS = 6           // piramit katmanı (en kaba ~1/32; fazlası pencere kenarında hale)

        // Uzaysal gürültü azaltma (v0.6): birleştirilmiş Bayer verisinde, sıcak piksel temizliğinden sonra.
        // Beklenen gürültü sensörün gürültü profilinden ve birleştirilen kare sayısından hesaplanır.
        // Sentetik sınama (ISO 800; 8 kare, gece 6 kare, tek kare): düz yüzeyde parlaklık gürültüsü 3 kat,
        // renk gürültüsü 11 kat az; %10 karşıtlıklı desen 8 karede tam, tek karede %80–86 korunuyor.
        const val DN_LUMA_H = 1.0f         // parlaklık süzme gücü (lense göre LensProfile.denoise ile çarpılır)
        const val DN_RADIUS = 3            // benzerlik arama yarıçapı (dörtlü; 2 → %40 hızlı, ~%10 az temizlik)
        const val DN_KEEP = 0.25f          // parlaklık gürültüsünün geri bırakılan payı (0: pürüzsüz, "plastik")
        const val DN_CHROMA = 1.0f         // renk benzerliği eşiği; düşük: ince renk ayrıntısı korunur
        const val DN_CHROMA_STEP = 3       // renk süzgecinde örnekler arası (dörtlü); 9x9 örnek, ±12 dörtlü
        const val DN_GUIDE = 2f            // renk süzgecinde parlaklık kenarı eşiği (renk taşmasın)
        /** Wiener birleştirmede piksel başına ağırlık yok; etkin kare sayısı ≈ bu pay × kare sayısı. */
        const val DN_WIENER_EFF = 0.7f

        // Süper çözünürlük (v0.7, 2x yakınlaştırmada HDR+). Sensörün ortadaki çeyreği, iki kat sık bir
        // Bayer ızgarasına birleştirilir: el titremesi her karede örnekleri başka bir piksel altı konuma
        // düşürdüğü için kareler tek karenin yakalayamadığı ayrıntıyı doldurur.
        // Sentetik sınama (8 kare, ±8 px titreme, ±0,1° dönme, ISO 200 ve 800): dijital zooma göre
        // +4,4…+5,2 dB; 0,33 devir/piksel desende karşıtlık 0,10 → 0,52, 0,42'de 0 → 0,32;
        // hareketli nesnede iz yok. Hizalama hatası (afin modelle) ortanca 0,035 sensör pikseli.
        const val ZOOM_MARGIN = 128        // kırpmanın çevresinde yüklenen pay (sensör pikseli; titreme için)
        const val SR_ITERS = 6             // piksel altı hizalama (Lucas-Kanade) yinelemesi
        const val SR_MAX_SUB = 1.0f        // tam sayı tahminden en çok sapma (gri piksel)
        const val SR_SIGMA = 0.4f          // örnek çekirdeği (sensör pikseli); 0,5: daha yumuşak, 0,35: kazanç yok
        const val SR_WIDE_SIGMA = 1.0f     // yalnız referans karede geniş çekirdek (örnek seyrekse yumuşak ara değer)
        const val SR_WIDE = 0.1f           // geniş çekirdeğin payı (0,2–0,4: daha yumuşak)
        const val SR_LOCAL = 0.5f          // sağlamlık eşiğinde yerel doku payı (0: ince dokuda kareler atılır; 1+: hareketli nesnede iz riski)
        const val SR_EFF = 0.6f            // gürültü azaltma için etkin kare sayısı / kare ağırlıkları toplamı (sınamada 0,58)
        const val SR_FIT_KEEP = 0.25f      // karonun kendi kaydırması modelden bundan az sapıyorsa korunur (gri piksel)
        const val SR_MIN_CONF = 0.02f      // dokusuz (güvensiz) karolarda modelin kaydırması kullanılır
        const val ZOOM_SHARPEN = 1.0f      // 2x çekimde keskinleştirme çarpanı (lensin değerine göre)

        // Astro (v0.8). Sentetik sınama (6 kare, kare başına 0,4–7,4 px gökyüzü kayması, 300 sıcak piksel,
        // yer sabit): gece yolunda sondaki sıcak piksel temizliği yıldızların %23–43'ünü siliyordu (yıldız
        // da tek parlak nokta); astro yolunda kayıp %0, yıldız akısı 0,59 → 0,94, güçlü sıcak piksellerin
        // %98'i yakalanıyor, gürültü 2,25 kat az (üst sınır 2,45).
        // Sıcak piksel haritası: ilk adaylarda (en çok 4) aynı yerde aykırı + bitişik piksellere yayılmamış.
        const val ASTRO_RATIO = 1.5f       // aynı renkteki 8 komşunun en büyüğünün katı
        const val ASTRO_FLOOR = 0.004f     // mutlak eşik (beyaz = 1)
        const val ASTRO_ISOLATE = 4f       // bitişik 4 pikselin en büyüğünün katı (yıldız ışığı yana yayılır; σ 0,5 px yıldız korunuyor)
        // Gökyüzü hareket modeli (karo kaydırmalarına afin model; yer sabit kalır)
        const val ASTRO_HIST_R = 64        // kaydırma çizelgesi yarıçapı (gri piksel)
        const val ASTRO_SEED_MIN = 0.02f   // "gök kayıyor" demek için sıfırdan uzak tepedeki karo payı
        const val ASTRO_INLIER_MIN = 0.03f // modele 1 px'ten yakın karo payı (azsa model kullanılmaz)
        const val ASTRO_KEEP = 1.5f        // modele bu kadar yakın karo modelin kaydırmasını alır
        const val ASTRO_STATIC = 1         // kaydırması bu kadar küçük karo (gök kayarken) sabit yer sayılır
        // v0.11: gök/yer ayrımı. Model ortada ASTRO_CLEAR gri px'ten çok kaymışsa yer karoları ayıklanarak
        // yeniden oturtulur; ASTRO_AMBIG–ASTRO_CLEAR arasında karo kaydırmaları olduğu gibi kalır.
        // Sınır karolarında piksel başına kaydırma (astro_seg): (2r+1)² pencerede fark ASTRO_SEG_MARGIN
        // gürültü biriminden belirgin az olan varsayım. Sentetik sınama (6 kare, 0,8–7,4 px/kare, ağaçlı ufuk):
        // ufka 32 px içindeki gökte gürültü azalması 1,70–1,72 → 1,79–1,84 kat, yerde 2,00–2,14 → 2,11–2,20,
        // ufka yakın yıldızların akısı 0,74–0,82 → 0,86–0,88 (3,7 ve 7,4 px/kare); uzak bölgeler değişmedi.
        // Sarsıntılı kare (v0.11, jiroskop): pozlama boyunca görüntü bu kadar sensör pikselinden çok oynadıysa
        // ve önceki karelerin ortancasının ASTRO_SHAKE_REL katını aştıysa kare atılır
        const val ASTRO_SHAKE_PX = 4f
        const val ASTRO_SHAKE_REL = 2.5f
        const val ASTRO_CLEAR = 2.0
        const val ASTRO_AMBIG = 0.8
        const val ASTRO_SEG_RADIUS = 1
        const val ASTRO_SEG_MARGIN = 1.5f

        // Yanal renk sapması düzeltmesi (v0.9). Lens kırmızıyı ve maviyi yeşilden biraz farklı büyütür;
        // kayma optik merkezden uzaklaştıkça büyür: δ(x) = a1·x + a3·x³ (x = r / köşe uzaklığı). Camera2 bu
        // katsayıları vermediği için her çekimde görüntüden ölçülür: karolarda kanalın yeşile göre radyal
        // kayması (ca_est), CPU'da modele oturtma (fitCa), kırmızı ve mavinin yeşille hizalanmış renk farkını
        // kaydırarak düzeltme (ca_diff, ca_fix). Sentetik sınama (köşede +1,5 / -2,0 px; lens bulanıklığı
        // σ 0,5 px): kayma tahmini ~0,1 px içinde (ISO 800 tek karede de); demozaik sonrası kenarlardaki
        // renk saçağı %64 az (gri kenarda %82); sapma yokken ya da dokusuz sahnede düzeltme yapılmıyor.
        const val CA_TILE = 32             // ölçüm karosu (dörtlü; 64 sensör pikseli)
        const val CA_STEP = 40             // karolar arası (dörtlü)
        const val CA_MARGIN = 4
        const val CA_ITERS = 4             // Lucas-Kanade yinelemesi
        const val CA_SIG_MAX = 0.12f       // karo ölçümünün en büyük belirsizliği (sensör pikseli)
        const val CA_SIG_FLOOR = 0.04f     // ağırlıkta belirsizliğe eklenen taban
        const val CA_MIN_TILES = 24        // modele uyan en az karo
        const val CA_MAX = 4f              // köşede bundan büyük kayma şüpheli (sensör pikseli)
        const val CA_MIN = 0.15f           // her yerde bundan küçük kayma düzeltilmez
        const val CA_CUBIC_X = 0.55f       // kübik terim için uyumlu karoların erişmesi gereken uzaklık (x)

        // Mor saçak (eksenel renk sapması) bastırma (v0.10). Lens kırmızıyı ve maviyi yeşilden farklı
        // uzaklığa odaklar; beyaza yakın parlak kaynağın (lamba, pencere, gökyüzüne karşı dal) karanlık
        // tarafında birkaç piksellik mor-mavi saçak olur. Kaynağa yakın, karanlık, mor-mavi tonlu pikselde
        // kırmızı ve mavi keskin kanala (yeşil) doğru çekilir (pf_near, pf_vert, pf_fix). Aynı ton saçak
        // menzilinin dışında da sürüyorsa nesnenin kendi rengidir, dokunulmaz. Astroda kapalı (yıldız renkleri).
        // Sentetik sınama (mavi σ 2,2 + %25 σ 5,5 px, kırmızı σ 1,6 + %15 σ 4 px): saçak 82 → 28 (demozaiğin
        // kendi kenar hatası 16; giderilebilir kısmın %83'ü); mor/lacivert nesne, mavi gök, mor neon, mavi
        // LED ve saçaksız (ideal lens) görüntü değişmedi.
        const val PF_RADIUS = 6            // parlak kaynaktan en çok uzaklık (dörtlü; süper çözünürlükte 2 katı)
        const val PF_BRIGHT = 1f           // parlak kaynak: yeşil, normal pozlamanın beyaz düzeyine göre (0,6–0,95)
        const val PF_HUE_LO0 = -0.45f      // t = (R-G)/(B-G): -0,45 → -0,2 arası açılır (gökyüzü t < -1)
        const val PF_HUE_LO1 = -0.2f
        const val PF_HUE_HI0 = 1.3f        // 1,3 → 2 arası kapanır (kırmızıya yakın mor korunur)
        const val PF_HUE_HI1 = 2f
        const val PF_SAT0 = 0.15f          // (B-G)/B: 0,15 → 0,4 arası tam güce çıkar
        const val PF_SAT1 = 0.4f
        const val PF_DARK0 = 0.35f         // yeşil / beyaz düzeyi: 0,35'e kadar tam güç, 0,8'de sıfır
        const val PF_DARK1 = 0.8f
        const val PF_NOISE_K = 1.5f        // gürültü tabanı (beklenen mavi gürültüsünün katı)
        const val PF_OBJ0 = 0.35f          // nesne denetimi: uzaktaki mavi fazlası / pikseldeki, 0,35 → 0,7
        const val PF_OBJ1 = 0.7f
        const val PF_FAR_NEAR = 0.1f       // yakınlığı bundan az: saçak menzili dışında (dokunulmaz, örnek alınır)
        const val PF_REPORT_MIN = 500      // özet satırında "mor saçak bastırıldı" için en az düzeltilen dörtlü (gürültü sayılmasın)

        /** Kamera başına son güvenilir tam kare ölçümü (R a1, a3, B a1, a3); ölçülemeyen çekimde kullanılır. */
        private val caCache = HashMap<String, FloatArray>()

        private val NIGHT_SHADERS = setOf("clear", "wiener", "sharp")
        private val ASTRO_SHADERS = setOf("astro_mask", "astro_fix")
        private val DENOISE_SHADERS = setOf("dn_prep", "dn_luma", "dn_chroma")
        private val SR_SHADERS = setOf("align_sub", "sr_hot", "sr_merge", "sr_norm")
        private val CA_SHADERS = setOf("ca_est", "ca_diff", "ca_fix")
        private val PF_SHADERS = setOf("pf_near", "pf_vert", "pf_fix")
        private val PT_SHADERS = setOf("pt_energy", "pt_guide", "pt_coc", "pt_tilemax", "pt_bokeh", "pt_comp")
        /** Derlenemezse yalnız ilgili özellik kapanır (çekim yine çalışır). */
        private val OPTIONAL_SHADERS = NIGHT_SHADERS + DENOISE_SHADERS + SR_SHADERS + ASTRO_SHADERS + CA_SHADERS + PF_SHADERS + PT_SHADERS +
            setOf("astro_seg", "hdr_dark", "ltm_prep", "ltm_down", "ltm_up")
        private val SHADERS = listOf("gray", "down", "align", "merge_init", "merge", "clear", "wiener", "sharp",
            "dng", "hotpix", "prep", "demosaic", "output", "hdr_dark", "ltm_prep", "ltm_down", "ltm_up",
            "dn_prep", "dn_luma", "dn_chroma", "align_sub", "sr_hot", "sr_merge", "sr_norm", "astro_mask", "astro_fix", "astro_seg",
            "ca_est", "ca_diff", "ca_fix", "pf_near", "pf_vert", "pf_fix",
            "pt_energy", "pt_guide", "pt_coc", "pt_tilemax", "pt_bokeh", "pt_comp")

        /**
         * 2x yakınlaştırmada kullanılan orta bölge (tam RAW koordinatı): x, y, genişlik, yükseklik.
         * Başlangıç çift sayı (Bayer düzeni korunur).
         */
        fun zoomRegion(w: Int, h: Int): IntArray {
            val iw = (w / 2) and 1.inv()
            val ih = (h / 2) and 1.inv()
            return intArrayOf(((w - iw) / 2) and 1.inv(), ((h - ih) / 2) and 1.inv(), iw, ih)
        }

        /** 2x çekimde GPU'ya yüklenen dikdörtgen: orta bölge + titreme payı (tam RAW koordinatı). */
        fun zoomUploadRect(w: Int, h: Int): IntArray {
            val z = zoomRegion(w, h)
            val x0 = (z[0] - ZOOM_MARGIN).coerceAtLeast(0) and 1.inv()
            val y0 = (z[1] - ZOOM_MARGIN).coerceAtLeast(0) and 1.inv()
            val x1 = minOf(w, z[0] + z[2] + ZOOM_MARGIN)
            val y1 = minOf(h, z[1] + z[3] + ZOOM_MARGIN)
            return intArrayOf(x0, y0, (x1 - x0) and 1.inv(), (y1 - y0) and 1.inv())
        }

        // Sensör renk düzeni → 2x2 konumdaki rengin sırası (0 R, 1 G_çift, 2 G_tek, 3 B)
        fun cfaColors(arrangement: Int): IntArray = when (arrangement) {
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> intArrayOf(1, 0, 3, 2)
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> intArrayOf(1, 3, 0, 2)
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> intArrayOf(3, 1, 2, 0)
            else -> intArrayOf(0, 1, 2, 3)
        }
    }

    private val thread = HandlerThread("gpu").also { it.start() }
    private val handler = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    private val programs = HashMap<String, Int>()
    private val uniforms = HashMap<String, Int>()
    private var maxSsbo = 0L

    /** null: henüz denenmedi; "" : hazır; başka: hata metni. */
    @Volatile var initError: String? = null
        private set
    @Volatile var busy = false
        private set
    /** Gece modu shader'larından biri derlenemediyse hata metni. */
    @Volatile var nightError: String? = null
        private set
    /** Süper çözünürlük shader'larından biri derlenemediyse hata metni (2x çekim kırpılıp büyütülür). */
    @Volatile var srError: String? = null
        private set
    /** Astro shader'larından biri derlenemediyse hata metni (astro kapalı, gece modu çalışır). */
    @Volatile var astroError: String? = null
        private set
    /** Portre shader'larından biri derlenemediyse hata metni (portre kapalı, HDR+ çalışır). */
    @Volatile var portraitError: String? = null
        private set
    /** GPU sorununda telefona kaydedilecek ayrıntılı rapor (yoksa null). */
    @Volatile var gpuReport: String? = null
        private set
    var gpuInfo = ""
        private set

    init {
        handler.post {
            initError = try { initGl() } catch (t: Throwable) {
                Log.e(TAG, "GPU başlatılamadı", t)
                gpuReport = "GPU başlatılamadı\n$gpuInfo\n${Log.getStackTraceString(t)}"
                "GPU başlatılamadı: ${t.message}"
            }
        }
    }

    val ready get() = initError == ""

    fun submit(job: Shot, cb: HdrCallback) {
        busy = true
        handler.post {
            var uploaded = false
            try {
                if (initError != "") throw IllegalStateException(initError ?: "GPU hazır değil")
                val out = when (job) {
                    is HdrJob -> runHdr(job) { uploaded = true; cb.onUploaded(job) }
                    is NightJob -> runNight(job, cb) { uploaded = true; cb.onUploaded(job) }
                    else -> throw IllegalArgumentException("bilinmeyen çekim")
                }
                cb.onDone(job, out, null)
            } catch (t: Throwable) {
                Log.e(TAG, "HDR+ işleme hatası", t)
                job.releaseImages()
                (job as? HdrJob)?.closeDark()
                if (!uploaded) cb.onUploaded(job)
                cb.onDone(job, null, t)
            } finally {
                busy = false
            }
        }
    }

    fun release() {
        handler.post {
            try {
                programs.values.forEach { GLES20.glDeleteProgram(it) }
                programs.clear()
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    EGL14.eglDestroySurface(display, surface)
                    EGL14.eglDestroyContext(display, eglContext)
                    EGL14.eglTerminate(display)
                }
            } catch (_: Throwable) {}
            display = EGL14.EGL_NO_DISPLAY
        }
        thread.quitSafely()
    }

    // ------------------------------------------------------------------ EGL / derleme

    /** "" döner (hazır) ya da HDR+ çekirdeğinin neden çalışamayacağını. */
    private fun initGl(): String {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        check(EGL14.eglInitialize(display, ver, 0, ver, 1)) { "eglInitialize" }
        val cfgAttr = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        check(EGL14.eglChooseConfig(display, cfgAttr, 0, configs, 0, 1, n, 0) && n[0] > 0) { "eglChooseConfig" }
        val cfg = configs[0]!!
        eglContext = EGL14.eglCreateContext(display, cfg, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        surface = EGL14.eglCreatePbufferSurface(display, cfg, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, surface, surface, eglContext)) { "eglMakeCurrent" }

        val major = IntArray(1); val minor = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAJOR_VERSION, major, 0)
        GLES30.glGetIntegerv(GLES30.GL_MINOR_VERSION, minor, 0)
        gpuInfo = "${GLES20.glGetString(GLES20.GL_RENDERER)} / ${GLES20.glGetString(GLES20.GL_VERSION)}"
        check(major[0] > 3 || (major[0] == 3 && minor[0] >= 1)) { "OpenGL ES ${major[0]}.${minor[0]} (3.1 gerekli)" }
        val ssbo = LongArray(1)
        GLES30.glGetInteger64v(GLES31.GL_MAX_SHADER_STORAGE_BLOCK_SIZE, ssbo, 0)
        maxSsbo = ssbo[0]

        val common = context.assets.open("shaders/common.glsl").bufferedReader().readText()
        // Her shader ayrı derlenir: gece shader'ı bozuksa HDR+ yine çalışsın
        val errors = LinkedHashMap<String, String>()
        for (name in SHADERS) {
            try {
                val body = context.assets.open("shaders/$name.comp").bufferedReader().readText()
                programs[name] = compile(name, "#version 310 es\nprecision highp float;\nprecision highp int;\n$common\n$body")
            } catch (t: Throwable) {
                Log.e(TAG, "$name derlenemedi", t)
                errors[name] = t.message ?: t.toString()
            }
        }
        Log.i(TAG, "GPU: $gpuInfo, SSBO maks ${maxSsbo / 1048576} MB, hatalı shader: ${errors.keys}")
        if (errors.isEmpty()) return ""
        gpuReport = buildString {
            appendLine("İbnü'l Heysem GPU shader raporu")
            appendLine("GPU: $gpuInfo, SSBO maks ${maxSsbo / 1048576} MB")
            errors.forEach { (k, v) -> appendLine(); appendLine("== $k"); appendLine(v) }
        }
        val core = errors.keys.filter { it !in OPTIONAL_SHADERS }
        if (errors.keys.any { it in NIGHT_SHADERS }) {
            nightError = "Gece modu shader'ı derlenemedi (${errors.keys.filter { it in NIGHT_SHADERS }.joinToString()})"
        }
        if (errors.keys.any { it in ASTRO_SHADERS }) {
            astroError = "Astro shader'ı derlenemedi (${errors.keys.filter { it in ASTRO_SHADERS }.joinToString()})"
        }
        if (errors.keys.any { it in PT_SHADERS }) {
            portraitError = "Portre shader'ı derlenemedi (${errors.keys.filter { it in PT_SHADERS }.joinToString()})"
        }
        if (errors.keys.any { it in SR_SHADERS }) {
            srError = "Süper çözünürlük shader'ı derlenemedi (${errors.keys.filter { it in SR_SHADERS }.joinToString()})"
        }
        return if (core.isEmpty()) "" else "GPU shader'ı derlenemedi (${core.joinToString()})"
    }

    private fun compile(name: String, src: String): Int {
        val sh = GLES20.glCreateShader(GLES31.GL_COMPUTE_SHADER)
        GLES20.glShaderSource(sh, src)
        GLES20.glCompileShader(sh)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(sh)
            GLES20.glDeleteShader(sh)
            throw IllegalStateException("$name derlenemedi: $log")
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, sh)
        GLES20.glLinkProgram(p)
        GLES20.glDeleteShader(sh)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw IllegalStateException("$name bağlanamadı: ${GLES20.glGetProgramInfoLog(p)}")
        return p
    }

    // ------------------------------------------------------------------ GL yardımcıları

    private var cur = 0
    private var curName = ""

    private fun use(name: String) {
        cur = programs[name]!!; curName = name
        GLES20.glUseProgram(cur)
    }

    private fun loc(u: String): Int = uniforms.getOrPut("$curName/$u") { GLES20.glGetUniformLocation(cur, u) }
    private fun u1i(u: String, a: Int) = GLES20.glUniform1i(loc(u), a)
    private fun u2i(u: String, a: Int, b: Int) = GLES20.glUniform2i(loc(u), a, b)
    private fun u4i(u: String, v: IntArray) = GLES20.glUniform4i(loc(u), v[0], v[1], v[2], v[3])
    private fun u1f(u: String, a: Float) = GLES20.glUniform1f(loc(u), a)
    private fun u2f(u: String, a: Float, b: Float) = GLES20.glUniform2f(loc(u), a, b)
    private fun u4f(u: String, v: FloatArray) = GLES20.glUniform4f(loc(u), v[0], v[1], v[2], v[3])
    private fun u4fv(u: String, v: FloatArray) = GLES20.glUniform4fv(loc(u), v.size / 4, v, 0)
    private fun u1fv(u: String, v: FloatArray) = GLES20.glUniform1fv(loc(u), v.size, v, 0)
    private fun uMat3RowMajor(u: String, m: FloatArray) = GLES20.glUniformMatrix3fv(loc(u), 1, true, m, 0)

    private fun dispatch(w: Int, h: Int, local: Int = 16) {
        GLES31.glDispatchCompute((w + local - 1) / local, (h + local - 1) / local, 1)
        GLES31.glMemoryBarrier(GLES31.GL_ALL_BARRIER_BITS)
    }

    class GpuOomException(msg: String) : IllegalStateException(msg)

    private fun glCheck(what: String) {
        val e = GLES20.glGetError()
        if (e == GLES20.GL_OUT_OF_MEMORY) throw GpuOomException("GPU belleği yetmedi (0x505, $what)")
        if (e != GLES20.GL_NO_ERROR) throw IllegalStateException("GL hatası 0x${Integer.toHexString(e)} ($what)")
    }

    /** Bekleyen GL hatası: yoksa false, bellek yetmediyse (bayraklar temizlenip) true, başka hatada istisna. */
    private fun oomPending(what: String): Boolean {
        val e = GLES20.glGetError()
        if (e == GLES20.GL_NO_ERROR) return false
        if (e == GLES20.GL_OUT_OF_MEMORY) {
            Log.w(TAG, "GPU belleği doldu ($what)")
            clearGlErrors()
            return true
        }
        throw IllegalStateException("GL hatası 0x${Integer.toHexString(e)} ($what)")
    }

    private val ownedBuffers = ArrayList<Int>()
    private val ownedTextures = ArrayList<Int>()

    private fun newBuffer(bytes: Long, data: ByteBuffer? = null): Int {
        if (maxSsbo in 1 until bytes) throw IllegalStateException("Tampon çok büyük: ${bytes / 1048576} MB > ${maxSsbo / 1048576} MB")
        val id = IntArray(1)
        GLES20.glGenBuffers(1, id, 0)
        GLES20.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, id[0])
        GLES20.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, bytes.toInt(), data,
            if (data != null) GLES20.GL_STATIC_DRAW else GLES30.GL_DYNAMIC_COPY)
        glCheck("tampon ${bytes / 1048576} MB")
        ownedBuffers.add(id[0])
        return id[0]
    }

    private fun deleteBuffer(id: Int) {
        GLES20.glDeleteBuffers(1, intArrayOf(id), 0)
        ownedBuffers.remove(id)
    }

    private fun deleteTexture(id: Int) {
        GLES20.glDeleteTextures(1, intArrayOf(id), 0)
        ownedTextures.remove(id)
    }

    private fun newTexture(w: Int, h: Int, format: Int): Int {
        val id = IntArray(1)
        GLES20.glGenTextures(1, id, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id[0])
        GLES30.glTexStorage2D(GLES20.GL_TEXTURE_2D, 1, format, w, h)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        glCheck("doku ${w}x$h")
        ownedTextures.add(id[0])
        return id[0]
    }

    private fun bindSsbo(binding: Int, id: Int) = GLES30.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, binding, id)

    private fun bindSampler(unit: Int, tex: Int) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
    }

    private fun bindImage(unit: Int, tex: Int, access: Int, format: Int) =
        GLES31.glBindImageTexture(unit, tex, 0, false, 0, access, format)

    /** Bekleyen (önceki işlerden kalmış) GL hata bayraklarını temizler. */
    private fun clearGlErrors() {
        repeat(16) { if (GLES20.glGetError() == GLES20.GL_NO_ERROR) return }
    }

    private fun freeAll() {
        if (ownedBuffers.isNotEmpty()) GLES20.glDeleteBuffers(ownedBuffers.size, ownedBuffers.toIntArray(), 0)
        if (ownedTextures.isNotEmpty()) GLES20.glDeleteTextures(ownedTextures.size, ownedTextures.toIntArray(), 0)
        ownedBuffers.clear(); ownedTextures.clear()
        GLES20.glFinish()
        clearGlErrors()
    }

    // ------------------------------------------------------------------ kare bilgileri

    private class FrameMeta(val black: FloatArray, val white: Float, val exposure: Double) {
        val range get() = white - black.average().toFloat()
    }

    private fun meta(info: CameraInfo, r: TotalCaptureResult): FrameMeta {
        val black = r.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.takeIf { it.size == 4 }
            ?: info.chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.let { p ->
                floatArrayOf(p.getOffsetForIndex(0, 0).toFloat(), p.getOffsetForIndex(1, 0).toFloat(),
                    p.getOffsetForIndex(0, 1).toFloat(), p.getOffsetForIndex(1, 1).toFloat())
            } ?: floatArrayOf(64f, 64f, 64f, 64f)
        val white = (r.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            ?: info.chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
        val exp = (r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 10_000_000L).toDouble() *
            (r.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100).toDouble()
        return FrameMeta(black, white, exp)
    }

    // ------------------------------------------------------------------ işleme

    /**
     * GPU'daki bir RAW kare. 2x çekimde yalnız orta bölge + pay yüklenir: [cx], [cy] yüklenen dikdörtgenin
     * tam RAW'daki sol üst köşesi, [fullW] x [fullH] tam RAW boyutu.
     */
    private class Up(val buf: Int, val stride: Int, val w: Int, val h: Int, val meta: FrameMeta, val result: TotalCaptureResult,
                     val cx: Int = 0, val cy: Int = 0, val fullW: Int = w, val fullH: Int = h)

    private fun upload(info: CameraInfo, f: RawFrame, zoom: Int = 1): Up {
        val plane = f.image.planes[0]
        val buf = plane.buffer
        val fw = f.image.width
        val fh = f.image.height
        if (zoom != 2) {
            val id = newBuffer(buf.remaining().toLong(), buf)
            return Up(id, plane.rowStride / 2, fw, fh, meta(info, f.result), f.result)
        }
        // Orta bölgeyi satır satır sıkıştırarak kopyala (GPU'da ~1/3 yer)
        val r = zoomUploadRect(fw, fh)
        val rowBytes = r[2] * 2
        val dst = ByteBuffer.allocateDirect(rowBytes * r[3]).order(ByteOrder.nativeOrder())
        val src = buf.duplicate()
        for (y in 0 until r[3]) {
            val off = (r[1] + y) * plane.rowStride + r[0] * 2
            src.limit(off + rowBytes).position(off)
            dst.put(src)
        }
        dst.flip()
        val id = newBuffer(rowBytes.toLong() * r[3], dst)
        return Up(id, r[2], r[2], r[3], meta(info, f.result), f.result, r[0], r[1], fw, fh)
    }

    private fun runHdr(job: HdrJob, onUploaded: () -> Unit): HdrOutput {
        try {
            val ups = job.withImages { job.frames.map { upload(job.info, it, job.zoom) } } ?: throw IllegalStateException("Kamera kapandı")
            job.releaseImages()
            // Koyu kare: halka kareler kopyalanırken genelde gelmiş olur
            var dark: Up? = null
            if (job.darkExpected && "hdr_dark" in programs) {
                val t0 = SystemClock.elapsedRealtime()
                val f = job.awaitDark(DARK_TIMEOUT_MS)
                if (f != null) {
                    try {
                        clearGlErrors()
                        dark = upload(job.info, f, job.zoom)
                    } catch (e: GpuOomException) {
                        clearGlErrors()
                        job.note = "koyu kare için GPU belleği yetmedi"
                    } finally {
                        try { f.image.close() } catch (_: Exception) {}
                    }
                } else {
                    job.note = if (job.darkFailed) "koyu kare çekilemedi" else "koyu kare gecikti"
                }
                Log.i(TAG, "HDR+: koyu kare ${if (dark != null) "alındı" else "yok"}, bekleme ${SystemClock.elapsedRealtime() - t0} ms")
            }
            job.closeDark()
            onUploaded()
            return process(job, ups.last(), ups.dropLast(1), next = { null }, onStreamEnd = {},
                wiener = false, extraGain = 2f.pow(-job.evBiasStops), dark = dark)
        } finally {
            freeAll()
        }
    }

    /**
     * Gece: kareler kameradan geldikçe GPU'ya kopyalanır. İlk birkaç kareden en neti referans seçilir,
     * sonraki kareler gelir gelmez hizalanıp birleştirilir ve silinir. Böylece GPU'da aynı anda en çok
     * referans + NIGHT_RESIDENT kare durur (önceden bütün kareler birden: 10 karede bellek yetmedi).
     */
    private fun runNight(job: NightJob, cb: HdrCallback, onUploaded: () -> Unit): HdrOutput {
        try {
            val pending = ArrayDeque<Up>()   // GPU'da, birleştirilmeyi bekleyen
            var received = 0                 // GPU'ya alınan
            var arrived = 0                  // kameradan gelen
            var full = false                 // GPU belleği doldu: yeni kare alınmaz
            var lastArrival = SystemClock.elapsedRealtime()

            /**
             * Astro: pozlama sırasında telefon sarsıldıysa (dokunma, rüzgâr) kare atılır. Eşik: ASTRO_SHAKE_PX ve
             * önceki karelerin ortancasının ASTRO_SHAKE_REL katı (jiroskop gürültüsü sehpada da birkaç piksel
             * gösterebilir; hepsi birden atılmasın). En az 2 kare kalır.
             */
            fun shaky(f: RawFrame): Boolean {
                val px = job.shake?.invoke(f.result) ?: return false
                val prev = synchronized(job.shakeValues) { job.shakeValues.sorted() }
                job.shakeValues.add(px)
                val med = if (prev.size >= 2) prev[prev.size / 2] else 0f
                val left = job.expected - job.failed.get() - job.shaken.get()
                if (px > ASTRO_SHAKE_PX && px > ASTRO_SHAKE_REL * med && left > 2) {
                    job.shaken.incrementAndGet()
                    Log.i(TAG, String.format(Locale.US, "Astro: kare %d atıldı, sarsıntı %.1f px (ortanca %.1f)", arrived, px, med))
                    return true
                }
                return false
            }

            fun accept(f: RawFrame) {
                arrived++
                lastArrival = SystemClock.elapsedRealtime()
                try {
                    if (full) return
                    if (shaky(f)) return
                    // Önceki bir işten kalan hata bayrağı bu kareye yüklenmesin
                    clearGlErrors()
                    val up = try {
                        job.ifActive { upload(job.info, f, job.zoom) } ?: return
                    } catch (e: GpuOomException) {
                        full = true
                        clearGlErrors()
                        Log.w(TAG, "Gece: kare yüklenirken GPU belleği doldu ($received kare alındı)")
                        return
                    }
                    GLES20.glFinish()
                    if (oomPending("kare yükleme")) {
                        full = true
                        deleteBuffer(up.buf)
                        return
                    }
                    pending.addLast(up)
                    received++
                    cb.onFrame(job, received, job.expected)
                } finally {
                    try { f.image.close() } catch (_: Exception) {}
                }
            }

            fun ended(): Boolean {
                val now = SystemClock.elapsedRealtime()
                return full || job.isCancelled ||
                    arrived >= job.expected - job.failed.get() ||
                    (job.captureEnded && now - lastArrival > 1500) ||
                    now - job.startMs > job.timeoutMs
            }

            /** Kuyrukta bekleyen kareleri (sınır dolana dek) hemen GPU'ya al: kamera tamponları boşalsın. */
            fun pump() {
                while (pending.size < NIGHT_RESIDENT && !full) accept(job.queue.poll() ?: break)
            }

            /** Birleştirilecek sıradaki kare; çekim bittiyse null. */
            fun next(): Up? {
                while (true) {
                    pump()
                    if (pending.isNotEmpty()) return pending.removeFirst()
                    if (ended()) return null
                    accept(job.queue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue)
                }
            }

            var streamDone = false
            fun endStream() {
                if (streamDone) return
                streamDone = true
                job.drain()
                onUploaded()
            }

            // 1) Referans adayları
            while (pending.size < NIGHT_CANDIDATES && !ended()) {
                pump()
                if (pending.size >= NIGHT_CANDIDATES) break
                job.queue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS)?.let { accept(it) }
            }
            if (job.isCancelled) { endStream(); throw IllegalStateException("Kamera kapandı") }
            if (pending.size < 2 && ended()) {
                endStream()
                throw IllegalStateException("Yeterli kare alınamadı (${pending.size}/${job.expected}; " +
                    "kameradan gelen $arrived" + (if (full) ", GPU belleği doldu" else "") + ")")
            }
            if (pending.isEmpty()) { endStream(); throw IllegalStateException("Kare gelmedi (0/${job.expected})") }

            // 2) Adaylar içinden en net kare referans
            val t0 = SystemClock.elapsedRealtime()
            val cand = pending.toList()
            val refIdx = sharpest(cand)
            val ref = cand[refIdx]
            pending.remove(ref)
            Log.i(TAG, "${job.label}: ${cand.size} aday, referans $refIdx, netlik ölçümü ${SystemClock.elapsedRealtime() - t0} ms")

            // Astro: adaylardan sıcak piksel haritası (her kare birleştirilmeden önce düzeltilir)
            val hot = if (job.astro && job.steps.astroMask) astroMask(cand) else 0

            // 3) Kalan adaylar ve gelen kareler sırayla birleştirilir
            val out = process(job, ref, emptyList(), next = { next() }, onStreamEnd = { endStream() },
                wiener = true, extraGain = job.extraGain, hotMask = hot)
            if (full && job.note == null) job.note = "GPU belleği doldu"
            val sh = job.shaken.get()
            if (sh > 0) job.note = (job.note?.let { "$it · " } ?: "") + "$sh sarsıntılı kare atıldı"
            if (job.shakeValues.isNotEmpty()) Log.i(TAG, "Astro sarsıntı (px): " +
                synchronized(job.shakeValues) { job.shakeValues.joinToString { String.format(Locale.US, "%.1f", it) } })
            Log.i(TAG, "Gece: kameradan $arrived, GPU'ya $received, birleştirilen ${job.mergedCount}")
            return out
        } finally {
            job.drain()
            freeAll()
        }
    }

    /**
     * Astro: sıcak/ölü piksel haritası (dörtlü başına rgba8, 1 = kusurlu). Adayların en az
     * (n-1)'inde (2 karede ikisinde) aynı yerde, yana yayılmamış aykırı piksel kusurlu sayılır.
     */
    private fun astroMask(ups: List<Up>): Int {
        val u0 = ups[0]
        val qw = u0.w / 2; val qh = u0.h / 2
        val c = ups.size.coerceAtMost(4)
        val mask = newTexture(qw, qh, GLES30.GL_RGBA8)
        val black = FloatArray(16); val inv = FloatArray(4)
        use("astro_mask")
        for (i in 0 until 4) {
            val u = ups[minOf(i, c - 1)]
            bindSsbo(i, u.buf)
            for (k in 0..3) black[i * 4 + k] = u.meta.black[k]
            inv[i] = 1f / u.meta.range
        }
        bindImage(0, mask, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA8)
        u2i("uSize", qw, qh); u1i("uStride", u0.stride); u1i("uCount", c); u1i("uNeed", if (c >= 3) c - 1 else c)
        u4fv("uBlack", black); u1fv("uInvRange", inv)
        u1f("uRatio", ASTRO_RATIO); u1f("uFloor", ASTRO_FLOOR); u1f("uIsolate", ASTRO_ISOLATE)
        dispatch(qw, qh)
        glCheck("astro sıcak piksel haritası")
        Log.i(TAG, "Astro: sıcak piksel haritası $c kareden")
        return mask
    }

    /** Astro: haritadaki kusurlu pikselleri karenin kendi tamponunda düzeltir. */
    private fun astroFix(u: Up, mask: Int) {
        use("astro_fix")
        bindSsbo(0, u.buf); bindSampler(0, mask)
        u2i("uSize", u.w / 2, u.h / 2); u1i("uStride", u.stride)
        dispatch(u.w / 2, u.h / 2)
    }

    /** Gök modeli sonucu: [ok] ise karo kaydırmaları değiştirildi; [cls] karo başına 1 = yer (kendi kaydırması). */
    private class SkyFit(val log: String, val ok: Boolean = false, val ax: DoubleArray = DoubleArray(3),
                         val ay: DoubleArray = DoubleArray(3), val cx: Double = 0.0, val cy: Double = 0.0,
                         val inv: Double = 1.0, val ground: Int = 0)

    /**
     * Astro: gökyüzü hareket modeli. Sehpada yer durur, gökyüzü (Dünya döndüğü için) her karede birkaç
     * piksel kayar ve hafifçe döner. Karanlık gökte karoların çoğu yalnız gürültü içerir; bunların
     * eşleştirmesi rastgeledir. Kaydırma çizelgesinde sıfırdan uzak en kalabalık tepe gökyüzünün
     * kaymasıdır (yoksa gök kaymıyor, tepe sıfırdadır); oradan başlayarak karolara afin model oturtulur.
     * v0.11: model ortada ASTRO_CLEAR'dan çok kaymışsa sıfırdaki (yer) karolar ayıklanarak yeniden
     * oturtulur (yoksa yer karoları modeli sıfıra çekiyordu); ASTRO_AMBIG ile ASTRO_CLEAR arasında gök ile
     * yer ayrılamaz, karo kaydırmaları olduğu gibi bırakılır (v0.8'de ikisinin ortası kullanılıyordu,
     * ikisi de 1 px kayıyordu). Modele yakın karolar ve gürültü karoları modelin kaydırmasını alır;
     * modelden uzak, sıfırda kalan (yer) karolar kendi kaydırmasını korur ([cls] = 1).
     * [al]: karo başına (x, y) tam sayı kaydırma (gri piksel), yerinde değiştirilir.
     */
    private fun fitSky(al: IntArray, tw: Int, th: Int, tile: Int, cls: IntArray): SkyFit {
        val n = tw * th
        val R = ASTRO_HIST_R
        val S = 2 * R + 1
        val hist = IntArray(S * S)
        for (i in 0 until n) {
            val dx = al[2 * i]; val dy = al[2 * i + 1]
            if (kotlin.math.abs(dx) <= R && kotlin.math.abs(dy) <= R) hist[(dy + R) * S + dx + R]++
        }
        var b0 = 0; var c0 = -1; var b1 = 0; var c1 = -1
        for (y in 0 until S) for (x in 0 until S) {
            var sum = 0
            for (j in -1..1) for (k in -1..1) {
                val yy = y + j; val xx = x + k
                if (yy in 0 until S && xx in 0 until S) sum += hist[yy * S + xx]
            }
            if (sum > c0) { c0 = sum; b0 = y * S + x }
            if (maxOf(kotlin.math.abs(x - R), kotlin.math.abs(y - R)) > 2 && sum > c1) { c1 = sum; b1 = y * S + x }
        }
        val moving = c1 >= maxOf(12f, ASTRO_SEED_MIN * n)
        val seed = if (moving) b1 else b0
        val fx = DoubleArray(n) { al[2 * it].toDouble() }
        val fy = DoubleArray(n) { al[2 * it + 1].toDouble() }
        val px = DoubleArray(n) { (it % tw) * tile + tile / 2.0 - 0.5 }
        val py = DoubleArray(n) { (it / tw) * tile + tile / 2.0 - 0.5 }
        val mxs = px.average(); val mys = py.average()
        var sc = 0.0
        for (i in 0 until n) sc += (px[i] - mxs) * (px[i] - mxs)
        sc = kotlin.math.sqrt(sc / n).coerceAtLeast(1.0)
        val u = DoubleArray(n) { (px[it] - mxs) / sc }
        val v = DoubleArray(n) { (py[it] - mys) / sc }
        val mx = DoubleArray(n) { (seed % S - R).toDouble() }
        val my = DoubleArray(n) { (seed / S - R).toDouble() }
        val ax = DoubleArray(3); val ay = DoubleArray(3)
        /** Modele [thr] içinde kalan karolarla yinelemeli afin oturtma; [noGround]: sıfırdaki karolar dışarıda. */
        fun fit(thrs: DoubleArray, noGround: Boolean): String? {
            for (thr in thrs) {
                val m = DoubleArray(9); val bx = DoubleArray(3); val by = DoubleArray(3)
                var cnt = 0
                for (i in 0 until n) {
                    if (kotlin.math.hypot(fx[i] - mx[i], fy[i] - my[i]) > thr) continue
                    if (noGround && kotlin.math.abs(al[2 * i]) <= ASTRO_STATIC && kotlin.math.abs(al[2 * i + 1]) <= ASTRO_STATIC) continue
                    cnt++
                    val r = doubleArrayOf(1.0, u[i], v[i])
                    for (a in 0..2) {
                        for (b in 0..2) m[a * 3 + b] += r[a] * r[b]
                        bx[a] += r[a] * fx[i]; by[a] += r[a] * fy[i]
                    }
                }
                if (cnt < 12) return "gök modeli yok (az karo)"
                if (!solve3(m, bx, ax) || !solve3(m, by, ay)) return "gök modeli yok (tekil)"
                for (i in 0 until n) {
                    mx[i] = ax[0] + ax[1] * u[i] + ax[2] * v[i]
                    my[i] = ay[0] + ay[1] * u[i] + ay[2] * v[i]
                }
            }
            return null
        }
        fit(doubleArrayOf(2.0, 3.0, 3.0, 2.0, 1.5), false)?.let { return SkyFit(it) }
        val center = kotlin.math.hypot(ax[0], ay[0])
        val split = center >= ASTRO_CLEAR
        if (split) {
            fit(doubleArrayOf(2.0, 1.5, 1.5), true)?.let { return SkyFit(it) }
        } else if (center > ASTRO_AMBIG) {
            return SkyFit(String.format(Locale.US, "gök %.1f gri px kaymış, yerden ayrılamıyor: karo kaydırmaları", center))
        }
        var inl = 0
        for (i in 0 until n) if (kotlin.math.hypot(fx[i] - mx[i], fy[i] - my[i]) <= 1.0) inl++
        if (inl < maxOf(30f, ASTRO_INLIER_MIN * n)) return SkyFit("gök modeli zayıf ($inl/$n karo uyumlu)")
        var kept = 0
        for (i in 0 until n) {
            val near = kotlin.math.hypot(fx[i] - mx[i], fy[i] - my[i]) <= ASTRO_KEEP
            val static = kotlin.math.abs(al[2 * i]) <= ASTRO_STATIC && kotlin.math.abs(al[2 * i + 1]) <= ASTRO_STATIC &&
                kotlin.math.hypot(mx[i], my[i]) > ASTRO_KEEP
            if (near || !static) {
                al[2 * i] = Math.round(mx[i]).toInt(); al[2 * i + 1] = Math.round(my[i]).toInt()
                cls[i] = 0
            } else { kept++; cls[i] = 1 }
        }
        val log = String.format(Locale.US, "gök %s, öteleme (%.1f, %.1f) gri px, %d/%d karo uyumlu, %d karo sabit (yer)",
            if (split) "kayıyor" else "durgun", ax[0], ay[0], inl, n, kept)
        return SkyFit(log, true, ax.copyOf(), ay.copyOf(), mxs, mys, 1.0 / sc, kept)
    }

    /** Her karenin gri görüntüsündeki gradyan enerjisi; en yüksek olanın indeksi. */
    private fun sharpest(ups: List<Up>): Int {
        val qw = ups[0].w / 2
        val qh = ups[0].h / 2
        val step = 2
        val gx = (qw / step + 15) / 16
        val gy = (qh / step + 15) / 16
        val tex = newTexture(qw, qh, GLES30.GL_R32F)
        val part = newBuffer(gx.toLong() * gy * 4)
        val scores = FloatArray(ups.size)
        for ((i, u) in ups.withIndex()) {
            use("gray")
            bindSsbo(0, u.buf)
            bindImage(0, tex, GLES31.GL_WRITE_ONLY, GLES30.GL_R32F)
            u2i("uSize", qw, qh); u1i("uStride", u.stride); u4f("uBlack", u.meta.black)
            u1f("uInvRange", 1f / u.meta.range); u1f("uExpScale", 1f)
            dispatch(qw, qh)
            use("sharp")
            bindSampler(0, tex); bindSsbo(6, part)
            u2i("uSize", qw, qh); u1i("uStep", step)
            GLES31.glDispatchCompute(gx, gy, 1)
            GLES31.glMemoryBarrier(GLES31.GL_ALL_BARRIER_BITS)
            scores[i] = mapBuffer(part, gx * gy * 4) { b ->
                val fb = b.asFloatBuffer(); var sum = 0.0
                for (k in 0 until gx * gy) sum += fb.get(k)
                sum.toFloat()
            }
        }
        glCheck("netlik")
        deleteBuffer(part)
        deleteTexture(tex)
        Log.i(TAG, "Netlik: " + scores.joinToString { String.format(Locale.US, "%.1f", it) })
        return scores.indices.maxByOrNull { scores[it] } ?: (ups.size - 1)
    }

    /**
     * Hizalama, birleştirme ve bitirme. [wiener]: gece modu (frekans alanında birleştirme),
     * değilse piksel düzeyinde sağlam birleştirme; 2x HDR+'da süper çözünürlük (iki kat sık ızgaraya).
     * Önce [initial] kareler, sonra [next] null dönene dek gelen kareler birleştirilir; her kare
     * birleştirilir birleştirilmez GPU'dan silinir. Kareler bitince [onStreamEnd] çağrılır.
     * Birleştirme sırasında GPU belleği biterse hata verilmez: o ana kadar birleştirilen karelerle devam edilir.
     */
    private fun process(job: Shot, refUp: Up, initial: List<Up>, next: () -> Up?, onStreamEnd: () -> Unit,
                        wiener: Boolean, extraGain: Float, dark: Up? = null, hotMask: Int = 0): HdrOutput {
        val tUp = SystemClock.elapsedRealtime()
        val W = refUp.w
        val H = refUp.h
        val qw = W / 2
        val qh = H / 2
        val info = job.info
        val refMeta = refUp.meta
        val refRes = refUp.result
        job.refResult = refRes
        val zoomed = job.zoom == 2 && (refUp.w < refUp.fullW || refUp.h < refUp.fullH)
        val astro = (job as? NightJob)?.astro == true
        val st = job.steps
        // Portre (v0.13): odak kareleri istenmişse (HDR+ yolu)
        val pj = (job as? HdrJob)?.takeIf { it.portrait != null }
        val ptOk = pj != null && PT_SHADERS.all { it in programs }
        if (pj != null && !ptOk) pj.portraitNote = portraitError ?: "portre shader'ı yok"
        // Süper çözünürlük: 2x HDR+ (gece/makro Wiener yolu kırpılıp büyütülür)
        val sr = zoomed && !wiener && st.superRes && SR_SHADERS.all { it in programs }
        job.superRes = sr
        // Orta bölge (tam RAW) ve yüklenen dikdörtgendeki yeri
        val zr = zoomRegion(refUp.fullW, refUp.fullH)
        val zox = zr[0] - refUp.cx
        val zoy = zr[1] - refUp.cy

        // Gürültü modeli (normalleştirilmiş [0,1] sinyal için varyans = S*x + O)
        var s = 0.0; var o = 0.0
        val np = refRes.get(CaptureResult.SENSOR_NOISE_PROFILE)
        if (np != null && np.isNotEmpty()) {
            np.forEach { s += it.first; o += it.second }
            s /= np.size; o /= np.size
        } else {
            val iso = (refRes.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100) / 100.0
            s = 3.0e-5 * iso; o = 1.0e-7 * iso * iso
        }

        // Piramit boyutları
        val sizes = Array(4) { IntArray(2) }
        sizes[0][0] = qw; sizes[0][1] = qh
        for (l in 1..3) { sizes[l][0] = sizes[l - 1][0] / FACTOR[l]; sizes[l][1] = sizes[l - 1][1] / FACTOR[l] }
        val tiles = Array(4) { l -> intArrayOf((sizes[l][0] + TILE[l] - 1) / TILE[l], (sizes[l][1] + TILE[l] - 1) / TILE[l]) }
        val gRef = IntArray(4) { newTexture(sizes[it][0], sizes[it][1], GLES30.GL_R32F) }
        val gAlt = IntArray(4) { newTexture(sizes[it][0], sizes[it][1], GLES30.GL_R32F) }
        val aligns = IntArray(4) { newBuffer(tiles[it][0].toLong() * tiles[it][1] * 8) }
        // Birikim: normalde girdi dörtlüsü başına; süper çözünürlükte orta bölgenin her sensör pikseli bir
        // çıktı dörtlüsü (çıktı Bayer'i orta bölgenin iki katı)
        val aqw = if (sr) zr[2] else qw
        val aqh = if (sr) zr[3] else qh
        val acc = newBuffer(aqw.toLong() * aqh * 16)
        val wsum = newBuffer(aqw.toLong() * aqh * 4)
        // Süper çözünürlük kaynakları
        val nt = tiles[0][0] * tiles[0][1]
        val wch = if (sr) newBuffer(aqw.toLong() * aqh * 16) else 0
        val flowBuf = if (sr) newBuffer(nt.toLong() * 16) else 0
        val flowTex = if (sr) newTexture(tiles[0][0], tiles[0][1], GLES30.GL_RGBA32F) else 0
        val srHot = if (sr) newTexture(W, H, GLES30.GL_R32F) else 0
        val flowHost = if (sr) ByteBuffer.allocateDirect(nt * 16).order(ByteOrder.nativeOrder()) else null
        var fitOk = 0

        fun pyramid(u: Up, g: IntArray) {
            val m = u.meta
            use("gray")
            bindSsbo(0, u.buf)
            bindImage(0, g[0], GLES31.GL_WRITE_ONLY, GLES30.GL_R32F)
            u2i("uSize", qw, qh); u1i("uStride", u.stride); u4f("uBlack", m.black)
            u1f("uInvRange", 1f / m.range); u1f("uExpScale", (refMeta.exposure / m.exposure).toFloat())
            dispatch(qw, qh)
            use("down")
            for (l in 1..3) {
                bindSampler(0, g[l - 1])
                bindImage(0, g[l], GLES31.GL_WRITE_ONLY, GLES30.GL_R32F)
                u2i("uDstSize", sizes[l][0], sizes[l][1]); u2i("uSrcSize", sizes[l - 1][0], sizes[l - 1][1])
                u1i("uFactor", FACTOR[l])
                dispatch(sizes[l][0], sizes[l][1])
            }
        }

        fun align() {
            use("align")
            for (l in 3 downTo 0) {
                bindSampler(0, gRef[l]); bindSampler(1, gAlt[l])
                val prev = l < 3
                bindSsbo(1, if (prev) aligns[l + 1] else aligns[l])
                bindSsbo(2, aligns[l])
                u2i("uSize", sizes[l][0], sizes[l][1]); u2i("uTiles", tiles[l][0], tiles[l][1])
                u1i("uTile", TILE[l]); u1i("uRadius", RADIUS[l])
                if (prev) {
                    u2i("uPrevTiles", tiles[l + 1][0], tiles[l + 1][1]); u1i("uPrevTile", TILE[l + 1]); u1i("uFactor", FACTOR[l + 1])
                } else {
                    u2i("uPrevTiles", 1, 1); u1i("uPrevTile", 1); u1i("uFactor", 1)
                }
                u1i("uUsePrev", if (prev) 1 else 0); u1i("uL2", if (l == 0) 0 else 1)
                dispatch(tiles[l][0], tiles[l][1], 8)
            }
        }

        // Portre: blok başına odak enerjisi (pt_energy). Odak karelerinde pencere karo kaydırmasıyla taşınır.
        val pbw = (qw + Portrait.BLOCK - 1) / Portrait.BLOCK
        val pbh = (qh + Portrait.BLOCK - 1) / Portrait.BLOCK
        fun focusEnergy(g: IntArray, useAlign: Boolean): FloatArray {
            val out = newBuffer(pbw.toLong() * pbh * 8)
            use("pt_energy")
            bindSampler(0, g[0]); bindSampler(1, g[1]); bindSsbo(2, aligns[0]); bindSsbo(7, out)
            u2i("uSize", sizes[0][0], sizes[0][1]); u2i("uSize1", sizes[1][0], sizes[1][1])
            u2i("uBlocks", pbw, pbh); u1i("uBlock", Portrait.BLOCK)
            u2i("uTiles", tiles[0][0], tiles[0][1]); u1i("uTile", TILE[0]); u1i("uUseAlign", if (useAlign) 1 else 0)
            u2f("uNoise", s.toFloat(), o.toFloat())
            dispatch(pbw, pbh, 8)
            glCheck("portre odak ölçüsü")
            val r = FloatArray(pbw * pbh * 2)
            mapBuffer(out, pbw * pbh * 8) { it.asFloatBuffer().get(r) }
            deleteBuffer(out)
            return r
        }

        /** Piksel altı hizalama + el titremesi modeli; sonuç flowTex'e yüklenir. */
        fun alignSub() {
            use("align_sub")
            bindSampler(0, gRef[0]); bindSampler(1, gAlt[0]); bindSsbo(2, aligns[0]); bindSsbo(7, flowBuf)
            u2i("uSize", qw, qh); u2i("uTiles", tiles[0][0], tiles[0][1]); u1i("uTile", TILE[0])
            u1i("uIters", SR_ITERS); u1f("uMaxSub", SR_MAX_SUB); u1i("uBlur", 1)
            dispatch(tiles[0][0], tiles[0][1], 8)
            val fl = FloatArray(nt * 4)
            mapBuffer(flowBuf, nt * 16) { it.asFloatBuffer().get(fl) }
            if (fitFlow(fl, tiles[0][0], tiles[0][1], TILE[0])) fitOk++
            flowHost!!.clear()
            flowHost.asFloatBuffer().put(fl)
            flowHost.position(0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, flowTex)
            GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, tiles[0][0], tiles[0][1], GLES30.GL_RGBA, GLES20.GL_FLOAT, flowHost)
        }

        fun srPass(u: Up, isRef: Boolean) {
            val m = u.meta
            use("sr_merge")
            bindSampler(0, gRef[0]); bindSampler(1, gAlt[0]); bindSampler(2, srHot); bindSampler(3, flowTex)
            bindSsbo(0, u.buf); bindSsbo(3, acc); bindSsbo(4, wsum); bindSsbo(6, wch)
            u2i("uOutSize", aqw, aqh); u2i("uSize", qw, qh); u2i("uRawSize", u.w, u.h)
            u1i("uStride", u.stride); u4f("uBlack", m.black); u1f("uInvRange", 1f / m.range)
            u1f("uExpScale", (refMeta.exposure / m.exposure).toFloat())
            u2i("uTiles", tiles[0][0], tiles[0][1]); u1i("uTile", TILE[0])
            u2f("uOrigin", zox.toFloat(), zoy.toFloat())
            u2f("uNoise", s.toFloat(), o.toFloat()); u2f("uThresh", THRESH_LO, THRESH_HI); u1f("uLocal", SR_LOCAL)
            u2f("uInvSigma2", 1f / (2f * SR_SIGMA * SR_SIGMA), 1f / (2f * SR_WIDE_SIGMA * SR_WIDE_SIGMA))
            u1f("uWide", if (isRef) SR_WIDE else 0f)
            u1i("uRef", if (isRef) 1 else 0)
            dispatch(aqw, aqh)
        }

        // Astro gök/yer ayrımı (v0.11): piksel başına kaydırma haritası ve karo sınıfları (ilk kullanımda ayrılır)
        var shiftMap = 0
        var clsBuf = 0
        var perPixel = false
        var segFailed = false

        // Wiener karoları 8 piksel adımla, -8'den başlayarak bütün görüntüyü örter
        val mx = (qw + 7) / 8 + 1
        val my = (qh + 7) / 8 + 1
        fun wienerPass(u: Up, refOnly: Boolean) {
            val m = u.meta
            use("wiener")
            bindSsbo(0, u.buf); bindSsbo(1, refUp.buf); bindSsbo(2, aligns[0]); bindSsbo(3, acc)
            u2i("uSize", qw, qh); u1i("uStride", u.stride); u1i("uStrideRef", refUp.stride)
            u4f("uBlack", m.black); u4f("uBlackRef", refMeta.black)
            u1f("uInvRange", 1f / m.range); u1f("uInvRangeRef", 1f / refMeta.range)
            u1f("uExpScale", (refMeta.exposure / m.exposure).toFloat())
            u2i("uTiles", tiles[0][0], tiles[0][1]); u1i("uTile", TILE[0])
            u2f("uNoise", s.toFloat(), o.toFloat()); u1f("uK", WIENER_K); u1i("uRefOnly", if (refOnly) 1 else 0)
            // Astro gök/yer ayrımı: kaydırma piksel haritasından (kullanılmıyorsa da bir tampon bağlı kalsın)
            val pp = !refOnly && perPixel
            bindSsbo(6, if (pp) shiftMap else aligns[0]); u1i("uPerPixel", if (pp) 1 else 0)
            for (py in 0..1) for (px in 0..1) {
                u2i("uParity", px, py)
                GLES31.glDispatchCompute((mx - px + 1) / 2, (my - py + 1) / 2, 1)
                GLES31.glMemoryBarrier(GLES31.GL_ALL_BARRIER_BITS)
            }
        }

        var merged = 1
        // Astro: aynı haritayla bütün kareler hizalamadan önce düzeltilir
        val alHost = if (astro) IntArray(nt * 2) else null
        val alBytes = if (astro) ByteBuffer.allocateDirect(nt * 8).order(ByteOrder.nativeOrder()) else null
        val clsHost = if (astro) IntArray(nt) else null
        val clsBytes = if (astro) ByteBuffer.allocateDirect(nt * 4).order(ByteOrder.nativeOrder()) else null
        var skyLog = ""
        var segFrames = 0
        fun skyModel() {
            perPixel = false
            mapBuffer(aligns[0], nt * 8) { it.asIntBuffer().get(alHost!!) }
            val fit = fitSky(alHost!!, tiles[0][0], tiles[0][1], TILE[0], clsHost!!)
            skyLog = fit.log
            if (fit.ok) {
                alBytes!!.clear(); alBytes.asIntBuffer().put(alHost); alBytes.position(0)
                GLES20.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, aligns[0])
                GLES20.glBufferSubData(GLES31.GL_SHADER_STORAGE_BUFFER, 0, nt * 8, alBytes)
            }
            // v0.11: yer karosu varsa sınır karolarında piksel başına gök/yer kaydırması
            if (fit.ok && fit.ground > 0 && st.astroSeg && "astro_seg" in programs && !segFailed) {
                try {
                    if (shiftMap == 0) {
                        shiftMap = newBuffer(qw.toLong() * qh * 8)
                        clsBuf = newBuffer(nt.toLong() * 4)
                    }
                    clsBytes!!.clear(); clsBytes.asIntBuffer().put(clsHost); clsBytes.position(0)
                    GLES20.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, clsBuf)
                    GLES20.glBufferSubData(GLES31.GL_SHADER_STORAGE_BUFFER, 0, nt * 4, clsBytes)
                    use("astro_seg")
                    bindSampler(0, gRef[0]); bindSampler(1, gAlt[0])
                    bindSsbo(2, aligns[0]); bindSsbo(5, clsBuf); bindSsbo(6, shiftMap)
                    u2i("uSize", qw, qh); u2i("uTiles", tiles[0][0], tiles[0][1]); u1i("uTile", TILE[0])
                    GLES20.glUniform3f(loc("uSkyX"), fit.ax[0].toFloat(), fit.ax[1].toFloat(), fit.ax[2].toFloat())
                    GLES20.glUniform3f(loc("uSkyY"), fit.ay[0].toFloat(), fit.ay[1].toFloat(), fit.ay[2].toFloat())
                    GLES20.glUniform3f(loc("uNorm"), fit.cx.toFloat(), fit.cy.toFloat(), fit.inv.toFloat())
                    u2f("uNoise", s.toFloat(), o.toFloat()); u1i("uRadius", ASTRO_SEG_RADIUS); u1f("uMargin", ASTRO_SEG_MARGIN)
                    dispatch(qw, qh)
                    glCheck("astro gök/yer ayrımı")
                    perPixel = true
                    segFrames++
                } catch (e: Exception) {
                    // Bellek yetmezse ayrım yapılmaz, karo kaydırmalarıyla devam
                    Log.w(TAG, "Astro gök/yer ayrımı atlandı: ${e.message}")
                    segFailed = true
                    clearGlErrors()
                }
            }
            Log.i(TAG, "Astro kare ${merged + 1}: $skyLog" + if (perPixel) " · gök/yer ayrımı" else "")
        }

        // Referans
        if (hotMask != 0) astroFix(refUp, hotMask)
        pyramid(refUp, gRef)
        var ptS: FloatArray? = null
        if (ptOk) {
            try {
                ptS = focusEnergy(gRef, false)
            } catch (e: Exception) {
                Log.w(TAG, "Portre: referans odak ölçüsü alınamadı", e)
                clearGlErrors()
                pj!!.portraitNote = "portre: odak ölçüsü alınamadı"
            }
        }
        if (sr) {
            // Sıcak/ölü piksel haritası (sensörde sabit: bütün karelerde aynı harita)
            use("sr_hot")
            bindSsbo(0, refUp.buf); bindImage(0, srHot, GLES31.GL_WRITE_ONLY, GLES30.GL_R32F)
            u2i("uRawSize", W, H); u1i("uStride", refUp.stride); u4f("uBlack", refMeta.black)
            u1f("uInvRange", 1f / refMeta.range); u1f("uRatio", HOT_RATIO); u1f("uFloor", HOT_FLOOR)
            dispatch(W, H)
            srPass(refUp, isRef = true)
        } else if (wiener) {
            // Ağırlık 1; Wiener'de her kare pencereli olarak tam ağırlıkla eklendiğinden sonuç bitirmede
            // birleştirilen kare sayısına bölünür (uNorm)
            use("clear")
            bindSsbo(3, acc); bindSsbo(4, wsum)
            u2i("uSize", qw, qh); u1f("uWeight", 1f)
            dispatch(qw, qh)
            wienerPass(refUp, refOnly = true)
        } else {
            use("merge_init")
            bindSsbo(0, refUp.buf); bindSsbo(3, acc); bindSsbo(4, wsum)
            u2i("uSize", qw, qh); u1i("uStride", refUp.stride); u4f("uBlack", refMeta.black); u1f("uInvRange", 1f / refMeta.range)
            dispatch(qw, qh)
        }
        glCheck("başlangıç")

        // Diğer kareler: hizala, birleştir, sil
        var stop = false
        fun mergeOne(u: Up) {
            try {
                if (stop) return
                // Deneme: birleştirme kapalı, yalnız referans kare (diğerleri silinir)
                if (!st.merge) return
                if (hotMask != 0) astroFix(u, hotMask)
                pyramid(u, gAlt)
                align()
                if (sr) alignSub()
                if (astro && st.astroSky) skyModel()
                GLES20.glFinish()
                if (oomPending("hizalama, kare ${merged + 1}")) { stop = true; return }
                if (sr) {
                    srPass(u, isRef = false)
                } else if (wiener) {
                    wienerPass(u, refOnly = false)
                } else {
                    val m = u.meta
                    use("merge")
                    bindSampler(0, gRef[0]); bindSampler(1, gAlt[0])
                    bindSsbo(0, u.buf); bindSsbo(2, aligns[0]); bindSsbo(3, acc); bindSsbo(4, wsum)
                    u2i("uSize", qw, qh); u1i("uStride", u.stride); u4f("uBlack", m.black); u1f("uInvRange", 1f / m.range)
                    u1f("uExpScale", (refMeta.exposure / m.exposure).toFloat())
                    u2i("uTiles", tiles[0][0], tiles[0][1]); u1i("uTile", TILE[0])
                    u2f("uNoise", s.toFloat(), o.toFloat()); u2f("uThresh", THRESH_LO, THRESH_HI)
                    dispatch(qw, qh)
                }
                GLES20.glFinish()
                if (oomPending("birleştirme, kare ${merged + 1}")) { stop = true; return }
                merged++
            } finally {
                deleteBuffer(u.buf)
            }
        }
        for (u in initial) mergeOne(u)
        while (!stop) mergeOne(next() ?: break)
        onStreamEnd()
        deleteBuffer(refUp.buf)
        if (hotMask != 0) deleteTexture(hotMask)
        if (shiftMap != 0) { deleteBuffer(shiftMap); deleteBuffer(clsBuf) }
        if (astro) Log.i(TAG, "Astro: gök/yer ayrımı ${segFrames}/${merged - 1} karede")
        if (stop) job.note = "GPU belleği doldu, $merged kareyle devam edildi"
        val n = merged
        job.mergedCount = n
        // Portre: odak kareleri (yakın, uzak) → blok derinliği. Piramitler ve hizalama hâlâ bellekte;
        // kareler genelde birleştirme sürerken gelmiş olur.
        var depth: PtDepth? = null
        if (ptS != null) {
            val pl = pj!!.portrait!!
            val t0 = SystemClock.elapsedRealtime()
            val fr = pj.awaitFocus(Portrait.FOCUS_TIMEOUT_MS)
            Log.i(TAG, "Portre: odak kareleri ${if (fr != null) "geldi" else "gelmedi"}, bekleme ${SystemClock.elapsedRealtime() - t0} ms")
            if (fr == null) {
                pj.portraitNote = if (pj.focusFailed) "portre: odak kareleri çekilemedi" else "portre: odak kareleri gelmedi"
            } else {
                val frames = listOf(fr.first, fr.second)
                val en = arrayOfNulls<FloatArray>(2)
                val xs = FloatArray(2)
                try {
                    for ((i, f) in frames.withIndex()) {
                        xs[i] = f.result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: if (i == 0) pl.near else pl.far
                        clearGlErrors()
                        val u = upload(info, f, job.zoom)
                        try { f.image.close() } catch (_: Exception) {}
                        try {
                            pyramid(u, gAlt)
                            align()
                            en[i] = focusEnergy(gAlt, true)
                        } finally {
                            deleteBuffer(u.buf)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Portre: odak kareleri işlenemedi", e)
                    clearGlErrors()
                    pj.portraitNote = if (e is GpuOomException) "portre: GPU belleği yetmedi" else "portre: odak kareleri işlenemedi"
                } finally {
                    frames.forEach { try { it.image.close() } catch (_: Exception) {} }
                }
                val xS = refRes.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: pl.subject
                val eN = en[0]; val eF = en[1]
                Log.i(TAG, String.format(Locale.US, "Portre: odak S %.2f, N %.2f, F %.2f D (plan %.2f / %.2f / %.2f)",
                    xS, xs[0], xs[1], pl.subject, pl.near, pl.far))
                if (eN != null && eF != null) {
                    if (xs[0] - xS < 0.05f || xS - xs[1] < 0.05f) {
                        pj.portraitNote = "portre: lens istenen odağa gitmedi"
                    } else {
                        val est = FloatArray(pbw * pbh); val conf = FloatArray(pbw * pbh)
                        Portrait.estimate(ptS, eN, eF, xS, xs[0], xs[1], pbw, pbh, est, conf)
                        depth = PtDepth(est, conf, pbw, pbh, xS, xs[0], xs[1])
                        Log.i(TAG, "Portre: güvenilir blok %${Portrait.confidentPercent(conf)} ($pbw x $pbh)")
                    }
                }
            }
        }
        // Bitirmede birleştirilmiş toplam bu katsayıyla çarpılır (Wiener: kare sayısına böl)
        val norm = if (wiener) 1f / n else 1f

        if (sr) {
            use("sr_norm")
            bindSsbo(3, acc); bindSsbo(4, wsum); bindSsbo(6, wch)
            u2i("uSize", aqw, aqh); u1f("uEff", SR_EFF)
            dispatch(aqw, aqh)
            glCheck("süper çözünürlük")
            deleteBuffer(wch); deleteBuffer(flowBuf); deleteTexture(flowTex); deleteTexture(srHot)
            Log.i(TAG, "Süper çözünürlük: $n kare, el titremesi modeli ${fitOk}/${n - 1} karede oturdu")
        }
        // Piramit artık gerekmez (bitirmede bellek açılsın)
        if (dark == null || sr) {
            gRef.forEach { deleteTexture(it) }; gAlt.forEach { deleteTexture(it) }
        }

        // Parlak bölge kurtarma: koyu kareyi referansa hizala, kırpılmış kanalları ondan tamamla
        var clipLevel = 1f
        if (dark != null && (sr || !st.dark)) {
            deleteBuffer(dark.buf)   // süper çözünürlükte koyu kare kullanılmaz (istenmez de)
        } else if (dark != null) {
            try {
                val ratio = (refMeta.exposure / dark.meta.exposure).toFloat()
                pyramid(dark, gAlt)
                align()
                val m = dark.meta
                use("hdr_dark")
                bindSsbo(0, dark.buf); bindSsbo(2, aligns[0]); bindSsbo(3, acc); bindSsbo(4, wsum)
                u2i("uSize", qw, qh); u1i("uStride", dark.stride); u4f("uBlack", m.black); u1f("uInvRange", 1f / m.range)
                u1f("uExpScale", ratio); u2i("uTiles", tiles[0][0], tiles[0][1]); u1i("uTile", TILE[0])
                u1f("uNorm", norm); u2f("uClip", HDR_CLIP_LO, HDR_CLIP_HI)
                dispatch(qw, qh)
                GLES20.glFinish()
                if (oomPending("koyu kare")) {
                    job.note = "koyu kare için GPU belleği yetmedi"
                } else {
                    clipLevel = ratio.coerceAtLeast(1f)
                    (job as? HdrJob)?.darkUsed = true
                    Log.i(TAG, "HDR+: koyu kare birleştirildi, pozlama oranı ${"%.2f".format(Locale.US, ratio)}")
                }
            } finally {
                deleteBuffer(dark.buf)
            }
        }
        val tMerge = SystemClock.elapsedRealtime()

        // Bitirilen görüntü: normalde yüklenen kare; süper çözünürlükte orta bölgenin iki katı
        val fqw = aqw
        val fqh = aqh
        val FW = fqw * 2
        val FH = fqh * 2
        // Bitirilen görüntünün tam RAW'daki yeri: (başlangıç, ölçek); piksel j → başlangıç + (j + 0,5) / ölçek - 0,5
        val srcOx = if (sr) zr[0] else refUp.cx
        val srcOy = if (sr) zr[1] else refUp.cy
        val srcZ = if (sr) 2 else 1

        // Birleştirilmiş DNG (isteğe bağlı; 2x çekimde yok: DNG'nin gölgeleme/bozulma bilgisi tam kareye göre)
        var dng: ByteBuffer? = null
        if (job.saveDng && !zoomed) {
            val out = newBuffer(W.toLong() * H * 2)
            use("dng")
            bindSsbo(3, acc); bindSsbo(4, wsum); bindSsbo(5, out)
            u2i("uSize", qw, qh); u1f("uNorm", norm); u4f("uBlack", refMeta.black); u1f("uRange", refMeta.range); u1f("uWhite", refMeta.white)
            dispatch(qw, qh)
            dng = readBuffer(out, W * H * 2)
            deleteBuffer(out)
        }

        // Gölgeleme + beyaz denge
        val wb = refRes.get(CaptureResult.COLOR_CORRECTION_GAINS)
            ?.let { floatArrayOf(it.red, it.greenEven, it.greenOdd, it.blue) } ?: floatArrayOf(2f, 1f, 1f, 1.8f)
        val shading = shadingTexture(refRes)
        val cfa = cfaColors(info.chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0)
        // Normalleştir + sıcak piksel temizliği (ayrı tampona; komşular okunurken üzerine yazılmasın)
        var clean = newBuffer(fqw.toLong() * fqh * 16)
        use("hotpix")
        bindSsbo(3, acc); bindSsbo(4, wsum); bindSsbo(5, clean)
        // Astro: kusurlu pikseller karelerde düzeltildi; burada tek noktalık temizlik yıldızları silerdi.
        // Kapalıyken eşik 1e9 mutlak tabana çekilir (v0.12; önceki 1e9 oranı siyah altı negatif pikselleri
        // "ölü" sayıp komşu ortalamasıyla değiştiriyor, karanlık gökü hafifçe aydınlatıyordu)
        val hotOn = !astro && st.hotpix
        u2i("uSize", fqw, fqh); u1f("uNorm", norm)
        u1f("uRatio", if (hotOn) HOT_RATIO else 1f); u1f("uFloor", if (hotOn) HOT_FLOOR else 1.0e9f)
        dispatch(fqw, fqh)
        deleteBuffer(acc)
        glCheck("sıcak piksel")

        // Uzaysal gürültü azaltma (Wiener'de piksel başına ağırlık yok: etkin kare sayısı sabit)
        val tDn = SystemClock.elapsedRealtime()
        val neff = if (wiener) (DN_WIENER_EFF * n).coerceAtLeast(1f) else 0f
        val dnStrength = if (st.denoise) info.profile.denoise else 0f
        if (dnStrength > 0f) {
            val d = denoise(clean, wsum, fqw, fqh, cfa, s.toFloat(), o.toFloat(), neff, dnStrength)
            if (d == null) { if (job.note == null) job.note = "gürültü azaltma atlandı" } else clean = d
        }
        deleteBuffer(wsum)
        val tDnEnd = SystemClock.elapsedRealtime()

        // Yanal renk sapması (v0.9): ölçüm gölgeleme ve beyaz dengeden önce (kanal kazancını model yutar;
        // kırpılmış pikseller ham değerden ayıklanır), düzeltme sonra (gri kenarda renk farkı sıfır olsun)
        val srcMap = floatArrayOf(srcOx.toFloat(), srcOy.toFloat(), srcZ.toFloat())
        val caModel = if (info.profile.correctCa && st.ca) {
            chromaModel(info, refRes, clean, fqw, fqh, cfa, srcMap, refUp.fullW, refUp.fullH, 0.95f * clipLevel, zoomed)
        } else null
        val tCaEnd = SystemClock.elapsedRealtime()

        use("prep")
        bindSampler(0, shading.first); bindSsbo(3, clean)
        u2i("uSize", fqw, fqh); u4i("uCfa", cfa); u4f("uWb", wb); u2f("uMapSize", shading.second.toFloat(), shading.third.toFloat())
        u1f("uClip", clipLevel)
        // Görüntünün tam sensördeki yeri (gölgeleme haritası tam sensöre göre)
        u4f("uRegion", floatArrayOf(
            srcOx.toFloat() / refUp.fullW, srcOy.toFloat() / refUp.fullH,
            FW.toFloat() / srcZ / refUp.fullW, FH.toFloat() / srcZ / refUp.fullH))
        dispatch(fqw, fqh)
        if (caModel != null) {
            val fixedBuf = applyCa(clean, fqw, fqh, cfa, srcMap, caModel)
            if (fixedBuf != null) { clean = fixedBuf; job.caFixed = caModel.source }
            else if (job.note == null) job.note = "renk sapması düzeltmesi atlandı"
        }
        val tCaFix = SystemClock.elapsedRealtime()

        // Mor saçak bastırma (v0.10): gölgeleme, beyaz denge ve yanal renk sapması düzeltmesinden sonra
        if (!astro && st.fringe && info.profile.purpleFringe > 0f) {
            val neffPf = (if (wiener) DN_WIENER_EFF * n else 0.7f * n).coerceAtLeast(1f) *
                (if (dnStrength > 0f) 9f else 1f)   // gürültü azaltma renk gürültüsünü ~3 kat (std) azaltır
            val cnt = purpleFringe(clean, fqw, fqh, cfa, wb, s.toFloat(), o.toFloat(), neffPf,
                PF_RADIUS * srcZ, info.profile.purpleFringe)
            if (cnt == null) { if (job.note == null) job.note = "mor saçak bastırma atlandı" }
            else job.fringeFixed = cnt
        }
        val tPf = SystemClock.elapsedRealtime()

        // Demozaik, renk, ton
        val ccm = refRes.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { t ->
            FloatArray(9) { k -> t.getElement(k % 3, k / 3).toFloat() }
        } ?: floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val boost = (refRes.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100) / 100f
        val gain = boost * extraGain * BASE_GAIN

        // Yerel ton eşleme: yarım çözünürlüklü kazanç haritası (olmazsa 1x1, değer 1)
        val tLtm = SystemClock.elapsedRealtime()
        val prof = info.profile
        val isNight = (job as? NightJob)?.night == true
        val exps = floatArrayOf(LTM_SHORT, 1f, if (isNight) prof.ltmLongNight else prof.ltmLong)
        val gainMap = (if (st.ltm) localToneMap(clean, fqw, fqh, cfa, ccm, gain, exps)
            ?: Triple(constTexture(1f), 1, 1).also { if (job.note == null) job.note = "yerel ton eşleme atlandı" }
            else Triple(constTexture(1f), 1, 1))
        val tLtmEnd = SystemClock.elapsedRealtime()

        val rgb = newTexture(FW, FH, GLES30.GL_RGBA8)
        use("demosaic")
        bindSsbo(3, clean); bindImage(0, rgb, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA8)
        bindSampler(0, gainMap.first)
        u2i("uSize", FW, FH); u4i("uCfa", cfa); uMat3RowMajor("uCcm", ccm); u1f("uGain", gain)
        u1f("uShoulder", SHOULDER); u1f("uContrast", prof.contrast); u1f("uSat", prof.saturation)
        u2i("uGainSize", gainMap.second, gainMap.third)
        dispatch(FW, FH)
        deleteBuffer(clean)
        deleteTexture(gainMap.first)
        glCheck("demozaik")

        // Portre (v0.13): derinlik doldurma, bulanıklık (demozaikten sonra, sRGB görüntüde; çıktıdan önce:
        // bozulma düzeltmesi ve döndürme bulanık görüntüye de uygulanır)
        var rgbFinal = rgb
        var depthMap: Bitmap? = null
        if (depth != null) {
            val tPt = SystemClock.elapsedRealtime()
            try {
                val r = portraitRender(job as HdrJob, depth, rgb, FW, FH, srcOx, srcOy, srcZ, refUp.cx, refUp.cy, zoomed)
                rgbFinal = r.first
                depthMap = r.second
            } catch (e: Exception) {
                Log.w(TAG, "Portre bulanıklığı yapılamadı", e)
                clearGlErrors()
                (job as HdrJob).portraitNote = if (e is GpuOomException) "portre: GPU belleği yetmedi" else "portre bulanıklığı yapılamadı"
            }
            if (rgbFinal != rgb) deleteTexture(rgb)
            Log.i(TAG, "Portre: bulanıklık ${SystemClock.elapsedRealtime() - tPt} ms")
        }

        // Lens bozulması + yakınlaştırma + keskinleştir + döndür
        // Çıktı: 2x çekimde orta bölge tam RAW boyutunda; normalde bitirilen görüntünün boyutu
        val VW = if (zoomed) refUp.fullW else FW
        val VH = if (zoomed) refUp.fullH else FH
        val rot = job.rotation
        val ow = if (rot == 90 || rot == 270) VH else VW
        val oh = if (rot == 90 || rot == 270) VW else VH
        val dist = if (prof.correctDistortion && st.distort) Distortion.forFrame(info, refRes, refUp.fullW, refUp.fullH, DISTORT_MIN_SCALE) else null
        if (dist != null) job.distortionFixed = true
        val viewOx = if (zoomed) zr[0] else 0
        val viewOy = if (zoomed) zr[1] else 0
        val viewZ = if (zoomed) 2 else 1
        val exact = dist == null && viewOx == srcOx && viewOy == srcOy && viewZ == srcZ && VW == FW && VH == FH
        val out = newBuffer(ow.toLong() * oh * 4)
        use("output")
        bindImage(0, rgbFinal, GLES31.GL_READ_ONLY, GLES30.GL_RGBA8); bindSsbo(5, out)
        u2i("uSrcSize", FW, FH); u2i("uOutSize", ow, oh); u2i("uVirtSize", VW, VH)
        u1i("uRot", rot); u1f("uSharp", if (!st.sharpen) 0f else prof.sharpen * if (zoomed) ZOOM_SHARPEN else 1f)
        u1i("uExact", if (exact) 1 else 0)
        GLES20.glUniform3f(loc("uView"), viewOx.toFloat(), viewOy.toFloat(), viewZ.toFloat())
        GLES20.glUniform3f(loc("uSrcMap"), srcOx.toFloat(), srcOy.toFloat(), srcZ.toFloat())
        u1i("uDistort", if (dist != null) 1 else 0)
        if (dist != null) {
            u4f("uK", floatArrayOf(dist.k[0], dist.k[1], dist.k[2], dist.scale))
            u2f("uP", dist.k[3], dist.k[4])
            u2f("uCenter", dist.cx, dist.cy); u2f("uNormInv", 1f / dist.nx, 1f / dist.ny)
        }
        dispatch(ow, oh)
        glCheck("çıktı")
        val bmp = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        mapBuffer(out, ow * oh * 4) { bmp.copyPixelsFromBuffer(it) }
        val tEnd = SystemClock.elapsedRealtime()
        Log.i(TAG, "${job.label} $n kare: birleştirme ${tMerge - tUp} ms, gürültü azaltma ${tDnEnd - tDn} ms, " +
            "renk sapması ölçümü ${tCaEnd - tDnEnd} ms, düzeltmesi ${tCaFix - tCaEnd} ms (gölgeleme dahil), " +
            "mor saçak ${tPf - tCaFix} ms (${job.fringeFixed} dörtlü), " +
            "ton eşleme ${tLtmEnd - tLtm} ms, bitirme ${tEnd - tMerge} ms")
        return HdrOutput(bmp, dng, W, H, n, depthMap)
    }

    /** Portre: blok derinliği (ölçülen), güven ve karelerin odak konumu (diyoptri). */
    private class PtDepth(val est: FloatArray, val conf: FloatArray, val bw: Int, val bh: Int,
                          val xS: Float, val xN: Float, val xF: Float)

    /**
     * Portre bulanıklığı. [rgb]: demozaiklenmiş görüntü (sRGB, FW x FH). Görüntü pikseli j → tam sensörde
     * src + (j + 0,5) / srcZ - 0,5; blok b → yüklenen karede (cx, cy) gri piksel b·BLOCK ... (pt_guide uMap).
     * Döner: yeni görüntü dokusu (bulanıklık kapalıysa ya da derinlik yoksa [rgb]) ve derinlik haritası.
     */
    private fun portraitRender(job: HdrJob, d: PtDepth, rgb: Int, fw: Int, fh: Int, srcOx: Int, srcOy: Int, srcZ: Int,
                               cx: Int, cy: Int, zoomed: Boolean): Pair<Int, Bitmap?> {
        val st = job.steps
        val bw = d.bw; val bh = d.bh
        val B = Portrait.BLOCK
        // Blok merkezi: yüklenen karede 2·b·B + B - 0,5 → görüntü pikseli
        val mapX = (cx - srcOx + B) * srcZ - 0.5f
        val mapY = (cy - srcOy + B) * srcZ - 0.5f
        val mapZ = 2f * B * srcZ
        val umap = floatArrayOf(mapX, mapY, mapZ, mapZ)

        // Blok renkleri (kılavuz)
        val gbuf = newBuffer(bw.toLong() * bh * 16)
        use("pt_guide")
        bindImage(0, rgb, GLES31.GL_READ_ONLY, GLES30.GL_RGBA8); bindSsbo(7, gbuf)
        u2i("uImgSize", fw, fh); u2i("uBlocks", bw, bh); u4f("uMap", umap)
        dispatch(bw, bh, 8)
        glCheck("portre renk kılavuzu")
        val guide = FloatArray(bw * bh * 4)
        mapBuffer(gbuf, bw * bh * 16) { it.asFloatBuffer().get(guide) }

        // Doldurma (CPU)
        val t0 = SystemClock.elapsedRealtime()
        val filled = if (st.portraitFill) Portrait.fill(d.est, d.conf, guide, bw, bh) else d.est.copyOf()
        Log.i(TAG, "Portre: doldurma ${SystemClock.elapsedRealtime() - t0} ms")
        val pct = Portrait.confidentPercent(d.conf)
        val map = Portrait.debugBitmap(d.est, d.conf, filled ?: d.est, bw, bh, d.xN * 1.25f, job.rotation)
        val dist = if (d.xS > 0.01f) 1f / d.xS else 0f
        val where = if (dist > 0f) String.format(Locale("tr"), "özne %.1f m", dist) else "özne uzakta"
        if (filled == null || pct < 3) {
            job.portraitNote = "portre: derinlik ölçülemedi (doku az, %$pct)"
            deleteBuffer(gbuf)
            return Pair(rgb, map)
        }
        if (!st.portrait) {
            job.portraitNote = "$where · derinlik %$pct · bulanıklık kapalı"
            deleteBuffer(gbuf)
            return Pair(rgb, map)
        }

        // Bulanıklık yarıçapı: sonsuzdaki arka plan için rInf; odaktan TOL içinde 0
        val dS = d.xS
        val dz = Portrait.TOL * dS
        val far = (dS / Portrait.FAR_SUBJECT).coerceAtMost(1f)
        val rInf = Portrait.BLUR * fw * (if (zoomed) Portrait.BLUR_ZOOM else 1f) * far
        val coc = floatArrayOf(dS, dz, 1f / (dS - dz), Portrait.REL_MAX)
        val jbu = floatArrayOf(1f / (2f * Portrait.JBU_SIGMA_S * Portrait.JBU_SIGMA_S), 1f / (2f * Portrait.JBU_SIGMA_R * Portrait.JBU_SIGMA_R))
        val dHost = ByteBuffer.allocateDirect(bw * bh * 4).order(ByteOrder.nativeOrder())
        dHost.asFloatBuffer().put(filled)
        dHost.position(0)
        val dbuf = newBuffer(bw.toLong() * bh * 4, dHost)

        // Çeyrek çözünürlük: renk (doğrusal) + işaretli yarıçap
        val qW = (fw + 3) / 4; val qH = (fh + 3) / 4
        val q = newTexture(qW, qH, GLES30.GL_RGBA16F)
        use("pt_coc")
        bindImage(0, rgb, GLES31.GL_READ_ONLY, GLES30.GL_RGBA8); bindImage(1, q, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
        bindSsbo(6, dbuf); bindSsbo(7, gbuf)
        u2i("uImgSize", fw, fh); u2i("uQSize", qW, qH); u2i("uBlocks", bw, bh); u4f("uMap", umap)
        u2f("uJbu", jbu[0], jbu[1]); u4f("uCoc", coc); u1f("uRInf", rInf / 4f); u1f("uBoost", Portrait.BOOST)
        u1f("uZTol", Portrait.Z_TOL * dS)
        dispatch(qW, qH)
        glCheck("portre çeyrek görüntü")

        // Karo başına en büyük yarıçap
        val tile = maxOf(8, kotlin.math.ceil(rInf / 4f * Portrait.REL_MAX).toInt())
        val tw = (qW + tile - 1) / tile; val th = (qH + tile - 1) / tile
        val tmax = newTexture(tw, th, GLES30.GL_R32F)
        use("pt_tilemax")
        bindSampler(0, q); bindImage(0, tmax, GLES31.GL_WRITE_ONLY, GLES30.GL_R32F)
        u2i("uQSize", qW, qH); u2i("uTiles", tw, th); u1i("uTile", tile)
        dispatch(tw, th, 8)

        // Disk bulanıklığı + küçük yarıçaplı yumuşatma (örnek greni)
        val b1 = newTexture(qW, qH, GLES30.GL_RGBA16F)
        use("pt_bokeh")
        bindSampler(0, q); bindSampler(1, tmax); bindImage(0, b1, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
        u2i("uQSize", qW, qH); u2i("uTiles", tw, th); u1i("uTile", tile); u1i("uTaps", Portrait.TAPS); u1f("uScale", 1f)
        dispatch(qW, qH)
        glCheck("portre bulanıklık")
        deleteTexture(q)
        val b2 = newTexture(qW, qH, GLES30.GL_RGBA16F)
        use("pt_bokeh")
        bindSampler(0, b1); bindSampler(1, tmax); bindImage(0, b2, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
        u2i("uQSize", qW, qH); u2i("uTiles", tw, th); u1i("uTile", tile); u1i("uTaps", Portrait.TAPS2); u1f("uScale", Portrait.SCALE2)
        dispatch(qW, qH)
        deleteTexture(b1); deleteTexture(tmax)

        // Tam çözünürlükte birleştirme
        val outTex = newTexture(fw, fh, GLES30.GL_RGBA8)
        use("pt_comp")
        bindImage(0, rgb, GLES31.GL_READ_ONLY, GLES30.GL_RGBA8); bindImage(1, outTex, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA8)
        bindSampler(0, b2); bindSsbo(6, dbuf); bindSsbo(7, gbuf)
        u2i("uImgSize", fw, fh); u2i("uQSize", qW, qH); u2i("uBlocks", bw, bh); u4f("uMap", umap)
        u2f("uJbu", jbu[0], jbu[1]); u4f("uCoc", coc); u1f("uRInf", rInf)
        u2f("uSharp", Portrait.SHARP0, Portrait.SHARP1)
        dispatch(fw, fh)
        glCheck("portre birleştirme")
        deleteTexture(b2); deleteBuffer(dbuf); deleteBuffer(gbuf)
        job.portraitDone = true
        job.portraitNote = "$where · derinlik %$pct" + if (far < 1f) " · özne uzak, bulanıklık az" else ""
        Log.i(TAG, String.format(Locale.US, "Portre: rInf %.1f px, karo %d, odak %.2f D", rInf, tile, dS))
        return Pair(outTex, map)
    }

    /**
     * Süper çözünürlük: karo kaydırmalarına (x, y, güven, -) el titremesi modeli (afin: öteleme + küçük
     * dönme/ölçek/eğilme) oturtur. Modelden [SR_FIT_KEEP]'ten çok sapan ya da güvensiz (dokusuz, tek yönlü
     * dokulu) karoların kaydırması modelinkiyle değiştirilir: tekrarlayan desenlerde (çizgili kumaş, pencere
     * dizisi) karo eşleştirmesi bir periyot kayabilir, model kaymaz. Gerçekten hareket eden nesnede model
     * yanlış olur; o zaman birleştirmedeki sağlamlık denetimi o kareyi orada dışarıda bırakır.
     * Model oturmazsa (çok az güvenilir karo) kaydırmalar olduğu gibi kalır ve false döner.
     */
    private fun fitFlow(fl: FloatArray, tw: Int, th: Int, tile: Int): Boolean {
        val n = tw * th
        val px = FloatArray(n); val py = FloatArray(n)
        var mxs = 0.0; var mys = 0.0
        for (i in 0 until n) {
            px[i] = (i % tw) * tile + tile / 2f - 0.5f; py[i] = (i / tw) * tile + tile / 2f - 0.5f
            mxs += px[i]; mys += py[i]
        }
        mxs /= n; mys /= n
        var sc = 0.0
        for (i in 0 until n) sc += (px[i] - mxs) * (px[i] - mxs)
        sc = kotlin.math.sqrt(sc / n).coerceAtLeast(1.0)
        val u = DoubleArray(n) { (px[it] - mxs) / sc }
        val v = DoubleArray(n) { (py[it] - mys) / sc }
        val w = BooleanArray(n) { fl[it * 4 + 2] > SR_MIN_CONF }
        val ax = DoubleArray(3); val ay = DoubleArray(3)
        for (thr in doubleArrayOf(4.0, 1.0, 0.5, 0.25, 0.25)) {
            if (w.count { it } < 12) return false
            // Ağırlıklı en küçük kareler: [1 u v] · a = f
            val m = DoubleArray(9); val bx = DoubleArray(3); val by = DoubleArray(3)
            for (i in 0 until n) {
                if (!w[i]) continue
                val r = doubleArrayOf(1.0, u[i], v[i])
                for (a in 0..2) {
                    for (b in 0..2) m[a * 3 + b] += r[a] * r[b]
                    bx[a] += r[a] * fl[i * 4]; by[a] += r[a] * fl[i * 4 + 1]
                }
            }
            if (!solve3(m, bx, ax) || !solve3(m, by, ay)) return false
            for (i in 0 until n) {
                val ex = ax[0] + ax[1] * u[i] + ax[2] * v[i] - fl[i * 4]
                val ey = ay[0] + ay[1] * u[i] + ay[2] * v[i] - fl[i * 4 + 1]
                w[i] = fl[i * 4 + 2] > SR_MIN_CONF && ex * ex + ey * ey < thr * thr
            }
        }
        if (w.count { it } < 12) return false
        var replaced = 0
        for (i in 0 until n) {
            val mx = (ax[0] + ax[1] * u[i] + ax[2] * v[i]).toFloat()
            val my = (ay[0] + ay[1] * u[i] + ay[2] * v[i]).toFloat()
            val dx = fl[i * 4] - mx; val dy = fl[i * 4 + 1] - my
            if (fl[i * 4 + 2] <= SR_MIN_CONF || dx * dx + dy * dy > SR_FIT_KEEP * SR_FIT_KEEP) {
                fl[i * 4] = mx; fl[i * 4 + 1] = my; replaced++
            }
        }
        Log.i(TAG, String.format(Locale.US, "El titremesi modeli: öteleme (%.2f, %.2f) gri px, %d/%d karo uyumlu, %d karo modelden",
            ax[0], ay[0], w.count { it }, n, replaced))
        return true
    }

    /** 3x3 doğrusal sistem (Cramer). Tekilse false. */
    private fun solve3(m: DoubleArray, b: DoubleArray, x: DoubleArray): Boolean {
        fun det(a: DoubleArray) = a[0] * (a[4] * a[8] - a[5] * a[7]) - a[1] * (a[3] * a[8] - a[5] * a[6]) + a[2] * (a[3] * a[7] - a[4] * a[6])
        val d = det(m)
        if (kotlin.math.abs(d) < 1e-9) return false
        for (c in 0..2) {
            val t = m.copyOf()
            for (r in 0..2) t[r * 3 + c] = b[r]
            x[c] = det(t) / d
        }
        return true
    }

    /** Renk sapması modeli: kanal başına (a1, a3) sensör pikseli; merkez tam sensörde. */
    private class CaModel(val r: FloatArray, val b: FloatArray, val cx: Float, val cy: Float, val rmax: Float, val source: String)

    /** Bir kanalın oturtma sonucu: a (a1, a3) ya da null; [negligible]: ölçüldü ama düzeltmeye değmez. */
    private class CaFit(val a: FloatArray?, val negligible: Boolean, val cubic: Boolean, val inliers: Int, val why: String)

    /**
     * Yanal renk sapmasını görüntüden ölçer ([clean]: normalleştirilmiş, gölgeleme/beyaz dengeden önceki
     * Bayer dörtlüleri). Ölçülemeyen kanal için aynı kameranın önceki tam kare ölçümü kullanılır; 2x'te
     * yalnız orta bölge göründüğü için önceki ölçüm varsa doğrudan o. Düzeltilecek bir şey yoksa null.
     */
    private fun chromaModel(info: CameraInfo, refRes: TotalCaptureResult, clean: Int, qw: Int, qh: Int, cfa: IntArray,
                            srcMap: FloatArray, fullW: Int, fullH: Int, sat: Float, zoomed: Boolean): CaModel? {
        if (CA_SHADERS.any { it !in programs }) return null
        val geo = Distortion.geometry(info, refRes, fullW, fullH)
        val cx = geo[0]; val cy = geo[1]
        var rmax = 1f
        for (x in floatArrayOf(0f, fullW - 1f)) for (y in floatArrayOf(0f, fullH - 1f)) {
            rmax = maxOf(rmax, kotlin.math.hypot(x - cx, y - cy))
        }
        val cached = caCache[info.id]
        if (zoomed && cached != null) {
            if (cached.all { it == 0f }) return null
            return CaModel(cached.copyOfRange(0, 2), cached.copyOfRange(2, 4), cx, cy, rmax, "önceki çekimden")
        }
        val tx = (qw - 2 * CA_MARGIN - CA_TILE) / CA_STEP + 1
        val ty = (qh - 2 * CA_MARGIN - CA_TILE) / CA_STEP + 1
        if (tx < 2 || ty < 2) return null
        val nt = tx * ty
        val pos = IntArray(4).also { p -> for (k in 0..3) p[cfa[k]] = k }
        val zero = ByteBuffer.allocateDirect(nt * 16).order(ByteOrder.nativeOrder())
        val st = try { clearGlErrors(); newBuffer(nt * 16L, zero) } catch (e: GpuOomException) {
            Log.w(TAG, "Renk sapması ölçümü atlandı", e); clearGlErrors(); return null
        }
        use("ca_est")
        bindSsbo(3, clean); bindSsbo(6, st)
        u2i("uSize", qw, qh); u4i("uPos", pos)
        GLES20.glUniform3f(loc("uSrcMap"), srcMap[0], srcMap[1], srcMap[2])
        u2f("uCenter", cx, cy); u1i("uTile", CA_TILE); u1i("uStep", CA_STEP); u1i("uMargin", CA_MARGIN)
        u2i("uTiles", tx, ty); u1f("uSat", sat)
        repeat(CA_ITERS) {
            GLES31.glDispatchCompute(tx, ty, 1)
            GLES31.glMemoryBarrier(GLES31.GL_ALL_BARRIER_BITS)
        }
        val raw = FloatArray(nt * 4)
        mapBuffer(st, nt * 16) { it.asFloatBuffer().get(raw) }
        deleteBuffer(st)
        glCheck("renk sapması ölçümü")
        // Karo merkezinin uzaklığı (x) ve ölçümler (dörtlü → sensör pikseli)
        val k = 2f / srcMap[2]
        val xs = FloatArray(nt); val dR = FloatArray(nt); val dB = FloatArray(nt); val sR = FloatArray(nt); val sB = FloatArray(nt)
        for (t in 0 until nt) {
            val ox = CA_MARGIN + (t % tx) * CA_STEP; val oy = CA_MARGIN + (t / tx) * CA_STEP
            val px = srcMap[0] + (ox * 2 + CA_TILE + 0.5f) / srcMap[2] - 0.5f - cx
            val py = srcMap[1] + (oy * 2 + CA_TILE + 0.5f) / srcMap[2] - 0.5f - cy
            xs[t] = kotlin.math.hypot(px, py) / rmax
            dR[t] = raw[t * 4] * k; dB[t] = raw[t * 4 + 1] * k
            sR[t] = if (raw[t * 4 + 2] > 0f) raw[t * 4 + 2] * k else -1f
            sB[t] = if (raw[t * 4 + 3] > 0f) raw[t * 4 + 3] * k else -1f
        }
        val fr = fitCa(xs, dR, sR)
        val fb = fitCa(xs, dB, sB)
        fun desc(n: String, f: CaFit) = if (f.a != null) String.format(Locale.US, "%s köşede %.2f px (a1 %.3f, a3 %.3f, %s, %d karo)",
            n, f.a[0] + f.a[1], f.a[0], f.a[1], if (f.cubic) "kübik" else "doğrusal", f.inliers) else "$n ${f.why} (${f.inliers} karo)"
        Log.i(TAG, "Renk sapması: ${desc("R", fr)}; ${desc("B", fb)}; merkez ($cx, $cy)")

        // Kanal kanal: ölçüldüyse o, ihmal edilebilirse sıfır, ölçülemediyse önceki ölçüm (yoksa sıfır)
        var fromCache = false
        fun pick(f: CaFit, off: Int): FloatArray = when {
            f.a != null -> f.a
            f.negligible -> floatArrayOf(0f, 0f)
            cached != null -> { fromCache = true; cached.copyOfRange(off, off + 2) }
            else -> floatArrayOf(0f, 0f)
        }
        val aR = pick(fr, 0)
        val aB = pick(fb, 2)
        // Önbellek yalnız tam karenin güvenilir ölçümüyle güncellenir (köşelere ulaşan kübik model)
        if (!zoomed) {
            val c = cached?.copyOf() ?: FloatArray(4)
            var upd = false
            if ((fr.a != null && fr.cubic) || fr.negligible) { c[0] = aR[0]; c[1] = aR[1]; upd = true }
            if ((fb.a != null && fb.cubic) || fb.negligible) { c[2] = aB[0]; c[3] = aB[1]; upd = true }
            if (upd) caCache[info.id] = c
        }
        if (aR.all { it == 0f } && aB.all { it == 0f }) return null
        return CaModel(aR, aB, cx, cy, rmax, if (fromCache) "önceki çekimden" else "ölçüldü")
    }

    /**
     * Karo ölçümlerine δ(x) = a1·x + a3·x³ oturtur (ağırlıklı en küçük kareler, sapanları 1 → 0,5 → 0,3 px
     * eşikle ayıklayarak). Uyumlu karolar x = [CA_CUBIC_X]'e ulaşmıyorsa yalnız doğrusal terim.
     */
    private fun fitCa(x: FloatArray, d: FloatArray, sig: FloatArray): CaFit {
        val n = x.size
        val ok = BooleanArray(n) { sig[it] > 0f && sig[it] < CA_SIG_MAX && x[it] > 0.05f }
        if (ok.count { it } < CA_MIN_TILES) return CaFit(null, false, false, ok.count { it }, "az karo")
        val w = DoubleArray(n) { 1.0 / (sig[it] * sig[it] + CA_SIG_FLOOR * CA_SIG_FLOOR) }
        val inl = ok.copyOf()
        var a1 = 0.0; var a3 = 0.0; var cubic = true
        for (thr in doubleArrayOf(1.0, 0.5, 0.3, 0.3)) {
            if (inl.count { it } < CA_MIN_TILES) return CaFit(null, false, false, inl.count { it }, "az uyumlu karo")
            var xm = 0f
            for (i in 0 until n) if (inl[i]) xm = maxOf(xm, x[i])
            cubic = xm >= CA_CUBIC_X
            var m11 = 0.0; var m13 = 0.0; var m33 = 0.0; var b1 = 0.0; var b3 = 0.0
            for (i in 0 until n) {
                if (!inl[i]) continue
                val u = x[i].toDouble(); val u3 = u * u * u
                m11 += w[i] * u * u; m13 += w[i] * u * u3; m33 += w[i] * u3 * u3
                b1 += w[i] * u * d[i]; b3 += w[i] * u3 * d[i]
            }
            if (cubic) {
                val det = m11 * m33 - m13 * m13
                if (kotlin.math.abs(det) < 1e-12) return CaFit(null, false, false, 0, "tekil")
                a1 = (b1 * m33 - b3 * m13) / det; a3 = (m11 * b3 - m13 * b1) / det
            } else {
                if (m11 < 1e-12) return CaFit(null, false, false, 0, "tekil")
                a1 = b1 / m11; a3 = 0.0
            }
            for (i in 0 until n) {
                val u = x[i].toDouble()
                val r = d[i] - (a1 * u + a3 * u * u * u)
                inl[i] = ok[i] && kotlin.math.abs(r) < maxOf(thr, 3.0 * sig[i])
            }
        }
        val cnt = inl.count { it }
        if (cnt < CA_MIN_TILES) return CaFit(null, false, false, cnt, "az uyumlu karo")
        val corner = a1 + a3
        if (!corner.isFinite() || kotlin.math.abs(corner) > CA_MAX || kotlin.math.abs(a1 + 3 * a3) > 3 * CA_MAX) {
            return CaFit(null, false, cubic, cnt, String.format(Locale.US, "şüpheli (köşede %.2f px)", corner))
        }
        var peak = 0.0
        for (i in 0..20) { val u = i / 20.0; peak = maxOf(peak, kotlin.math.abs(a1 * u + a3 * u * u * u)) }
        if (peak < CA_MIN) return CaFit(null, true, cubic, cnt, "ihmal edilebilir")
        return CaFit(floatArrayOf(a1.toFloat(), a3.toFloat()), false, cubic, cnt, "")
    }

    /**
     * Renk sapmasını düzeltir ([clean]: gölgeleme ve beyaz dengesi uygulanmış Bayer). Dönen: yeni tampon
     * ([clean] silinmiş olur) ya da GPU belleği yetmezse null ([clean] değişmez).
     */
    private fun applyCa(clean: Int, qw: Int, qh: Int, cfa: IntArray, srcMap: FloatArray, m: CaModel): Int? {
        var dif = 0
        var out = 0
        try {
            clearGlErrors()
            dif = newBuffer(qw.toLong() * qh * 8)
            out = newBuffer(qw.toLong() * qh * 16)
        } catch (e: GpuOomException) {
            Log.w(TAG, "Renk sapması düzeltmesi atlandı", e)
            if (dif != 0) deleteBuffer(dif)
            clearGlErrors()
            return null
        }
        val pos = IntArray(4).also { p -> for (k in 0..3) p[cfa[k]] = k }
        for (name in arrayOf("ca_diff", "ca_fix")) {
            use(name)
            bindSsbo(3, clean); bindSsbo(4, dif); bindSsbo(5, if (name == "ca_diff") dif else out)
            u2i("uSize", qw, qh); u4i("uPos", pos)
            GLES20.glUniform3f(loc("uSrcMap"), srcMap[0], srcMap[1], srcMap[2])
            u2f("uCenter", m.cx, m.cy); u1f("uRInv", 1f / m.rmax)
            u2f("uCoefR", m.r[0], m.r[1]); u2f("uCoefB", m.b[0], m.b[1])
            dispatch(qw, qh)
        }
        glCheck("renk sapması düzeltmesi")
        deleteBuffer(dif)
        deleteBuffer(clean)
        return out
    }

    /**
     * Mor saçak bastırma ([clean]: gölgeleme ve beyaz dengesi uygulanmış Bayer dörtlüleri, yerinde).
     * Dönen: belirgin düzeltilen (w > 0,25) dörtlü sayısı; GPU belleği yetmezse null.
     * [s], [o]: normalleştirilmiş ham sinyalin gürültü modeli; [neff]: etkin kare sayısı.
     */
    private fun purpleFringe(clean: Int, qw: Int, qh: Int, cfa: IntArray, wb: FloatArray, s: Float, o: Float,
                             neff: Float, radius: Int, strength: Float): Int? {
        if (PF_SHADERS.any { it !in programs }) return null
        var hor = 0
        var near = 0
        var cnt = 0
        try {
            clearGlErrors()
            hor = newBuffer(qw.toLong() * qh * 4)
            near = newBuffer(qw.toLong() * qh * 4)
            cnt = newBuffer(16, ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder()))
        } catch (e: GpuOomException) {
            Log.w(TAG, "Mor saçak bastırma atlandı", e)
            if (hor != 0) deleteBuffer(hor)
            if (near != 0) deleteBuffer(near)
            clearGlErrors()
            return null
        }
        val pos = IntArray(4).also { p -> for (k in 0..3) p[cfa[k]] = k }
        // Beyaz düzeyi: kırpılan ham piksel prep.comp'ta en düşük kazanca (genelde yeşil) çekilir
        val white = PF_BRIGHT * minOf(minOf(wb[0], wb[1]), minOf(wb[2], wb[3]))
        val wbB = wb[3]
        use("pf_near")
        bindSsbo(3, clean); bindSsbo(4, hor)
        u2i("uSize", qw, qh); u4i("uPos", pos); u1f("uBright", white); u1i("uRad", radius)
        dispatch(qw, qh)
        use("pf_vert")
        bindSsbo(4, hor); bindSsbo(5, near)
        u2i("uSize", qw, qh); u1i("uRad", radius)
        dispatch(qw, qh)
        deleteBuffer(hor)
        use("pf_fix")
        bindSsbo(3, clean); bindSsbo(5, near); bindSsbo(6, cnt)
        u2i("uSize", qw, qh); u4i("uPos", pos); u1f("uBright", white)
        u1f("uStrength", strength.coerceIn(0f, 1f))
        u4f("uHue", floatArrayOf(PF_HUE_LO0, PF_HUE_LO1, PF_HUE_HI0, PF_HUE_HI1))
        u2f("uSat", PF_SAT0, PF_SAT1)
        u2f("uDark", PF_DARK0, PF_DARK1)
        val k2 = PF_NOISE_K * PF_NOISE_K / neff
        u2f("uNoise", k2 * s * wbB, k2 * o * wbB * wbB)
        u1i("uDist", radius + 2); u2f("uObj", PF_OBJ0, PF_OBJ1); u1f("uFarNear", PF_FAR_NEAR)
        dispatch(qw, qh)
        glCheck("mor saçak bastırma")
        var count = 0
        mapBuffer(cnt, 4) { count = it.getInt(0) }
        deleteBuffer(near)
        deleteBuffer(cnt)
        return count
    }

    /**
     * Uzaysal gürültü azaltma (tek kare içinde). [clean]: normalleştirilmiş Bayer dörtlüleri.
     * 1) dörtlüler parlaklık + renk farkına çevrilir, 2) parlaklıkta yerel benzerlik ortalaması (NLM),
     * 3) renk farklarında geniş, kenar korumalı ortalama ve Bayer'e geri dönüş.
     * [neff]: etkin kare sayısı (0: piksel başına [wsum]). Dönen: temizlenmiş verinin tamponu ([clean]
     * silinmiş olur); shader yoksa ya da GPU belleği yetmezse null ([clean] değişmeden kalır).
     */
    private fun denoise(clean: Int, wsum: Int, qw: Int, qh: Int, cfa: IntArray, s: Float, o: Float,
                        neff: Float, strength: Float): Int? {
        if (DENOISE_SHADERS.any { it !in programs }) return null
        var tmp = 0
        var yTex = 0
        try {
            // Bellek önce ayrılır: yetmezse veriye dokunulmadan vazgeçilir
            clearGlErrors()
            tmp = newBuffer(qw.toLong() * qh * 16)
            yTex = newTexture(qw, qh, GLES30.GL_R32F)
        } catch (e: GpuOomException) {
            Log.w(TAG, "Gürültü azaltma atlandı", e)
            if (tmp != 0) deleteBuffer(tmp)
            clearGlErrors()
            return null
        }
        use("dn_prep")
        bindSsbo(3, clean); bindSsbo(5, tmp); bindImage(0, yTex, GLES31.GL_WRITE_ONLY, GLES30.GL_R32F)
        u2i("uSize", qw, qh); u4i("uCfa", cfa)
        dispatch(qw, qh)

        use("dn_luma")
        bindSampler(0, yTex); bindSsbo(5, tmp); bindSsbo(4, wsum); bindSsbo(3, clean)
        u2i("uSize", qw, qh); u2f("uNoise", s, o); u1f("uNeff", neff)
        u1f("uH", DN_LUMA_H * strength); u1i("uRadius", DN_RADIUS); u1f("uKeep", DN_KEEP)
        dispatch(qw, qh)

        use("dn_chroma")
        bindSsbo(3, clean); bindSsbo(4, wsum); bindSsbo(5, tmp)
        u2i("uSize", qw, qh); u4i("uCfa", cfa); u2f("uNoise", s, o); u1f("uNeff", neff)
        u1f("uChroma", DN_CHROMA * strength); u1i("uStep", DN_CHROMA_STEP); u1f("uGuide", DN_GUIDE)
        dispatch(qw, qh)
        glCheck("gürültü azaltma")
        deleteTexture(yTex)
        deleteBuffer(clean)
        return tmp
    }

    /**
     * Yerel ton eşleme (sentetik pozlama birleştirme). [clean]: gölgeleme ve beyaz dengesi uygulanmış
     * Bayer verisi. Dönen: (r32f kazanç dokusu, genişlik, yükseklik); shader yoksa ya da GPU belleği
     * yetmezse null (çekim ton eşlemesiz sürer).
     */
    private fun localToneMap(clean: Int, qw: Int, qh: Int, cfa: IntArray, ccm: FloatArray, gain: Float,
                             exps: FloatArray): Triple<Int, Int, Int>? {
        if (LTM_STRENGTH <= 0f || listOf("ltm_prep", "ltm_down", "ltm_up").any { it !in programs }) return null
        val made = ArrayList<Int>()
        var result: Int? = null
        try {
            clearGlErrors()
            val lw = IntArray(LTM_LEVELS); val lh = IntArray(LTM_LEVELS)
            lw[0] = qw; lh[0] = qh
            var levels = 1
            while (levels < LTM_LEVELS && lw[levels - 1] > 16 && lh[levels - 1] > 16) {
                lw[levels] = (lw[levels - 1] + 1) / 2; lh[levels] = (lh[levels - 1] + 1) / 2; levels++
            }
            fun tex(w: Int, h: Int, f: Int) = newTexture(w, h, f).also { made.add(it) }
            val g = IntArray(levels) { tex(lw[it], lh[it], GLES30.GL_RGBA16F) }
            val wt = IntArray(levels) { tex(lw[it], lh[it], GLES30.GL_RGBA16F) }

            use("ltm_prep")
            bindSsbo(3, clean)
            bindImage(0, g[0], GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
            bindImage(1, wt[0], GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
            u2i("uSize", qw, qh); u4i("uCfa", cfa); uMat3RowMajor("uCcm", ccm); u1f("uGain", gain)
            GLES20.glUniform3f(loc("uExp"), exps[0], exps[1], exps[2])
            u1f("uShoulder", SHOULDER); u1f("uSigma", LTM_SIGMA)
            dispatch(qw, qh)

            use("ltm_down")
            for (l in 1 until levels) {
                bindSampler(0, g[l - 1]); bindSampler(1, wt[l - 1])
                bindImage(0, g[l], GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
                bindImage(1, wt[l], GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
                u2i("uDstSize", lw[l], lh[l]); u2i("uSrcSize", lw[l - 1], lh[l - 1])
                dispatch(lw[l], lh[l])
            }

            // Kabadan inceye birleştirme; en ince katman kazanç haritası
            val r = IntArray(levels)
            use("ltm_up")
            GLES20.glUniform3f(loc("uExp"), exps[0], exps[1], exps[2])
            u1f("uShoulder", SHOULDER); u1f("uStrength", LTM_STRENGTH)
            for (l in levels - 1 downTo 0) {
                r[l] = tex(lw[l], lh[l], GLES30.GL_R32F)
                val top = l == levels - 1
                bindSampler(0, g[l]); bindSampler(2, wt[l])
                bindSampler(1, if (top) g[l] else g[l + 1])
                bindSampler(3, if (top) g[l] else r[l + 1]) // en üstte okunmaz; yazılan doku bağlanmasın
                bindImage(0, r[l], GLES31.GL_WRITE_ONLY, GLES30.GL_R32F)
                u2i("uSize", lw[l], lh[l])
                if (top) u2i("uCSize", lw[l], lh[l]) else u2i("uCSize", lw[l + 1], lh[l + 1])
                u1i("uTop", if (top) 1 else 0); u1i("uFinal", if (l == 0) 1 else 0)
                dispatch(lw[l], lh[l])
                // Bir üst (kaba) katman artık gerekmez
                if (!top) { deleteTexture(r[l + 1]); made.remove(r[l + 1]) }
            }
            GLES20.glFinish()
            if (oomPending("yerel ton eşleme")) return null
            result = r[0]
            return Triple(r[0], qw, qh)
        } catch (e: Exception) {
            // Ton eşleme isteğe bağlı: bellek ya da sürücü sorununda fotoğraf onsuz çıkar
            Log.w(TAG, "Yerel ton eşleme atlandı", e)
            clearGlErrors()
            return null
        } finally {
            for (t in made) if (t != result) deleteTexture(t)
        }
    }

    /** Tek değerli 1x1 r32f doku. */
    private fun constTexture(v: Float): Int {
        val id = newTexture(1, 1, GLES30.GL_R32F)
        val fb = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        fb.put(v).position(0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
        GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, 1, 1, GLES30.GL_RED, GLES20.GL_FLOAT, fb)
        glCheck("sabit doku")
        return id
    }

    /** Lens gölgeleme haritası dokusu (yoksa 1x1 birim). */
    private fun shadingTexture(r: TotalCaptureResult): Triple<Int, Int, Int> {
        val map = r.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
        val cols = map?.columnCount ?: 1
        val rows = map?.rowCount ?: 1
        val data = FloatArray(cols * rows * 4) { 1f }
        map?.copyGainFactors(data, 0)
        val fb = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        fb.put(data).position(0)
        val id = IntArray(1)
        GLES20.glGenTextures(1, id, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id[0])
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, cols, rows, 0, GLES20.GL_RGBA, GLES20.GL_FLOAT, fb)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        glCheck("gölgeleme ${cols}x$rows")
        ownedTextures.add(id[0])
        return Triple(id[0], cols, rows)
    }

    private fun <T> mapBuffer(id: Int, bytes: Int, block: (ByteBuffer) -> T): T {
        GLES20.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, id)
        val mapped = GLES30.glMapBufferRange(GLES31.GL_SHADER_STORAGE_BUFFER, 0, bytes, GLES30.GL_MAP_READ_BIT) as? ByteBuffer
            ?: throw IllegalStateException("Tampon okunamadı (0x${Integer.toHexString(GLES20.glGetError())})")
        try {
            mapped.order(ByteOrder.nativeOrder()).position(0)
            return block(mapped)
        } finally {
            GLES30.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
        }
    }

    private fun readBuffer(id: Int, bytes: Int): ByteBuffer = mapBuffer(id, bytes) { src ->
        ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder()).also { it.put(src); it.flip() }
    }
}

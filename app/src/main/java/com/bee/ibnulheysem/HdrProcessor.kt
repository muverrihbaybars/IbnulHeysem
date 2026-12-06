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
import kotlin.math.pow

/** Halka tampondan alınmış tek bir RAW kare ve onun çekim sonucu. */
class RawFrame(val image: Image, val result: TotalCaptureResult)

/** Bir HDR+ çekimi. Son kare referanstır. */
class HdrJob(
    val frames: List<RawFrame>,
    val info: CameraInfo,
    val rotation: Int,
    val baseName: String,
    val saveDng: Boolean,
    val evBiasStops: Float,
    val startMs: Long,
) {
    private val lock = Object()
    private var released = false

    /** Görüntü verisini kilit altında kullanır. Görüntüler zaten bırakıldıysa false döner. */
    fun <T> withImages(block: () -> T): T? = synchronized(lock) { if (released) null else block() }

    fun releaseImages() = synchronized(lock) {
        if (!released) {
            frames.forEach { try { it.image.close() } catch (_: Exception) {} }
            released = true
        }
    }
}

class HdrOutput(val bitmap: Bitmap, val dng: ByteBuffer?, val rawWidth: Int, val rawHeight: Int, val frameCount: Int)

interface HdrCallback {
    /** Kareler GPU'ya kopyalandı, görüntüler bırakıldı. GPU iş parçacığında çağrılır. */
    fun onUploaded(job: HdrJob)
    /** GPU iş parçacığında çağrılır. */
    fun onDone(job: HdrJob, output: HdrOutput?, error: Throwable?)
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

        // Bitirme (v0.5'te Bee'nin çekimleriyle ayarlanacak)
        const val BASE_GAIN = 1.15f
        const val SHOULDER = 0.6f
        const val CONTRAST = 0.2f
        const val SHARPEN = 0.5f

        private val SHADERS = listOf("gray", "down", "align", "merge_init", "merge", "dng", "prep", "demosaic", "output")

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

    init {
        handler.post {
            initError = try { initGl(); "" } catch (t: Throwable) {
                Log.e(TAG, "GPU başlatılamadı", t)
                "GPU başlatılamadı: ${t.message}"
            }
        }
    }

    val ready get() = initError == ""

    fun submit(job: HdrJob, cb: HdrCallback) {
        busy = true
        handler.post {
            var uploaded = false
            try {
                if (initError != "") throw IllegalStateException(initError ?: "GPU hazır değil")
                runJob(job) { uploaded = true; cb.onUploaded(job) }.let { cb.onDone(job, it, null) }
            } catch (t: Throwable) {
                Log.e(TAG, "HDR+ işleme hatası", t)
                job.releaseImages()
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

    private fun initGl() {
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
        check(major[0] > 3 || (major[0] == 3 && minor[0] >= 1)) { "OpenGL ES ${major[0]}.${minor[0]} (3.1 gerekli)" }
        val ssbo = LongArray(1)
        GLES30.glGetInteger64v(GLES31.GL_MAX_SHADER_STORAGE_BLOCK_SIZE, ssbo, 0)
        maxSsbo = ssbo[0]

        val common = context.assets.open("shaders/common.glsl").bufferedReader().readText()
        for (name in SHADERS) {
            val body = context.assets.open("shaders/$name.comp").bufferedReader().readText()
            programs[name] = compile(name, "#version 310 es\nprecision highp float;\nprecision highp int;\n$common\n$body")
        }
        Log.i(TAG, "GPU hazır: ${GLES20.glGetString(GLES20.GL_RENDERER)}, SSBO maks ${maxSsbo / 1048576} MB")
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
    private fun uMat3RowMajor(u: String, m: FloatArray) = GLES20.glUniformMatrix3fv(loc(u), 1, true, m, 0)

    private fun dispatch(w: Int, h: Int, local: Int = 16) {
        GLES31.glDispatchCompute((w + local - 1) / local, (h + local - 1) / local, 1)
        GLES31.glMemoryBarrier(GLES31.GL_ALL_BARRIER_BITS)
    }

    private fun glCheck(what: String) {
        val e = GLES20.glGetError()
        if (e != GLES20.GL_NO_ERROR) throw IllegalStateException("GL hatası 0x${Integer.toHexString(e)} ($what)")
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

    private fun freeAll() {
        if (ownedBuffers.isNotEmpty()) GLES20.glDeleteBuffers(ownedBuffers.size, ownedBuffers.toIntArray(), 0)
        if (ownedTextures.isNotEmpty()) GLES20.glDeleteTextures(ownedTextures.size, ownedTextures.toIntArray(), 0)
        ownedBuffers.clear(); ownedTextures.clear()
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

    private fun runJob(job: HdrJob, onUploaded: () -> Unit): HdrOutput {
        val t0 = SystemClock.elapsedRealtime()
        val first = job.frames.first().image
        val W = first.width
        val H = first.height
        val qw = W / 2
        val qh = H / 2
        val n = job.frames.size
        val ref = n - 1
        val info = job.info

        try {
            // 1) Kareleri GPU'ya kopyala ve kamera tamponlarını hemen geri ver
            val strides = IntArray(n)
            val raws = IntArray(n)
            job.withImages {
                for (i in 0 until n) {
                    val plane = job.frames[i].image.planes[0]
                    val buf = plane.buffer
                    strides[i] = plane.rowStride / 2
                    raws[i] = newBuffer(buf.remaining().toLong(), buf)
                }
            } ?: throw IllegalStateException("Kamera kapandı")
            job.releaseImages()
            onUploaded()
            val tUp = SystemClock.elapsedRealtime()

            val metas = job.frames.map { meta(info, it.result) }
            val refMeta = metas[ref]
            val refRes = job.frames[ref].result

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

            // 2) Piramit boyutları
            val sizes = Array(4) { IntArray(2) }
            sizes[0][0] = qw; sizes[0][1] = qh
            for (l in 1..3) { sizes[l][0] = sizes[l - 1][0] / FACTOR[l]; sizes[l][1] = sizes[l - 1][1] / FACTOR[l] }
            val tiles = Array(4) { l -> intArrayOf((sizes[l][0] + TILE[l] - 1) / TILE[l], (sizes[l][1] + TILE[l] - 1) / TILE[l]) }
            val gRef = IntArray(4) { newTexture(sizes[it][0], sizes[it][1], GLES30.GL_R32F) }
            val gAlt = IntArray(4) { newTexture(sizes[it][0], sizes[it][1], GLES30.GL_R32F) }
            val aligns = IntArray(4) { newBuffer(tiles[it][0].toLong() * tiles[it][1] * 8) }
            val acc = newBuffer(qw.toLong() * qh * 16)
            val wsum = newBuffer(qw.toLong() * qh * 4)

            fun pyramid(i: Int, g: IntArray) {
                val m = metas[i]
                use("gray")
                bindSsbo(0, raws[i])
                bindImage(0, g[0], GLES31.GL_WRITE_ONLY, GLES30.GL_R32F)
                u2i("uSize", qw, qh); u1i("uStride", strides[i]); u4f("uBlack", m.black)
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

            // 3) Referans
            pyramid(ref, gRef)
            use("merge_init")
            bindSsbo(0, raws[ref]); bindSsbo(3, acc); bindSsbo(4, wsum)
            u2i("uSize", qw, qh); u1i("uStride", strides[ref]); u4f("uBlack", refMeta.black); u1f("uInvRange", 1f / refMeta.range)
            dispatch(qw, qh)
            glCheck("başlangıç")

            // 4) Diğer kareler: hizala ve birleştir
            for (i in 0 until n) {
                if (i == ref) continue
                pyramid(i, gAlt)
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
                val m = metas[i]
                use("merge")
                bindSampler(0, gRef[0]); bindSampler(1, gAlt[0])
                bindSsbo(0, raws[i]); bindSsbo(2, aligns[0]); bindSsbo(3, acc); bindSsbo(4, wsum)
                u2i("uSize", qw, qh); u1i("uStride", strides[i]); u4f("uBlack", m.black); u1f("uInvRange", 1f / m.range)
                u1f("uExpScale", (refMeta.exposure / m.exposure).toFloat())
                u2i("uTiles", tiles[0][0], tiles[0][1]); u1i("uTile", TILE[0])
                u2f("uNoise", s.toFloat(), o.toFloat()); u2f("uThresh", THRESH_LO, THRESH_HI)
                dispatch(qw, qh)
                GLES20.glFinish()
                deleteBuffer(raws[i])
                glCheck("kare $i")
            }
            deleteBuffer(raws[ref])
            val tMerge = SystemClock.elapsedRealtime()

            // 5) Birleştirilmiş DNG (isteğe bağlı)
            var dng: ByteBuffer? = null
            if (job.saveDng) {
                val out = newBuffer(W.toLong() * H * 2)
                use("dng")
                bindSsbo(3, acc); bindSsbo(4, wsum); bindSsbo(5, out)
                u2i("uSize", qw, qh); u4f("uBlack", refMeta.black); u1f("uRange", refMeta.range); u1f("uWhite", refMeta.white)
                dispatch(qw, qh)
                dng = readBuffer(out, W * H * 2)
                deleteBuffer(out)
            }

            // 6) Gölgeleme + beyaz denge
            val cfa = cfaColors(info.chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0)
            val wb = refRes.get(CaptureResult.COLOR_CORRECTION_GAINS)
                ?.let { floatArrayOf(it.red, it.greenEven, it.greenOdd, it.blue) } ?: floatArrayOf(2f, 1f, 1f, 1.8f)
            val shading = shadingTexture(refRes)
            use("prep")
            bindSampler(0, shading.first); bindSsbo(3, acc); bindSsbo(4, wsum)
            u2i("uSize", qw, qh); u4i("uCfa", cfa); u4f("uWb", wb); u2f("uMapSize", shading.second.toFloat(), shading.third.toFloat())
            dispatch(qw, qh)
            deleteBuffer(wsum)

            // 7) Demozaik, renk, ton
            val ccm = refRes.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { t ->
                FloatArray(9) { k -> t.getElement(k % 3, k / 3).toFloat() }
            } ?: floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
            val boost = (refRes.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100) / 100f
            val gain = boost * 2f.pow(-job.evBiasStops) * BASE_GAIN
            val rgb = newTexture(W, H, GLES30.GL_RGBA8)
            use("demosaic")
            bindSsbo(3, acc); bindImage(0, rgb, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA8)
            u2i("uSize", W, H); u4i("uCfa", cfa); uMat3RowMajor("uCcm", ccm); u1f("uGain", gain)
            u1f("uShoulder", SHOULDER); u1f("uContrast", CONTRAST)
            dispatch(W, H)
            deleteBuffer(acc)
            glCheck("demozaik")

            // 8) Keskinleştir + döndür
            val rot = job.rotation
            val ow = if (rot == 90 || rot == 270) H else W
            val oh = if (rot == 90 || rot == 270) W else H
            val out = newBuffer(ow.toLong() * oh * 4)
            use("output")
            bindImage(0, rgb, GLES31.GL_READ_ONLY, GLES30.GL_RGBA8); bindSsbo(5, out)
            u2i("uSrcSize", W, H); u2i("uOutSize", ow, oh); u1i("uRot", rot); u1f("uSharp", SHARPEN)
            dispatch(ow, oh)
            glCheck("çıktı")
            val bmp = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
            mapBuffer(out, ow * oh * 4) { bmp.copyPixelsFromBuffer(it) }
            val tEnd = SystemClock.elapsedRealtime()
            Log.i(TAG, "HDR+ $n kare: yükleme ${tUp - t0} ms, birleştirme ${tMerge - tUp} ms, bitirme ${tEnd - tMerge} ms")
            return HdrOutput(bmp, dng, W, H, n)
        } finally {
            freeAll()
        }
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

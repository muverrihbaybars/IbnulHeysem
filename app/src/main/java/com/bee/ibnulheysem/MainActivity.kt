package com.bee.ibnulheysem

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraMetadata
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.TextureView
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

class MainActivity : Activity(), CameraListener {

    companion object {
        private const val REQ_CAMERA = 1
        private const val ID_MAIN = "0"
        private const val ID_FRONT = "1"
        private const val ID_WIDE = "2"
        private const val ID_MACRO = "3"
        private const val ASTRO_DELAY_S = 3
        // Astro (v0.11): jiroskopla sehpa algılama. Son 1 sn'de açısal hız sapması bunun altındaysa telefon
        // sehpada sayılır (sehpada ~0,001 rad/sn, elde 0,005–0,05). Geri sayım yalnız sabitken ilerler;
        // ASTRO_WAIT_MAX_S sn içinde sabitlenmezse yine başlar.
        private const val ASTRO_STILL_RATE = 0.003f
        private const val ASTRO_WAIT_MAX_S = 10
        // Astro önizlemesi karanlık gökte (önizleme ISO'su ≥ 3200) ekranda bu kadar aydınlatılır
        // (yalnız görüntüleme; çekimi etkilemez)
        private const val ASTRO_PREVIEW_GAIN = 3f
        private const val ASTRO_DARK_ISO = 3200

        private val ISO_STEPS = intArrayOf(
            50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800,
            1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400
        )
        // saniye cinsinden
        private val SHUTTER_STEPS = doubleArrayOf(
            1.0 / 8000, 1.0 / 4000, 1.0 / 2000, 1.0 / 1000, 1.0 / 500, 1.0 / 250, 1.0 / 125,
            1.0 / 60, 1.0 / 30, 1.0 / 15, 1.0 / 8, 1.0 / 4, 1.0 / 2,
            1.0, 2.0, 4.0, 8.0, 15.0, 30.0
        )
        private val WB_MODES = listOf(
            CameraMetadata.CONTROL_AWB_MODE_AUTO to "Oto",
            CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT to "Akkor",
            CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT to "Floresan",
            CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT to "Gün ışığı",
            CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to "Bulutlu",
            CameraMetadata.CONTROL_AWB_MODE_SHADE to "Gölge"
        )
    }

    private lateinit var controller: CameraController
    private lateinit var texture: TextureView
    private lateinit var focusRing: FocusRingView
    private lateinit var flash: View
    private lateinit var txtInfo: TextView
    private lateinit var txtStatus: TextView
    private lateinit var btnRaw: TextView
    private lateinit var btnHdr: TextView
    private lateinit var btnNight: TextView
    private lateinit var btnPortrait: TextView
    private lateinit var btnPro: TextView
    private lateinit var lensRow: LinearLayout
    private lateinit var lensWide: TextView
    private lateinit var lensMain: TextView
    private lateinit var lensZoom: TextView
    private lateinit var lensMacro: TextView
    private lateinit var proPanel: LinearLayout
    private lateinit var proChips: LinearLayout
    private lateinit var proValue: TextView
    private lateinit var proSeek: SeekBar
    private lateinit var proAuto: TextView
    private lateinit var shutter: ImageButton
    private lateinit var thumb: ImageView

    private lateinit var orientationListener: OrientationEventListener

    private var backId = ID_MAIN
    private var useFront = false
    private val currentId get() = if (useFront) ID_FRONT else backId
    private var started = false
    private var busy = false
    private var lastUri: Uri? = null

    private val prefs by lazy { getSharedPreferences("ayarlar", MODE_PRIVATE) }

    // ------------------------------------------------------------------ Pro denetimleri

    private class ProItem(
        val title: String,
        val count: Int,
        val autoPosition: Int,
        val label: (Int) -> String,
        val apply: (Int?) -> Unit,
        var index: Int? = null,
    ) {
        lateinit var chip: TextView
        fun valueText() = index?.let(label) ?: "Oto"
    }

    private var proItems: List<ProItem> = emptyList()
    private var selectedPro: ProItem? = null

    // ------------------------------------------------------------------ yaşam döngüsü

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        texture = findViewById(R.id.texture)
        focusRing = findViewById(R.id.focusRing)
        flash = findViewById(R.id.flash)
        txtInfo = findViewById(R.id.txtInfo)
        txtStatus = findViewById(R.id.txtStatus)
        btnRaw = findViewById(R.id.btnRaw)
        btnHdr = findViewById(R.id.btnHdr)
        btnNight = findViewById(R.id.btnNight)
        btnPortrait = findViewById(R.id.btnPortrait)
        btnPro = findViewById(R.id.btnPro)
        lensRow = findViewById(R.id.lensRow)
        lensWide = findViewById(R.id.lensWide)
        lensMain = findViewById(R.id.lensMain)
        lensZoom = findViewById(R.id.lensZoom)
        lensMacro = findViewById(R.id.lensMacro)
        proPanel = findViewById(R.id.proPanel)
        proChips = findViewById(R.id.proChips)
        proValue = findViewById(R.id.proValue)
        proSeek = findViewById(R.id.proSeek)
        proAuto = findViewById(R.id.proAuto)
        shutter = findViewById(R.id.shutter)
        thumb = findViewById(R.id.thumb)

        // Android 15 kenardan kenara çizer; sistem çubuklarına yer aç
        val root = findViewById<View>(R.id.root)
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }

        // Önizleme kutusu 3:4 (sensör 4:3, dikey tutuluyor)
        val width = resources.displayMetrics.widthPixels
        findViewById<FrameLayout>(R.id.previewBox).layoutParams.height = width * 4 / 3

        Steps.load(prefs)
        controller = CameraController(this, this)
        controller.rawEnabled = prefs.getBoolean("raw", false)
        controller.hdrEnabled = prefs.getBoolean("hdr", true)
        controller.nightEnabled = prefs.getBoolean("night", false)
        controller.astroEnabled = prefs.getBoolean("astro", false)
        controller.portraitEnabled = prefs.getBoolean("portrait", false) && !controller.nightEnabled
        backId = prefs.getString("lens", ID_MAIN) ?: ID_MAIN
        controller.zoom = if (backId == ID_MAIN && prefs.getInt("zoom", 1) == 2) 2 else 1

        lensWide.isEnabled = controller.isAvailable(ID_WIDE)
        lensMacro.isEnabled = controller.isAvailable(ID_MACRO)
        if ((backId == ID_WIDE && !lensWide.isEnabled) || (backId == ID_MACRO && !lensMacro.isEnabled)) backId = ID_MAIN

        lensWide.setOnClickListener { switchBack(ID_WIDE) }
        lensMain.setOnClickListener { switchBack(ID_MAIN, 1) }
        lensZoom.setOnClickListener { switchBack(ID_MAIN, 2) }
        lensMacro.setOnClickListener { switchBack(ID_MACRO) }
        findViewById<View>(R.id.flip).setOnClickListener {
            if (busy) return@setOnClickListener
            useFront = !useFront
            reopen()
        }

        btnRaw.setOnClickListener {
            controller.rawEnabled = !controller.rawEnabled
            btnRaw.isSelected = controller.rawEnabled
            prefs.edit().putBoolean("raw", controller.rawEnabled).apply()
            toast(when {
                !controller.rawEnabled -> "Yalnız JPEG"
                controller.hdrEnabled && controller.hdrBlockReason() == null -> "JPEG + birleştirilmiş RAW (DNG)"
                else -> "JPEG + RAW (DNG)"
            })
        }
        btnRaw.isSelected = controller.rawEnabled

        btnHdr.setOnClickListener {
            if (busy) return@setOnClickListener
            controller.hdrBlockReason()?.let { toastLong("HDR+ kullanılamıyor: $it"); return@setOnClickListener }
            controller.hdrEnabled = !controller.hdrEnabled
            btnHdr.isSelected = controller.hdrEnabled
            prefs.edit().putBoolean("hdr", controller.hdrEnabled).apply()
            // Portre HDR+ karelerinden yapılır
            if (!controller.hdrEnabled && controller.portraitEnabled) setPortrait(false)
            controller.updatePreview()
            toast(if (controller.hdrEnabled) "HDR+ açık: çok kareli birleştirme" else "HDR+ kapalı: tek kare")
        }
        btnHdr.isSelected = controller.hdrEnabled

        // Kapalı → GECE → ASTRO → kapalı (astro kullanılamıyorsa GECE'den kapalıya)
        btnNight.setOnClickListener {
            if (busy) return@setOnClickListener
            controller.nightBlockReason()?.let { toastLong("Gece modu kullanılamıyor: $it"); return@setOnClickListener }
            val astroWhy = controller.astroBlockReason()
            when {
                !controller.nightEnabled -> {
                    controller.nightEnabled = true; controller.astroEnabled = false
                    if (controller.portraitEnabled) setPortrait(false)
                }
                !controller.astroEnabled && astroWhy == null -> controller.astroEnabled = true
                else -> { controller.nightEnabled = false; controller.astroEnabled = false }
            }
            prefs.edit().putBoolean("night", controller.nightEnabled).putBoolean("astro", controller.astroEnabled).apply()
            updateNightUi(true)
            syncAstro()
            controller.updatePreview()
            toast(when {
                controller.astroEnabled -> "Astro: telefonu sehpaya koyun · ${ASTRO_DELAY_S} sn geri sayımla 1–2 dk çekim"
                controller.nightEnabled -> "Gece modu: çok kareli uzun çekim, telefonu sabit tutun" +
                    (astroWhy?.let { " (astro yok: $it)" } ?: "")
                else -> "Gece modu kapalı"
            })
        }
        updateNightUi(true)

        // Portre (v0.13): HDR+ kareleri + yakına ve sonsuza odaklı iki kare → derinlik → arka plan bulanıklığı
        btnPortrait.setOnClickListener {
            if (busy) return@setOnClickListener
            if (!controller.portraitEnabled) {
                controller.portraitBlockReason()?.let { toastLong("Portre kullanılamıyor: $it"); return@setOnClickListener }
            }
            setPortrait(!controller.portraitEnabled)
            toast(if (controller.portraitEnabled)
                "Portre: özneye dokunup odaklayın (0,5–2 m) · çekimden sonra telefonu bir an daha sabit tutun"
            else "Portre kapalı")
        }
        btnPortrait.isSelected = controller.portraitEnabled

        btnPro.setOnClickListener {
            val show = proPanel.visibility != View.VISIBLE
            proPanel.visibility = if (show) View.VISIBLE else View.GONE
            btnPro.isSelected = show
        }
        // Deneme menüsü: PRO'ya uzun basınca da açılır
        btnPro.setOnLongClickListener { showSteps(); true }
        updateStepsUi()
        if (Steps.offCount > 0) toastLong("Deneme: ${Steps.offCount} işleme adımı kapalı (PRO → Adımlar)")

        proSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val item = selectedPro ?: return
                item.index = progress
                item.apply(progress)
                controller.updatePreview()
                refreshPro()
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
        proAuto.setOnClickListener {
            val item = selectedPro ?: return@setOnClickListener
            item.index = null
            item.apply(null)
            proSeek.progress = item.autoPosition
            controller.updatePreview()
            refreshPro()
        }

        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                if (started) openCurrent()
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        texture.setOnTouchListener { v, e ->
            if (e.action == MotionEvent.ACTION_UP) {
                focusRing.show(e.x, e.y)
                controller.focusAt(e.x / v.width, e.y / v.height)
                v.performClick()
            }
            true
        }

        shutter.setOnClickListener { shoot() }
        thumb.setOnClickListener { openLast() }

        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                controller.deviceOrientation = orientation
            }
        }
        updateLensUi()
    }

    override fun onResume() {
        super.onResume()
        orientationListener.enable()
        syncAstro()
        loadLatestThumb()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    override fun onPause() {
        orientationListener.disable()
        controller.steady.stop()
        countdown = 0
        txtStatus.removeCallbacks(tick)
        started = false
        controller.stop()
        busy = false
        shutter.isEnabled = true
        super.onPause()
    }

    override fun onDestroy() {
        controller.release()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startCamera()
            else showStatus("Kamera izni olmadan çalışamıyorum")
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event?.repeatCount == 0) shoot()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ------------------------------------------------------------------ kamera

    private fun startCamera() {
        if (started) return
        started = true
        controller.start()
        if (texture.isAvailable) openCurrent()
    }

    private fun openCurrent() {
        val st = texture.surfaceTexture ?: return
        controller.settings.reset()
        controller.open(currentId, st)
        updateLensUi()
    }

    private fun reopen() {
        if (started && texture.isAvailable) openCurrent() else updateLensUi()
    }

    private fun switchBack(id: String, zoom: Int = 1) {
        if (busy) return
        val zoomChanged = controller.zoom != zoom
        controller.zoom = zoom
        prefs.edit().putInt("zoom", zoom).apply()
        if (!useFront && backId == id) {
            // Aynı kamera: yalnız yakınlaştırma değişti, kamerayı yeniden açmaya gerek yok
            if (zoomChanged) {
                controller.updatePreview()
                updateLensUi()
                if (zoom == 2) toast(zoomHint())
            }
            return
        }
        backId = id
        useFront = false
        prefs.edit().putString("lens", id).apply()
        reopen()
        if (zoom == 2) toast(zoomHint())
    }

    private fun zoomHint() = when {
        controller.nightEnabled -> "2x: gece modunda kırpılıp büyütülür"
        controller.portraitEnabled && controller.hdrEnabled -> "2x portre: süper çözünürlük + arka plan bulanıklığı"
        controller.hdrEnabled -> "2x süper çözünürlük: el titremesinden ayrıntı toplanır, telefonu normal tutun"
        else -> "2x: tek kare (HDR+ kapalı)"
    }

    private fun updateLensUi() {
        lensRow.visibility = if (useFront) View.INVISIBLE else View.VISIBLE
        lensWide.isSelected = backId == ID_WIDE
        lensMain.isSelected = backId == ID_MAIN && controller.zoom == 1
        lensZoom.isSelected = backId == ID_MAIN && controller.zoom == 2
        lensMacro.isSelected = backId == ID_MACRO
    }

    /** Portre açılınca gece/astro kapanır (ikisi birlikte olmaz). */
    private fun setPortrait(on: Boolean) {
        controller.portraitEnabled = on
        if (on && controller.nightEnabled) {
            controller.nightEnabled = false; controller.astroEnabled = false
            prefs.edit().putBoolean("night", false).putBoolean("astro", false).apply()
            updateNightUi(true)
            syncAstro()
            controller.updatePreview()
        }
        prefs.edit().putBoolean("portrait", on).apply()
        btnPortrait.isSelected = on
    }

    private fun updateNightUi(capable: Boolean) {
        val astro = controller.nightEnabled && controller.astroEnabled
        btnNight.text = if (astro) "ASTRO" else "GECE"
        btnNight.isSelected = controller.nightEnabled && capable
    }

    /** Astro seçiliyse jiroskop açık, önizleme aydınlatması güncel. */
    private fun syncAstro() {
        if (controller.nightEnabled && controller.astroEnabled) controller.steady.start() else controller.steady.stop()
        setPreviewGain(if (astroDark) ASTRO_PREVIEW_GAIN else 1f)
    }

    private var previewGain = 1f
    private var astroDark = false

    /** Önizlemeyi yalnız ekranda aydınlatır (TextureView katman boyası). */
    private fun setPreviewGain(g0: Float) {
        val g = if (controller.nightEnabled && controller.astroEnabled) g0 else 1f
        if (g == previewGain) return
        previewGain = g
        texture.setLayerPaint(if (g == 1f) null else Paint().apply {
            colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setScale(g, g, g, 1f) })
        })
    }

    /** Telefon sabit mi: true sehpa, false oynuyor, null bilinmiyor (jiroskop yok ya da yeni açıldı). */
    private fun still(): Boolean? = controller.steady.shakeRate(SystemClock.elapsedRealtimeNanos())?.let { it < ASTRO_STILL_RATE }

    // Astro geri sayımı: deklanşöre dokunmak sehpadaki telefonu sallar. v0.11: telefon oynuyorsa
    // geri sayım baştan başlar (en çok ASTRO_WAIT_MAX_S sn beklenir).
    private var countdown = 0
    private var countdownWait = 0
    private val tick = object : Runnable {
        override fun run() {
            if (countdown <= 0) return
            countdownWait++
            if (still() == false && countdownWait <= ASTRO_WAIT_MAX_S) {
                countdown = ASTRO_DELAY_S + 1
                showStatus("Astro · telefon oynuyor · sehpaya koyun, dokunmayın")
                txtStatus.postDelayed(this, 1000)
                return
            }
            if (countdownWait == ASTRO_WAIT_MAX_S + 1 && still() == false) toast("Telefon sabitlenmedi, yine de çekiliyor")
            countdown--
            if (countdown == 0) {
                controller.takePicture()
            } else {
                showStatus("Astro · $countdown · dokunmayın")
                txtStatus.postDelayed(this, 1000)
            }
        }
    }

    private fun shoot() {
        if (countdown > 0) {
            // Geri sayım sırasında yeniden basmak iptal eder
            countdown = 0
            txtStatus.removeCallbacks(tick)
            busy = false
            shutter.isEnabled = true
            hideStatus()
            toast("Astro iptal edildi")
            return
        }
        if (busy || !started) return
        busy = true
        if (controller.nightEnabled && controller.astroEnabled && controller.astroBlockReason() == null) {
            countdown = ASTRO_DELAY_S
            countdownWait = 0
            showStatus("Astro · $ASTRO_DELAY_S · dokunmayın")
            txtStatus.postDelayed(tick, 1000)
            return
        }
        shutter.isEnabled = false
        controller.takePicture()
    }

    // ------------------------------------------------------------------ CameraListener

    override fun onCameraReady(info: CameraInfo, rawActive: Boolean, hdrCapable: Boolean, nightCapable: Boolean) {
        // Kullanılamayan düğme soluk görünür ama dokunulabilir: dokununca nedeni söyler
        btnNight.isEnabled = true
        btnNight.alpha = if (nightCapable) 1f else 0.4f
        updateNightUi(nightCapable)
        btnRaw.isEnabled = rawActive
        btnRaw.isSelected = controller.rawEnabled && rawActive
        btnHdr.isEnabled = true
        btnHdr.alpha = if (hdrCapable) 1f else 0.4f
        btnHdr.isSelected = controller.hdrEnabled && hdrCapable
        val portraitOk = controller.portraitBlockReason() == null
        btnPortrait.isEnabled = true
        btnPortrait.alpha = if (portraitOk) 1f else 0.4f
        btnPortrait.isSelected = controller.portraitEnabled && portraitOk
        buildProItems(info)
        lensZoom.isEnabled = !useFront && (info.zoom2Capable || info.id != ID_MAIN)
        hideStatus()
    }

    override fun onCameraError(message: String) {
        toast(message)
        // Gizli bir lens açılamazsa ana kameraya dön
        if (!useFront && backId != ID_MAIN) {
            if (backId == ID_WIDE) lensWide.isEnabled = false
            if (backId == ID_MACRO) lensMacro.isEnabled = false
            backId = ID_MAIN
            prefs.edit().putString("lens", ID_MAIN).apply()
            reopen()
        } else {
            showStatus(message)
        }
    }

    override fun onLiveValues(iso: Int?, exposureNs: Long?, focusDiopters: Float?) {
        val parts = mutableListOf<String>()
        if (iso != null) parts.add("ISO $iso")
        if (exposureNs != null) parts.add(formatShutter(exposureNs.toDouble() / 1e9))
        if (focusDiopters != null && controller.info?.afAvailable == true) parts.add(formatFocus(focusDiopters))
        if (controller.astroPreview()) {
            // Sehpa göstergesi ve karanlık gökte önizleme aydınlatması
            when (still()) {
                true -> parts.add("sehpa ✓")
                false -> parts.add("elde")
                null -> {}
            }
            astroDark = (iso ?: 0) >= ASTRO_DARK_ISO
            setPreviewGain(if (astroDark) ASTRO_PREVIEW_GAIN else 1f)
        } else setPreviewGain(1f)
        txtInfo.text = parts.joinToString("  ·  ")
    }

    override fun onFocusResult(success: Boolean) = focusRing.result(success)

    override fun onCaptureStarted(exposureNs: Long) {
        flash.animate().cancel()
        flash.alpha = 0.8f
        flash.animate().alpha(0f).setDuration(220).start()
        if (exposureNs >= 500_000_000L) {
            showStatus("Pozlama ${formatShutter(exposureNs / 1e9)}  ·  telefonu sabit tutun")
        }
    }

    override fun onPhotoSaved(uri: Uri?, error: String?) {
        busy = false
        shutter.isEnabled = true
        hideStatus()
        if (uri == null) {
            toast(error ?: "Fotoğraf kaydedilemedi")
            return
        }
        lastUri = uri
        Thread {
            val bmp = PhotoSaver.thumbnail(contentResolver, uri)
            runOnUiThread { if (bmp != null) thumb.setImageBitmap(bmp) }
        }.start()
    }

    override fun onRawSaved(ok: Boolean) {
        if (!ok) toast("DNG kaydedilemedi")
    }

    override fun onProcessing(label: String, frames: Int) {
        showStatus("$label işleniyor · $frames kare")
    }

    private var burstLabel = "Gece"
    private var burstFrameMs = 0L

    override fun onNightStarted(label: String, frames: Int, exposureNs: Long, iso: Int, totalMs: Long) {
        burstLabel = label
        burstFrameMs = exposureNs / 1_000_000L
        shutter.isEnabled = false
        showStatus("$label · $frames × ${formatShutter(exposureNs / 1e9)} · ISO $iso · ${holdHint()}" +
            if (totalMs >= 10_000L) " · ~${formatDuration(totalMs)}" else "")
    }

    override fun onNightProgress(received: Int, expected: Int) {
        val left = (expected - received) * burstFrameMs
        showStatus("$burstLabel · $received/$expected kare · ${holdHint()}" +
            if (left >= 10_000L) " · kalan ~${formatDuration(left)}" else "")
    }

    private fun holdHint() = if (burstLabel.startsWith("Astro")) "dokunmayın" else "telefonu sabit tutun"

    private fun formatDuration(ms: Long): String {
        val sec = (ms + 500) / 1000
        return if (sec >= 60) String.format(Locale("tr"), "%d:%02d", sec / 60, sec % 60) else "$sec sn"
    }

    private val hideSummary = Runnable { hideStatus() }

    override fun onHdrDone(summary: String) {
        showStatus(summary)
        txtStatus.removeCallbacks(hideSummary)
        txtStatus.postDelayed(hideSummary, 2500)
    }

    override fun onHdrUnavailable(message: String) {
        toast(message)
    }

    // ------------------------------------------------------------------ Pro paneli

    private fun buildProItems(ci: CameraInfo) {
        val s = controller.settings
        val items = mutableListOf<ProItem>()

        if (ci.manualSensor) {
            val isoRange = ci.isoRange
            val isos = ISO_STEPS.filter { isoRange == null || it in isoRange.lower..isoRange.upper }
            if (isos.isNotEmpty()) {
                items.add(ProItem("ISO", isos.size, isos.indexOfFirst { it >= 100 }.coerceAtLeast(0),
                    { i -> isos[i].toString() + if (isos[i] > 800) "*" else "" },
                    { i -> s.iso = i?.let { isos[it] } }))
            }
            val expRange = ci.expRange
            val shutters = SHUTTER_STEPS.filter {
                val ns = (it * 1e9).roundToLong()
                expRange == null || ns in expRange.lower..expRange.upper
            }
            if (shutters.isNotEmpty()) {
                items.add(ProItem("Enstantane", shutters.size, shutters.indexOfFirst { it >= 1.0 / 60 }.coerceAtLeast(0),
                    { i -> formatShutter(shutters[i]) },
                    { i -> s.exposureNs = i?.let { (shutters[it] * 1e9).roundToLong() } }))
            }
        }

        if (ci.afAvailable) {
            items.add(ProItem("Odak", 101, 0,
                { i -> formatFocus(ci.minFocus * i / 100f) },
                { i -> s.focusDiopters = i?.let { ci.minFocus * it / 100f } }))
        }

        val wbs = WB_MODES.filter { ci.awbModes.contains(it.first) }
        if (wbs.size > 1) {
            items.add(ProItem("BD", wbs.size, 0,
                { i -> wbs[i].second },
                { i -> s.awbMode = i?.let { wbs[it].first } ?: CameraMetadata.CONTROL_AWB_MODE_AUTO }))
        }

        val ev = ci.evRange
        if (ev.upper > ev.lower) {
            val step = ci.evStep.toFloat()
            items.add(ProItem("EV", ev.upper - ev.lower + 1, -ev.lower,
                { i -> String.format(Locale("tr"), "%+.1f", (ev.lower + i) * step) },
                { i -> s.evIndex = i?.let { ev.lower + it } ?: 0 }))
        }

        proItems = items
        proChips.removeAllViews()
        val density = resources.displayMetrics.density
        fun newChip() = TextView(this, null, 0, R.style.Pill).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, (34 * density).roundToInt()
            ).apply { marginStart = (3 * density).roundToInt(); marginEnd = (3 * density).roundToInt() }
            textSize = 13f
        }
        for (item in items) {
            val chip = newChip()
            chip.setOnClickListener { selectPro(item) }
            item.chip = chip
            proChips.addView(chip)
        }
        stepsChip = newChip().apply { setOnClickListener { showSteps() } }
        proChips.addView(stepsChip)
        updateStepsUi()
        selectPro(items.firstOrNull())
    }

    // ------------------------------------------------------------------ Deneme menüsü (v0.12)

    private var stepsChip: TextView? = null

    /** İşleme adımlarını tek tek açıp kapatma. Seçim hatırlanır; çekim anındaki hâli kullanılır. */
    private fun showSteps() {
        val all = Step.values()
        val labels = all.map { if (it.hint.isEmpty()) it.title else "${it.title}  (${it.hint})" }.toTypedArray()
        val checked = BooleanArray(all.size) { Steps.isOn(all[it]) }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Deneme: işleme adımları")
            .setMultiChoiceItems(labels, checked) { _, i, on ->
                Steps.set(prefs, all[i], on)
                updateStepsUi()
            }
            .setPositiveButton("Tamam", null)
            .setNeutralButton("Hepsini aç") { _, _ ->
                Steps.resetAll(prefs)
                updateStepsUi()
                toast("Bütün adımlar açık")
            }
            .show()
    }

    /** Kapalı adım varsa PRO düğmesinde ve Adımlar çipinde görünsün (unutulmasın). */
    private fun updateStepsUi() {
        val n = Steps.offCount
        btnPro.text = if (n > 0) "PRO·$n" else "PRO"
        stepsChip?.text = if (n > 0) "Adımlar · $n kapalı" else "Adımlar"
        stepsChip?.isSelected = n > 0
    }

    private fun selectPro(item: ProItem?) {
        selectedPro = item
        if (item != null) {
            proSeek.max = item.count - 1
            proSeek.progress = item.index ?: item.autoPosition
        }
        refreshPro()
    }

    private fun refreshPro() {
        for (it in proItems) {
            it.chip.text = "${it.title} ${it.valueText()}"
            it.chip.isSelected = it === selectedPro
        }
        val item = selectedPro
        proSeek.isEnabled = item != null
        proValue.text = item?.valueText() ?: ""
        proAuto.isSelected = item?.index == null
    }

    // ------------------------------------------------------------------ yardımcılar

    private fun formatShutter(seconds: Double): String =
        if (seconds >= 0.95) {
            if (seconds < 10) String.format(Locale("tr"), "%.1f\"", seconds).replace(",0\"", "\"")
            else "${seconds.roundToInt()}\""
        } else {
            "1/${(1.0 / seconds).roundToInt()}"
        }

    private fun formatFocus(diopters: Float): String {
        if (diopters < 0.05f) return "∞"
        val m = 1f / diopters
        return if (m < 1f) "${(m * 100).roundToInt()} cm" else String.format(Locale("tr"), "%.1f m", m)
    }

    private fun showStatus(text: String) {
        txtStatus.text = text
        txtStatus.visibility = View.VISIBLE
    }

    private fun hideStatus() {
        txtStatus.visibility = View.GONE
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    private fun toastLong(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun loadLatestThumb() {
        Thread {
            val uri = PhotoSaver.latestJpeg(contentResolver) ?: return@Thread
            val bmp = PhotoSaver.thumbnail(contentResolver, uri)
            runOnUiThread {
                if (lastUri == null) lastUri = uri
                if (bmp != null) thumb.setImageBitmap(bmp)
            }
        }.start()
    }

    private fun openLast() {
        val uri = lastUri ?: return toast("Henüz fotoğraf yok")
        try {
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "image/jpeg")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (e: Exception) {
            toast("Galeri açılamadı")
        }
    }
}

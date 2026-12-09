package com.bee.ibnulheysem

import android.content.SharedPreferences

/**
 * Deneme menüsü (v0.12): işleme adımlarını uygulama içinden tek tek kapatma. Bir sorunun hangi
 * adımdan geldiğini telefonda ayırmak için (v0.2–v0.11 telefonda denenmeden üst üste geldi).
 *
 * Seçim çekim anında [Steps.snapshot] ile işe kopyalanır; işlem sürerken menüde yapılan değişiklik
 * o çekimi etkilemez. Kapalı adımlar özet satırında, EXIF yazılım alanında ve hata raporunda yazar.
 */
enum class Step(val key: String, val title: String, val tag: String, val hint: String = "") {
    MERGE("merge", "Çok kareli birleştirme", "birleştirme", "kapalıysa yalnız referans kare işlenir"),
    DARK("dark", "Parlak bölge kurtarma (koyu kare)", "koyu kare", "HDR+ 1x"),
    HOTPIX("hotpix", "Sıcak piksel temizliği", "sıcak piksel", "astro dışında"),
    DENOISE("denoise", "Uzaysal gürültü azaltma", "gürültü azaltma"),
    CA("ca", "Renk sapması düzeltmesi", "renk sapması"),
    FRINGE("fringe", "Mor saçak bastırma", "mor saçak", "astro dışında"),
    LTM("ltm", "Yerel ton eşleme", "ton eşleme"),
    DISTORT("distort", "Lens bozulma düzeltmesi", "bozulma"),
    SHARPEN("sharpen", "Keskinleştirme", "keskinlik"),
    SUPERRES("superres", "Süper çözünürlük", "süper çözünürlük", "HDR+ 2x; kapalıysa kırpılıp büyütülür"),
    ASTRO_MASK("astro_mask", "Astro: sıcak piksel haritası", "astro harita"),
    ASTRO_SKY("astro_sky", "Astro: gök hareket modeli", "gök modeli"),
    ASTRO_SEG("astro_seg", "Astro: gök/yer ayrımı", "gök/yer ayrımı"),
    ASTRO_SHAKE("astro_shake", "Astro: sarsıntılı kare atma", "sarsıntı"),
    PORTRAIT("portrait", "Portre: arka plan bulanıklığı", "portre bulanıklığı", "kapalıysa yalnız derinlik haritası kaydedilir"),
    PORTRAIT_FILL("portrait_fill", "Portre: dokusuz yerleri doldurma", "derinlik doldurma", "kapalıysa yalnız ölçülen derinlik"),
}

/** Bir çekimin adım seçimi (değişmez). */
class Steps private constructor(private val off: Set<Step>) {
    operator fun get(s: Step) = s !in off
    val merge get() = get(Step.MERGE)
    val dark get() = get(Step.DARK)
    val hotpix get() = get(Step.HOTPIX)
    val denoise get() = get(Step.DENOISE)
    val ca get() = get(Step.CA)
    val fringe get() = get(Step.FRINGE)
    val ltm get() = get(Step.LTM)
    val distort get() = get(Step.DISTORT)
    val sharpen get() = get(Step.SHARPEN)
    val superRes get() = get(Step.SUPERRES)
    val astroMask get() = get(Step.ASTRO_MASK)
    val astroSky get() = get(Step.ASTRO_SKY)
    val astroSeg get() = get(Step.ASTRO_SEG)
    val astroShake get() = get(Step.ASTRO_SHAKE)
    val portrait get() = get(Step.PORTRAIT)
    val portraitFill get() = get(Step.PORTRAIT_FILL)

    val allOn get() = off.isEmpty()
    /** Kapalı adımlar, kısa adlarla ("gürültü azaltma, ton eşleme"); hepsi açıksa boş. */
    val offText get() = Step.values().filter { it in off }.joinToString(", ") { it.tag }
    /** EXIF için ASCII kısaltma ("off:denoise,ltm"); hepsi açıksa boş. */
    val offExif get() = if (off.isEmpty()) "" else "off:" + Step.values().filter { it in off }.joinToString(",") { it.key }

    companion object {
        @Volatile private var current: Set<Step> = emptySet()

        fun snapshot() = Steps(current)
        fun isOn(s: Step) = s !in current
        val offCount get() = current.size

        fun load(p: SharedPreferences) {
            current = Step.values().filter { !p.getBoolean("step_${it.key}", true) }.toSet()
        }

        fun set(p: SharedPreferences, s: Step, on: Boolean) {
            current = if (on) current - s else current + s
            p.edit().putBoolean("step_${s.key}", on).apply()
        }

        fun resetAll(p: SharedPreferences) {
            current = emptySet()
            p.edit().apply { Step.values().forEach { remove("step_${it.key}") } }.apply()
        }
    }
}

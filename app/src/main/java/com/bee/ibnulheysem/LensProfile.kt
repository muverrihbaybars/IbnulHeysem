package com.bee.ibnulheysem

enum class LensKind(val label: String) { MAIN("Ana"), WIDE("Geniş"), FRONT("Ön"), MACRO("Makro") }

/**
 * Lense göre işleme ve çekim ayarları (v0.5). Değerler başlangıç değeridir; Bee'nin örnek
 * çekimleriyle ayarlanacak. Ana kameranın değerleri v0.4'tekiyle aynıdır.
 *
 * Geniş açı (ID 2, ~16 mm, 8 MP, f/2.2): küçük piksel, daha çok gürültü, OIS büyük olasılıkla yok.
 *   Keskinleştirme biraz düşük (gürültü taneleşmesin). Gece karesi kısa (elde titreme), ama kare
 *   küçük (~16 MB) olduğu için daha çok kare. Lens bozulması (fıçı) bitirmede düzeltilir.
 * Ön (ID 1, 4 MP, sabit odak): yüzler için yumuşak keskinlik, az kontrast ve doygunluk.
 * Makro (ID 3, 1,9 MP, LIMITED): sürekli RAW akışı yok. HDR+ açıkken deklanşörle art arda kısa
 *   pozlamalı RAW kareler çekilip gece hattıyla (Wiener) birleştirilir. Yakın çekimde titreme
 *   büyüdüğü için kare başına en çok 1/30 sn. Gürültü azaldığından keskinleştirme daha güçlü.
 * Uzaysal gürültü azaltma (v0.6): geniş açıda biraz daha güçlü (küçük piksel).
 */
data class LensProfile(
    // Bitirme
    val sharpen: Float,
    val contrast: Float,
    val saturation: Float,
    val ltmLong: Float,
    val ltmLongNight: Float,
    /** Uzaysal gürültü azaltma gücü (1: HdrProcessor.DN_* değerleri, 0: kapalı). */
    val denoise: Float,
    /** Lens bozulma düzeltmesi (kamera katsayı verirse). */
    val correctDistortion: Boolean,
    // Gece / art arda çekim
    val nightMaxFrameNs: Long,
    /** OIS yoksa kare başına en uzun pozlama (null: nightMaxFrameNs). */
    val nightMaxFrameNoOisNs: Long?,
    val nightTotalNs: Long,
    val nightMinFrames: Int,
    val nightMaxFrames: Int,
) {
    fun maxFrameNs(ois: Boolean): Long = if (ois) nightMaxFrameNs else (nightMaxFrameNoOisNs ?: nightMaxFrameNs)

    companion object {
        val MAIN = LensProfile(
            sharpen = 0.5f, contrast = 0.2f, saturation = 1.1f, ltmLong = 4f, ltmLongNight = 2f,
            denoise = 1f, correctDistortion = true,
            nightMaxFrameNs = 125_000_000L, nightMaxFrameNoOisNs = 66_000_000L,
            nightTotalNs = 3_000_000_000L, nightMinFrames = 6, nightMaxFrames = 10,
        )
        val WIDE = LensProfile(
            sharpen = 0.4f, contrast = 0.2f, saturation = 1.1f, ltmLong = 4f, ltmLongNight = 2f,
            denoise = 1.2f, correctDistortion = true,
            nightMaxFrameNs = 100_000_000L, nightMaxFrameNoOisNs = 66_000_000L,
            nightTotalNs = 2_000_000_000L, nightMinFrames = 6, nightMaxFrames = 12,
        )
        val FRONT = LensProfile(
            sharpen = 0.3f, contrast = 0.15f, saturation = 1.05f, ltmLong = 3f, ltmLongNight = 2f,
            denoise = 1f, correctDistortion = true,
            nightMaxFrameNs = 66_000_000L, nightMaxFrameNoOisNs = 66_000_000L,
            nightTotalNs = 2_000_000_000L, nightMinFrames = 6, nightMaxFrames = 10,
        )
        val MACRO = LensProfile(
            sharpen = 0.7f, contrast = 0.2f, saturation = 1.1f, ltmLong = 3f, ltmLongNight = 2f,
            denoise = 1f, correctDistortion = true,
            nightMaxFrameNs = 33_000_000L, nightMaxFrameNoOisNs = 33_000_000L,
            nightTotalNs = 400_000_000L, nightMinFrames = 6, nightMaxFrames = 8,
        )

        fun of(kind: LensKind) = when (kind) {
            LensKind.MAIN -> MAIN
            LensKind.WIDE -> WIDE
            LensKind.FRONT -> FRONT
            LensKind.MACRO -> MACRO
        }
    }
}

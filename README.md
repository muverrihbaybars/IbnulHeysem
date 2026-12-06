# İbnü'l Heysem

Redmi Note 13 Pro+ için GCam benzeri, çok kareli RAW işleme yapan kamera uygulaması.

- Kotlin + Camera2, ek kütüphane yok
- İnternet izni yok; fotoğraflar telefondan çıkmaz
- Fotoğraflar: `DCIM/IbnulHeysem`
- HDR+ hata günlükleri: `Download/IbnulHeysem`

## HDR+ (v0.2)

Ana, geniş ve ön kamerada sürekli RAW akışı 8 karelik halka tampona alınır. Deklanşöre basınca
son 8 kare GPU'ya (OpenGL ES 3.1 compute) kopyalanır ve:

1. Gri piramit (4 katman) ve karo hizalama (karo 16/16/16/8, arama yarıçapı 2/4/4/4)
2. Piksel düzeyinde sağlam birleştirme: fark, sensörün gürültü profiline göre küçükse eklenir,
   büyükse (hareket, hizalama hatası) dışarıda kalır
3. Lens gölgeleme + beyaz denge + Malvar-He-Cutler demozaik + kameranın renk matrisi
4. Ton eğrisi (yumuşak omuz), sRGB, hafif S eğrisi, keskinleştirme, döndürme → JPEG

RAW açıksa birleştirilmiş DNG de kaydedilir. Shader'lar `app/src/main/assets/shaders` altında.

## Gece modu (v0.3)

Üst çubuktaki **GECE** düğmesiyle açılır (ana, geniş, ön kamera). Deklanşöre basınca:

1. Önizlemenin otomatik pozlamasından toplam ışık hedefi çıkarılır; kare başına en çok 1/5 sn ve
   ISO 800 (gerçek analog sınır) olacak şekilde bölünür. 6–15 kare, toplam ~3 sn.
   Pro modda ISO/enstantane elle verilmişse onlar kullanılır (sehpada uzun pozlama).
2. Kareler art arda manuel pozlamayla çekilir (odak ve beyaz denge kilitli) ve geldikçe GPU'ya
   kopyalanır.
3. En net kare (gradyan enerjisi en yüksek) referans seçilir; titremeyle bulanık kareler referans olmaz.
4. Frekans alanında Wiener birleştirme: 16x16 karolar, 8 piksel bindirme, yükseltilmiş kosinüs
   penceresi; fark sensör gürültüsünden büyükse referansa yaklaşılır (`WIENER_K`).
5. ISO 800 ve 1/5 sn yetmediyse eksik parlaklık birleştirmeden sonra dijital kazançla tamamlanır.

Sentetik sınama (12 kare, ISO 800): gürültü 2,95 kat az (üst sınır 3,46), PSNR +7,4 dB,
hareketli nesnede hayalet yok, bulanık kare en düşük netlik puanını aldı.

## Derleme

`main` dalına her gönderimde GitHub Actions APK'yı derler ve **Releases** sayfasına koyar.
Sürüm numarası `gradle.properties` içindeki `appVersionPrefix` + derleme numarasıdır.
İmza anahtarı sabittir, yeni sürümler eskisinin üzerine kurulur.

## Sürüm planı

- **v0.1** Temel kamera: önizleme, dokunarak odak/pozlama, lens seçimi, JPEG + DNG, Pro mod
- **v0.2** RAW halka tampon, GPU'da hizalama ve birleştirme (HDR+ çekirdeği)
- **v0.3** Gece modu
- **v0.4** HDR ve ton ayarı
- **v0.5** Ayar turları

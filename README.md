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

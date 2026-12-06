# İbnü'l Heysem

Redmi Note 13 Pro+ için GCam benzeri, çok kareli RAW işleme yapan kamera uygulaması.

- Kotlin + Camera2, ek kütüphane yok
- İnternet izni yok; fotoğraflar telefondan çıkmaz
- Fotoğraflar: `DCIM/IbnulHeysem`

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

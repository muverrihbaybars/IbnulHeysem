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

1. Önizlemenin otomatik pozlamasından toplam ışık hedefi çıkarılır; kare başına en çok 1/8 sn ve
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

## HDR ve ton (v0.4)

1. **Parlak bölge kurtarma:** Deklanşöre basınca referans karede beyaza yakın piksel oranı ölçülür
   (seyrek örnek, ~250 bin piksel). %0,1'i geçerse aynı odak ve beyaz dengeyle 2 EV koyu bir RAW kare
   çekilir, referansa hizalanır ve kırpılmaya yakın kanallar (0,85–0,97) ondan tamamlanır
   (`hdr_dark.comp`; `max(birleşik, koyu)`: koyu kare parlak bölgeyi karartamaz).
2. **Yerel ton eşleme:** Üç sanal pozlama (-2 EV, 0, +2 EV; gecede +1 EV) ton eğrisinden geçirilir,
   Mertens ağırlıklarıyla 6 katmanlı Laplace piramidinde birleştirilir (`ltm_*.comp`). Sonuç yarım
   çözünürlüklü bir kazanç haritasıdır; demozaik bunu doğrusal renge uygular. Gölgeler açılır, gökyüzü
   ve pencere ayrıntısı geri gelir, orta tonlar az değişir.
3. Hafif doygunluk desteği (1,1).

Ayarlar `HdrProcessor.kt` başında: `HDR_CLIP_*`, `LTM_*`, `SATURATION`; `CameraController.kt`
başında `HDR_CLIP_LEVEL`, `HDR_CLIP_FRACTION`, `HDR_DARK_STOPS`.

Sentetik sınama (pencere kırpmanın 4 katına kadar parlak): pencere hatası 1,41 → 0,013; pencerede
beyaza kırpılan piksel %98 → %0; gölge 0,13 → 0,23; orta ton 0,46 → 0,45; pencere kenarında hale ~%2.

## Uzaysal gürültü azaltma (v0.6)

Birleştirmeden sonra kalan gürültü tek kare içinde temizlenir (sıcak piksel temizliğinden hemen sonra,
Bayer verisinde, beyaz denge ve demozaikten önce). Beklenen gürültü sensörün gürültü profilinden ve
birleştirilen kare sayısından hesaplanır; aydınlık HDR+ çekiminde az, karanlık gece çekiminde çok temizlik
kendiliğinden olur.

1. `dn_prep.comp`: dörtlüler parlaklık (Y) + renk farkı (R-G, B-G) + yeşil farkına çevrilir.
2. `dn_luma.comp`: parlaklıkta yerel benzerlik ortalaması (7x7 alanda 3x3 yamalar). Gürültünün %25'i
   doğal doku için geri bırakılır.
3. `dn_chroma.comp`: renk farkları geniş alanda (±12 dörtlü) ortalanır; parlaklık ya da renk kenarı
   olan yerde ağırlık düşer, renk taşmaz. Sonra Bayer'e geri dönülür.

Ayarlar `HdrProcessor.kt` başında `DN_*`, lense göre güç `LensProfile.denoise` (geniş açıda 1,2).
Shader derlenemezse ya da GPU belleği yetmezse adım atlanır, özet satırında "gürültü azaltma atlandı" yazar.

Sentetik sınama (ISO 800; 8 kare / gece 6 kare / tek kare): düz yüzeyde parlaklık gürültüsü 3 kat,
renk gürültüsü 11 kat az; ortalama parlaklık değişmiyor (%0,4'ten az); %10 karşıtlıklı ince desen
8 karede tam, gecede %92, tek karede %80–86 korunuyor; ince kırmızı çizgilerin rengi tam korunuyor.
Karanlıkta parlaklığı aynı, yalnız rengi değişen ince desen (%50 civarı) zayıflıyor.

## Astro (v0.8)

**GECE** düğmesine ikinci kez dokununca **ASTRO** olur (üçüncüde kapanır). Telefon sehpada olmalı.
Deklanşörden sonra 3 sn geri sayım (dokunmanın sarsıntısı geçsin; yeniden basmak iptal eder).

1. Kare başına uzun pozlama, ISO ≤800: ana kamerada 16 sn, geniş açıda 20 sn, önde 8 sn; toplam ~2 dk
   (önde 1 dk), 4–15 kare. Gökyüzü önizlemede çok karanlıksa hedef ISO 800 × 16 sn; daha aydınlıksa
   önizleme pozlamasının 4 katı. Pro modda ISO/enstantane elle verilebilir. Odak sonsuz (Pro'da elle
   odak verilmişse o), OIS kapalı. Makroda astro yok.
2. İlk 4 kareden sıcak/ölü piksel haritası (`astro_mask.comp`): bir piksel ancak karelerin çoğunda aynı
   yerde aykırıysa ve ışığı bitişik piksellere yayılmamışsa kusurludur (yıldızlar kareden kareye kayar
   ve yana yayılır). Her kare birleştirilmeden önce düzeltilir (`astro_fix.comp`). Gece yolundaki son
   tek nokta temizliği astroda kapalı (yıldızları da siliyordu).
3. Gökyüzü hareket modeli (`HdrProcessor.fitSky`): kaydırma çizelgesindeki sıfırdan uzak tepe
   gökyüzünün kaymasıdır; karolara afin model oturtulur. Gürültüden başka bir şey içermeyen gök karoları
   modelin kaydırmasını alır, sıfırda kalan yer karoları yerinde kalır.
4. Wiener birleştirme ve bitirme gece modundaki gibi.

Sentetik sınama (6 kare, 900 yıldız, 300 sıcak piksel, kare başına 0,4–7,4 px gökyüzü kayması):
gece yolunda yıldızların %23–43'ü siliniyordu, astroda %0; yıldız akısı 0,59 → 0,94–0,99; güçlü
sıcak piksellerin %98'i yakalanıyor, 8σ aykırı nokta 24 → 7; gürültü 2,25 kat az (üst sınır 2,45).

## Portre (v0.13)

Üst çubuktaki **PORTRE** düğmesiyle açılır (ana kamera, 1x ve 2x; HDR+ açık olmalı, gece moduyla birlikte
olmaz). Telefonda derinlik algılayıcısı yok; derinlik lensin bulanıklığından çıkarılır (odak taraması):

1. Halka tampondaki HDR+ kareleri özneye odaklıdır (S). Kareler GPU'ya kopyalanınca aynı pozlamayla iki
   RAW kare daha çekilir: yakına (öznenin iki katı diyoptri, N) ve sonsuza (F) odaklı. Her konumda 3 kare
   istenir, lens oturmuş (LENS_STATE durağan) en son kare kullanılır; sonra lens özneye döner.
2. `pt_energy.comp`: her blokta (16x16 sensör pikseli, 32x32'lik pencere) iki bantta Laplace enerjisi ve
   beklenen gürültü enerjisi; odak karelerinde pencere karo hizalamasıyla referansa taşınır.
3. `Portrait.estimate`: gürültü çıkarılmış enerjinin logaritması odak konumuna göre parabol çizer (Gauss
   bulanıklık); üç noktadan tepesi noktanın uzaklığıdır (diyoptri). Güven: kareler arası enerji farkı.
4. `Portrait.fill`: dokusuz bloklar (gök, duvar, ten) renk kılavuzlu yayılmayla doldurulur: değer yalnız
   rengi benzer komşulardan yol boyunca gelir; bağı olmayan bölge uzak arka plana gider. Kaba ızgaradan
   başlayan kırmızı-siyah Gauss-Seidel (CPU, ~100 ms).
5. Bulanıklık yarıçapı: odaktan %30 içinde 0, sonsuzdaki arka planda görüntü genişliğinin %1,2'si (2x'te
   1,5 katı), ön planda en çok bunun 1,5 katı. Özne 2 m'den uzaksa orantılı azalır, 6,7 m'den uzaksa portre
   yapılmaz.
6. `pt_coc` / `pt_bokeh` / `pt_comp`: blok derinliği her pikselin kendi rengiyle tam çözünürlüğe büyütülür
   (en benzer renkli blok); çeyrek çözünürlükte disk bulanıklığı (128 örnek, komşunun ışığı ancak kendi
   yarıçapı yetiyorsa gelir; odaktan uzak komşu net öznenin üstüne taşmaz), kırpılmış parlak noktalar
   güçlendirilir (ışık daireleri). Net ve bulanık görüntü 1–3 px yarıçap aralığında birleştirilir.

Derinlik haritası her çekimde `Download/IbnulHeysem/derinlik_*.png` olarak kaydedilir (solda ölçülen,
koyu kırmızı: güvensiz; ortada doldurulmuş; sağda güven; yakın açık). Deneme menüsünde
"Portre: arka plan bulanıklığı" ve "Portre: dokusuz yerleri doldurma" kapatılabilir.

Sentetik sınama (`sinama/portre`, shader'lar llvmpipe'ta çalıştırıldı; 1 m'de özne, 6,7 m'de dokulu arka
plan, sonsuzda gök, dokusuz duvar, ISO 400; odak kareleri 2–3 px kaymış): blokların %64'ü güvenilir,
ortalama hata 0,11 D (doldurulmuş 0,13 D); özne içi değişim 0,1/255, arka plan ayrıntısı %10'a iniyor,
kenarda özne renginin arka plana taşması (R-G) 17,7 → 5,5. Odak kareleri simetrik olmalı (3 D / 0 D'de
özne 1,39 D ölçülüyor). Az dokulu yüzün iç kısmı 0,6–0,8 D dolduruluyor (odak toleransı içinde, net).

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
- **v0.6** Uzaysal gürültü azaltma
- **v0.7** 2x süper çözünürlük zoom
- **v0.8** Astro (sehpa, uzun pozlama)
- **v0.9** Yanal renk sapması düzeltmesi
- **v0.10** Mor saçak bastırma
- **v0.11** Astro geliştirmeleri (gök/yer ayrımı, sehpa algılama)
- **v0.12** Deneme menüsü (işleme adımlarını kapatma)
- **v0.13** Portre (odak taramasından derinlik, arka plan bulanıklığı)

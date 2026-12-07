// Ortak yardımcılar. Her shader'ın başına eklenir.
// RAW kare, 16 bitlik pikselleri ikişer ikişer uint içinde tutan bir SSBO'dur (little endian).
float rawPx(int idx, uint w) { return float((idx & 1) == 0 ? (w & 0xFFFFu) : (w >> 16)); }

// Ton eğrisi (t üstü yumuşak omuz) ve sRGB kodlaması, tersleriyle. Yerel ton eşleme ve demozaik
// aynı eğriyi kullanır; böylece ton eşlemenin ürettiği kazanç demozaikte birebir karşılık bulur.
float tcurve(float x, float t) { return x <= t ? x : t + (1.0 - t) * (1.0 - exp(-(x - t) / (1.0 - t))); }
float tcurveInv(float y, float t) {
    if (y <= t) return y;
    return t - (1.0 - t) * log(max(1.0 - (y - t) / (1.0 - t), 1.0e-6));
}
float enc(float x) { return x <= 0.0031308 ? 12.92 * x : 1.055 * pow(x, 1.0 / 2.4) - 0.055; }
float encInv(float y) { return y <= 0.04045 ? y / 12.92 : pow((y + 0.055) / 1.055, 2.4); }

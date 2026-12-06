// Ortak yardımcılar. Her shader'ın başına eklenir.
// RAW kare, 16 bitlik pikselleri ikişer ikişer uint içinde tutan bir SSBO'dur (little endian).
float rawPx(int idx, uint w) { return float((idx & 1) == 0 ? (w & 0xFFFFu) : (w >> 16)); }

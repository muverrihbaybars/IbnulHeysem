"""Sentetik portre sahnesi: katmanlar (gök, arka plan, orta nesne, özne, ön plan), her biri kendi
derinliğinde (diyoptri). Bir odak konumunda çekilen kare: her katman ve alfası kendi bulanıklığıyla
(disk + lens σ0) bulanıklaştırılıp uzaktan yakına üst üste konur."""
import numpy as np
from scipy.signal import fftconvolve
from scipy.ndimage import fourier_shift, gaussian_filter

W, H = 1536, 1152
C_PER_D = 9.0      # bulanıklık çapı, RAW pikseli / diyoptri (ana kamera ~9)
SIGMA0 = 0.6       # lensin odaktaki bulanıklığı (RAW pikseli)
rng = np.random.default_rng(7)


def pink(h, w, beta=1.0, seed=0):
    r = np.random.default_rng(seed)
    f = np.fft.fft2(r.standard_normal((h, w)))
    fy = np.fft.fftfreq(h)[:, None]
    fx = np.fft.fftfreq(w)[None, :]
    k = np.sqrt(fx * fx + fy * fy)
    k[0, 0] = 1
    img = np.real(np.fft.ifft2(f / k ** beta))
    return (img - img.mean()) / img.std()


def psf(d):
    """Çapı d (piksel) olan disk + σ0 Gauss çekirdeği."""
    R = int(np.ceil(d / 2 + 3 * SIGMA0)) + 1
    y, x = np.mgrid[-R:R + 1, -R:R + 1]
    if d < 0.5:
        k = (x == 0) & (y == 0)
        k = k.astype(float)
    else:
        ss = 4
        yy, xx = np.mgrid[0:(2 * R + 1) * ss, 0:(2 * R + 1) * ss]
        xx = (xx + 0.5) / ss - R - 0.5
        yy = (yy + 0.5) / ss - R - 0.5
        disk = (xx * xx + yy * yy <= (d / 2) ** 2).astype(float)
        k = disk.reshape(2 * R + 1, ss, 2 * R + 1, ss).mean(axis=(1, 3))
    k = gaussian_filter(k, SIGMA0, mode="constant")
    return k / k.sum()


def build():
    yy, xx = np.mgrid[0:H, 0:W].astype(float)
    layers = []
    # 1) Gök: yumuşak geçiş, dokusuz (sonsuz)
    sky = np.zeros((H, W, 3)); a = (yy < H * 0.22).astype(float)
    t = yy / (H * 0.22)
    sky[..., 0] = 0.35 + 0.1 * t; sky[..., 1] = 0.5 + 0.1 * t; sky[..., 2] = 0.8
    layers.append(("gök", 0.0, sky * 0.6, a))
    # 2) Arka plan (6,7 m): ağaç/duvar dokusu + ışık noktaları
    n = pink(H, W, 1.0, 1)
    bg = np.zeros((H, W, 3))
    base = 0.18 * np.exp(0.5 * n)
    bg[..., 0] = base * 0.7; bg[..., 1] = base * 1.0; bg[..., 2] = base * 0.55
    for i in range(16):
        cx, cy = rng.uniform(0.05, 0.95) * W, rng.uniform(0.25, 0.6) * H
        m = (xx - cx) ** 2 + (yy - cy) ** 2 < 9
        bg[m] = [3.0, 2.6, 1.8]
    # düz duvar bölgesi (dokusuz, arka planda)
    wall = (xx > W * 0.72) & (yy > H * 0.55)
    bg[wall] = [0.30, 0.27, 0.22]
    a = (yy >= H * 0.22 - 1).astype(float)
    layers.append(("arka plan", 0.15, bg, a))
    # 3) Orta nesne (2,2 m): sağda bir direk
    mid = np.zeros((H, W, 3)); a = ((xx > W * 0.80) & (xx < W * 0.86) & (yy > H * 0.3)).astype(float)
    tex = 0.25 * np.exp(0.4 * pink(H, W, 0.8, 3))
    mid[..., 0] = tex * 0.9; mid[..., 1] = tex * 0.8; mid[..., 2] = tex * 0.7
    layers.append(("orta", 0.45, mid, a))
    # 4) Özne (1 m): saç, yüz (az doku), gövde (kırmızı kumaş)
    subj = np.zeros((H, W, 3))
    cx, cy = W * 0.45, H * 0.42
    head = ((xx - cx) / (W * 0.11)) ** 2 + ((yy - cy) / (H * 0.19)) ** 2 < 1
    hair = (((xx - cx) / (W * 0.125)) ** 2 + ((yy - cy + H * 0.03) / (H * 0.2)) ** 2 < 1) & ~(head & (yy > cy - H * 0.08))
    body = ((xx - cx) / (W * 0.24)) ** 2 + ((yy - H * 1.02) / (H * 0.42)) ** 2 < 1
    neck = (abs(xx - cx) < W * 0.04) & (yy > cy) & (yy < H * 0.7)
    skin_t = 0.32 * (1 + 0.02 * pink(H, W, 1.2, 4))
    subj[..., 0] = skin_t * 1.0; subj[..., 1] = skin_t * 0.72; subj[..., 2] = skin_t * 0.58
    feats = np.zeros((H, W), bool)
    for ex in (-0.04, 0.04):
        feats |= ((xx - cx - ex * W) / 14) ** 2 + ((yy - cy + 0.02 * H) / 7) ** 2 < 1
    feats |= (abs(xx - cx) < 30) & (abs(yy - cy - 0.09 * H) < 4)
    subj[feats & head] *= 0.35
    strands = 0.06 * np.exp(0.6 * gaussian_filter(rng.standard_normal((H, W)), (6, 0.8)) * 3)
    hm = hair & ~head
    for c, s in enumerate((1.0, 0.8, 0.6)):
        subj[..., c][hm] = (strands * s)[hm]
    cloth = 0.22 * (1 + 0.25 * np.sin(xx * 0.9) * np.sin(yy * 0.9) + 0.15 * pink(H, W, 0.5, 5))
    bm = body & ~head
    subj[..., 0][bm] = cloth[bm] * 1.0; subj[..., 1][bm] = cloth[bm] * 0.15; subj[..., 2][bm] = cloth[bm] * 0.12
    a = (head | hair | body | neck).astype(float)
    layers.append(("özne", 1.0, subj, a))
    # 5) Ön plan (0,38 m): sol altta yapraklar
    fg = np.zeros((H, W, 3))
    leaf = gaussian_filter(rng.standard_normal((H, W)), 9) > 0.05
    a = (leaf & (xx < W * 0.2) & (yy > H * 0.7)).astype(float)
    lt = 0.15 * np.exp(0.5 * pink(H, W, 0.8, 6))
    fg[..., 0] = lt * 0.4; fg[..., 1] = lt * 1.0; fg[..., 2] = lt * 0.3
    layers.append(("ön plan", 2.6, fg, a))
    # Gerçek derinlik (en öndeki katman)
    depth = np.zeros((H, W))
    for _, d, _, a in layers:
        depth[a > 0.5] = d
    return layers, depth


def render(layers, focus, shift=(0.0, 0.0)):
    img = np.zeros((H, W, 3))
    for _, d, col, a in layers:
        k = psf(C_PER_D * abs(focus - d))
        ab = fftconvolve(a, k, mode="same")
        cb = np.stack([fftconvolve(col[..., c] * a, k, mode="same") for c in range(3)], -1)
        img = img * (1 - ab[..., None]) + cb
    if shift != (0.0, 0.0):
        for c in range(3):
            img[..., c] = np.real(np.fft.ifft2(fourier_shift(np.fft.fft2(img[..., c]), shift)))
    return np.maximum(img, 0)


def to_raw(img, s=1.2e-4, o=1.6e-6, seed=0, black=64.0, white=1023.0):
    """Tek renkli 'Bayer': bütün kanallar parlaklık. Gürültü: varyans s·x + o (beyaz = 1)."""
    r = np.random.default_rng(seed)
    y = img @ np.array([0.25, 0.5, 0.25])
    y = y + r.standard_normal(y.shape) * np.sqrt(np.maximum(s * y + o, 0))
    v = np.clip(black + (white - black) * y, 0, white)
    return np.round(v).astype(np.uint16)

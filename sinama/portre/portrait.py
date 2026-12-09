"""Portrait.kt'nin Python karşılığı (CPU kısmı): blok enerjilerinden derinlik ve güven, renk
kılavuzlu doldurma. Kotlin'e birebir aktarılır."""
import numpy as np

FLOOR = 0.25        # gürültü düzeltmeli enerjinin tabanı (gürültü enerjisinin payı)
CONF0, CONF1 = 1.0, 6.0   # güven: karelerin enerji farkı / gürültü enerjisi bu aralıkta 0 → 1
RANGE_SIGMA = 0.08  # doldurmada renk benzerliği (sRGB)
LEVELS = (1, 2, 4, 8, 16, 32)
K5 = np.array([1, 4, 6, 4, 1]) / 16.0
KEEP = 4.0          # güvenilir blokta kendi tahmininin ağırlığı (doldurmaya göre)


def smoothstep(a, b, x):
    t = np.clip((x - a) / (b - a), 0, 1)
    return t * t * (3 - 2 * t)


def estimate(eS, eN, eF, xS, xN, xF, bw=None, bh=None):
    """e*: (n, 2) dizileri (enerji, gürültü enerjisi). x*: karelerin odak konumu (diyoptri).
    Döner: tahmin (diyoptri), güven [0,1]."""
    nz = np.maximum(eS[:, 1], 1e-12)
    xs = np.array([xF, xS, xN])
    E = np.stack([eF[:, 0], eS[:, 0], eN[:, 0]], 1)
    ec = np.maximum(E - nz[:, None], FLOOR * nz[:, None])
    y = np.log(ec)
    spread = (ec.max(1) - ec.min(1)) / nz
    conf = smoothstep(CONF0, CONF1, spread)
    x1, x2, x3 = xs
    y1, y2, y3 = y[:, 0], y[:, 1], y[:, 2]
    den = (x1 - x2) * (x1 - x3) * (x2 - x3)
    A = (x3 * (y2 - y1) + x2 * (y1 - y3) + x1 * (y3 - y2)) / den
    B = (x3 * x3 * (y1 - y2) + x2 * x2 * (y3 - y1) + x1 * x1 * (y2 - y3)) / den
    best = xs[np.argmax(y, 1)]
    with np.errstate(divide="ignore", invalid="ignore"):
        v = np.where(A < 0, -B / (2 * A), best)
    lo = max(0.0, x1 - 0.5 * (x2 - x1))
    hi = x3 + 0.5 * (x3 - x2)
    v = np.clip(np.nan_to_num(v, nan=xS), lo, hi)
    if bw is not None:
        # Kenar blokları: pencere görüntü dışına taşar (odak karelerinde kaydırmayla daha da), güvenilmez
        c2 = conf.reshape(bh, bw)
        c2[0, :] = 0; c2[-1, :] = 0; c2[:, 0] = 0; c2[:, -1] = 0
    return v, conf


def fill(est, conf, guide, bw, bh, levels=LEVELS, keep=KEEP, sigma=RANGE_SIGMA):
    """Güven ağırlıklı, renk kılavuzlu à-trous doldurma. guide: (n, 3) sRGB."""
    e = est.reshape(bh, bw)
    c = conf.reshape(bh, bw)
    g = guide.reshape(bh, bw, 3)
    num = e * c
    den = c.copy()
    kr = 1.0 / (2 * sigma * sigma)
    for st in levels:
        n2 = np.zeros_like(num); d2 = np.zeros_like(den); ws = np.zeros_like(den)
        for j in range(-2, 3):
            for i in range(-2, 3):
                dy, dx = j * st, i * st
                ys = slice(max(0, -dy), min(bh, bh - dy)); yd = slice(max(0, dy), min(bh, bh + dy))
                xs = slice(max(0, -dx), min(bw, bw - dx)); xd = slice(max(0, dx), min(bw, bw + dx))
                # p (ys,xs) ← q = p + (dy, dx)
                gp = g[ys, xs]; gq = g[yd, xd]
                w = K5[j + 2] * K5[i + 2] * np.exp(-((gp - gq) ** 2).sum(-1) * kr)
                n2[ys, xs] += w * num[yd, xd]; d2[ys, xs] += w * den[yd, xd]; ws[ys, xs] += w
        num = n2 / ws; den = d2 / ws
    filled = np.where(den > 1e-6, num / np.maximum(den, 1e-12), np.nan)
    if np.all(np.isnan(filled)):
        return None
    filled = np.where(np.isnan(filled), np.nanmedian(filled), filled)
    out = (keep * c * e + den * filled) / (keep * c + den + 1e-12)
    return out.reshape(-1)


# ---------------------------------------------------------------- v2: renk kılavuzlu yayılma (bağlantılı)
# Enerji: Σ c_i (d_i - t_i)² + ε Σ (d_i - p)² + λ Σ_{i~j} w_ij (d_i - d_j)²,  w_ij = exp(-|g_i - g_j|² / 2σ²)
# Dokusuz bölge, yalnız rengi benzer komşuları üzerinden (yol boyunca) değer alır; uzaktaki aynı renk
# sızmaz. Hiç bağı olmayan bölge p'ye (uzak arka plan) gider. Çözüm: kaba ızgaradan başlayan
# kırmızı-siyah Gauss-Seidel.
LAMBDA = 4.0
EPS = 0.01
SIGMA2 = 0.05
OFFS = ((0, 1), (1, 0), (1, 1), (1, -1))   # 8 komşu (her çift bir kez)


def weights(g, sigma):
    """g: (h, w, 3). Döner: her OFFS için (h, w) ağırlık (p → p+o; dışarıda 0)."""
    h, w, _ = g.shape
    ws = []
    k = 1.0 / (2 * sigma * sigma)
    for dy, dx in OFFS:
        a = np.zeros((h, w))
        ys = slice(0, h - dy); yd = slice(dy, h)
        if dx >= 0:
            xs = slice(0, w - dx); xd = slice(dx, w)
        else:
            xs = slice(-dx, w); xd = slice(0, w + dx)
        diag = 0.7071 if dy and dx else 1.0
        a[ys, xs] = diag * np.exp(-((g[ys, xs] - g[yd, xd]) ** 2).sum(-1) * k)
        ws.append(a)
    return ws


def neighbors_sum(d, ws):
    """Σ_j w_ij d_j ve Σ_j w_ij."""
    h, w = d.shape
    s = np.zeros_like(d); n = np.zeros_like(d)
    for (dy, dx), a in zip(OFFS, ws):
        ys = slice(0, h - dy); yd = slice(dy, h)
        if dx >= 0:
            xs = slice(0, w - dx); xd = slice(dx, w)
        else:
            xs = slice(-dx, w); xd = slice(0, w + dx)
        aw = a[ys, xs]
        s[ys, xs] += aw * d[yd, xd]; n[ys, xs] += aw
        s[yd, xd] += aw * d[ys, xs]; n[yd, xd] += aw
    return s, n


def gs(d, c, t, g, p, lam, eps, sigma, iters):
    ws = weights(g, sigma)
    h, w = d.shape
    par = (np.add.outer(np.arange(h), np.arange(w)) & 1).astype(bool)
    for _ in range(iters):
        for color in (False, True):
            s, n = neighbors_sum(d, ws)
            new = (c * t + eps * p + lam * s) / (c + eps + lam * n)
            m = par == color
            d[m] = new[m]
    return d


def fill2(est, conf, guide, bw, bh, lam=LAMBDA, eps=EPS, sigma=SIGMA2, prior=None, iters=(60, 30)):
    t = est.reshape(bh, bw); c = conf.reshape(bh, bw); g = guide.reshape(bh, bw, 3)
    if c.sum() < 1e-6:
        return None
    if prior is None:
        ok = c > 0.5
        prior = float(np.percentile(t[ok], 10)) if ok.any() else float(np.median(t))
    # Piramit: c toplanır, t güven ağırlıklı, g ortalama
    levels = [(c, t, g)]
    while min(levels[-1][0].shape) > 8:
        c0, t0, g0 = levels[-1]
        hh, ww = (c0.shape[0] + 1) // 2, (c0.shape[1] + 1) // 2
        cp = np.pad(c0, ((0, hh * 2 - c0.shape[0]), (0, ww * 2 - c0.shape[1])))
        tp = np.pad(t0 * c0, ((0, hh * 2 - c0.shape[0]), (0, ww * 2 - c0.shape[1])))
        gp = np.pad(g0, ((0, hh * 2 - c0.shape[0]), (0, ww * 2 - c0.shape[1]), (0, 0)), mode="edge")
        c1 = cp.reshape(hh, 2, ww, 2).sum((1, 3))
        t1 = tp.reshape(hh, 2, ww, 2).sum((1, 3)) / np.maximum(c1, 1e-9)
        g1 = gp.reshape(hh, 2, ww, 2, 3).mean((1, 3))
        levels.append((c1, t1, g1))
    d = None
    for li in range(len(levels) - 1, -1, -1):
        cl, tl, gl_ = levels[li]
        if d is None:
            d = np.full(cl.shape, prior)
        else:
            d = np.repeat(np.repeat(d, 2, 0), 2, 1)[:cl.shape[0], :cl.shape[1]].copy()
        # kaba katmanlarda veri terimi blok sayısıyla büyür; düzgünlük aynı kalsın diye λ de ölçeklenir
        scale = 4.0 ** li
        d = gs(d, cl / scale, tl, gl_, prior, lam, eps, sigma, iters[0] if li > 0 else iters[1])
    return d.reshape(-1)

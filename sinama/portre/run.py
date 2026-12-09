"""Portre hattının uçtan uca sınaması: sentetik sahne → RAW kareler → depo shader'ları (gray, down,
align, pt_*) + portrait.py (CPU) → sonuç görüntüsü ve ölçümler."""
import sys, os, time, json
import numpy as np
from PIL import Image
import moderngl
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from gl import GL, read_tex
import scene
import portrait as P

OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "out")
import os; os.makedirs(OUT, exist_ok=True)

TILE = [16, 16, 16, 8]; RADIUS = [2, 4, 4, 4]; FACTOR = [1, 2, 4, 4]
B = 8
NOISE = (1.2e-4, 1.6e-6)
BLACK, WHITE = 64.0, 1023.0


def enc(x):
    return np.where(x <= 0.0031308, 12.92 * x, 1.055 * np.power(np.maximum(x, 0), 1 / 2.4) - 0.055)


class Frame:
    def __init__(self, gl, raw):
        self.gl = gl
        h, w = raw.shape
        self.w, self.h = w, h
        self.buf = gl.buf(raw.astype(np.uint16).reshape(-1).view(np.uint32))


def pyramid(gl, f, g, sizes, qw, qh):
    f.buf.bind_to_storage_buffer(0)
    g[0].bind_to_image(0, read=False, write=True)
    gl.run("gray", qw, qh, uSize=(qw, qh), uStride=f.w, uBlack=(BLACK,) * 4, uInvRange=1 / (WHITE - BLACK), uExpScale=1.0)
    for l in range(1, 4):
        g[l - 1].use(0)
        g[l].bind_to_image(0, read=False, write=True)
        gl.run("down", sizes[l][0], sizes[l][1], uDstSize=tuple(sizes[l]), uSrcSize=tuple(sizes[l - 1]), uFactor=FACTOR[l])


def align(gl, gRef, gAlt, aligns, sizes, tiles):
    for l in (3, 2, 1, 0):
        gRef[l].use(0); gAlt[l].use(1)
        prev = l < 3
        aligns[l + 1 if prev else l].bind_to_storage_buffer(1)
        aligns[l].bind_to_storage_buffer(2)
        u = dict(uSize=tuple(sizes[l]), uTiles=tuple(tiles[l]), uTile=TILE[l], uRadius=RADIUS[l],
                 uUsePrev=1 if prev else 0, uL2=0 if l == 0 else 1)
        if prev:
            u.update(uPrevTiles=tuple(tiles[l + 1]), uPrevTile=TILE[l + 1], uFactor=FACTOR[l + 1])
        else:
            u.update(uPrevTiles=(1, 1), uPrevTile=1, uFactor=1)
        gl.run("align", tiles[l][0], tiles[l][1], local=8, **u)


def energy(gl, g, sizes, tiles, aligns, bw, bh, use_align):
    out = gl.buf(size=bw * bh * 8)
    g[0].use(0); g[1].use(1)
    aligns[0].bind_to_storage_buffer(2)
    out.bind_to_storage_buffer(7)
    gl.run("pt_energy", bw, bh, local=8, uSize=tuple(sizes[0]), uSize1=tuple(sizes[1]), uBlocks=(bw, bh), uBlock=B,
           uTiles=tuple(tiles[0]), uTile=TILE[0], uUseAlign=1 if use_align else 0, uNoise=NOISE)
    return np.frombuffer(out.read(), "f4").reshape(-1, 2).copy()


def main(cfg):
    t0 = time.time()
    layers, depth = scene.build()
    xs = cfg.get("xs", (1.0, 2.0, 0.0))        # S, N, F
    shifts = cfg.get("shifts", ((0, 0), (2.3, -1.7), (-3.1, 2.6)))
    frames_lin = [scene.render(layers, x, sh) for x, sh in zip(xs, shifts)]
    raws = [scene.to_raw(f, *NOISE, seed=i) for i, f in enumerate(frames_lin)]
    print(f"render {time.time() - t0:.1f}s")
    gl = GL()
    H, W = raws[0].shape
    qw, qh = W // 2, H // 2
    sizes = [[qw, qh]]
    for l in range(1, 4):
        sizes.append([sizes[-1][0] // FACTOR[l], sizes[-1][1] // FACTOR[l]])
    tiles = [[(sizes[l][0] + TILE[l] - 1) // TILE[l], (sizes[l][1] + TILE[l] - 1) // TILE[l]] for l in range(4)]
    gRef = [gl.tex(*sizes[l]) for l in range(4)]
    gAlt = [gl.tex(*sizes[l]) for l in range(4)]
    aligns = [gl.buf(size=tiles[l][0] * tiles[l][1] * 8) for l in range(4)]
    bw, bh = (qw + B - 1) // B, (qh + B - 1) // B
    fr = [Frame(gl, r) for r in raws]
    pyramid(gl, fr[0], gRef, sizes, qw, qh)
    eS = energy(gl, gRef, sizes, tiles, aligns, bw, bh, False)
    es = []
    for f in fr[1:]:
        pyramid(gl, f, gAlt, sizes, qw, qh)
        align(gl, gRef, gAlt, aligns, sizes, tiles)
        al = np.frombuffer(aligns[0].read(), "i4").reshape(-1, 2)
        print("hizalama ortanca", np.median(al, 0))
        es.append(energy(gl, gAlt, sizes, tiles, aligns, bw, bh, True))
    eN, eF = es
    est, conf = P.estimate(eS, eN, eF, xs[0], xs[1], xs[2], bw, bh)

    # Bitmiş görüntü (odak S, gürültüsüz) → rgba8
    sharp = np.clip(enc(scene.render(layers, xs[0])), 0, 1)
    rgb8 = np.round(sharp * 255).astype(np.uint8)
    rgba = np.concatenate([rgb8, np.full((H, W, 1), 255, np.uint8)], -1)
    img = gl.ctx.texture((W, H), 4, data=rgba.tobytes(), dtype="f1")
    FW, FH = W, H
    srcZ = 1.0; cx = 0.0; srcOx = 0.0
    m0 = (cx - srcOx + B) * srcZ - 0.5
    umap = (m0, m0, 2 * B * srcZ, 2 * B * srcZ)
    gbuf = gl.buf(size=bw * bh * 16)
    img.bind_to_image(0, read=True, write=False)
    gbuf.bind_to_storage_buffer(7)
    gl.run("pt_guide", bw, bh, local=8, uImgSize=(FW, FH), uBlocks=(bw, bh), uMap=umap)
    guide4 = np.frombuffer(gbuf.read(), "f4").reshape(-1, 4).copy()
    guide = guide4[:, :3].copy()
    if cfg.get("dump"):
        d = cfg["dump"]
        os.makedirs(d, exist_ok=True)
        for nm, a in (("eS", eS), ("eN", eN), ("eF", eF), ("guide", guide4)):
            a.astype("<f4").tofile(f"{d}/{nm}.bin")
        open(f"{d}/meta.txt", "w").write(f"{bw} {bh} {xs[0]} {xs[1]} {xs[2]}")
    filled = (P.fill2 if cfg.get("v2", True) else P.fill)(est, conf, guide, bw, bh, **cfg.get("fill", {})) if cfg.get("do_fill", True) else est.copy()
    if cfg.get("dump"):
        est.astype("<f4").tofile(f"{cfg['dump']}/py_est.bin"); conf.astype("<f4").tofile(f"{cfg['dump']}/py_conf.bin")
        filled.astype("<f4").tofile(f"{cfg['dump']}/py_filled.bin")
    if cfg.get("kfilled"):
        filled = np.fromfile(cfg["kfilled"], "<f4").astype(float)
        print("Kotlin doldurması kullanılıyor")

    # Gerçek blok derinliği ve ölçümler
    bd = np.zeros(bw * bh); pure = np.zeros(bw * bh, bool)
    for by in range(bh):
        for bx in range(bw):
            blk = depth[by * 2 * B:(by + 1) * 2 * B, bx * 2 * B:(bx + 1) * 2 * B]
            bd[by * bw + bx] = np.median(blk)
            pure[by * bw + bx] = np.ptp(blk) == 0
    res = {}
    ok = conf > 0.5
    res["güvenilir blok %"] = round(100 * ok.mean(), 1)
    res["güvenilir MAE (D)"] = round(float(np.abs(est - bd)[ok & pure].mean()), 3)
    res["doldurulmuş MAE (D)"] = round(float(np.abs(filled - bd)[pure].mean()), 3)
    for name, d in (("gök", 0.0), ("arka plan", 0.15), ("orta", 0.45), ("özne", 1.0), ("ön plan", 2.6)):
        m = pure & (bd == d)
        if m.any():
            res[f"{name}: güven %"] = round(100 * float((conf[m] > 0.5).mean()), 1)
            res[f"{name}: doldurulmuş ortanca"] = round(float(np.median(filled[m])), 2)
            res[f"{name}: doldurulmuş p10-p90"] = [round(float(np.percentile(filled[m], 10)), 2), round(float(np.percentile(filled[m], 90)), 2)]

    # Bulanıklık
    dS = xs[0]; tol = cfg.get("tol", 0.2); dz = tol * dS
    rInfFull = cfg.get("rinf", 49.0)
    coc = (dS, dz, 1.0 / (dS - dz), cfg.get("relmax", 1.5))
    jbu = (1.0 / (2 * 0.6 ** 2), 1.0 / (2 * 0.08 ** 2))
    dbuf = gl.buf(filled.astype("f4"))
    qW, qH = (FW + 3) // 4, (FH + 3) // 4
    q = gl.tex(qW, qH, 4, "f2")
    img.bind_to_image(0, read=True, write=False); q.bind_to_image(1, read=False, write=True)
    dbuf.bind_to_storage_buffer(6); gbuf.bind_to_storage_buffer(7)
    gl.run("pt_coc", qW, qH, uImgSize=(FW, FH), uQSize=(qW, qH), uBlocks=(bw, bh), uMap=umap, uJbu=jbu,
           uCoc=coc, uRInf=rInfFull / 4, uBoost=cfg.get("boost", 2.0), uZTol=cfg.get("ztol", 0.15) * dS)
    T = max(8, int(np.ceil(rInfFull / 4 * coc[3])))
    tw, th = (qW + T - 1) // T, (qH + T - 1) // T
    tm = gl.tex(tw, th)
    q.use(0); tm.bind_to_image(0, read=False, write=True)
    gl.run("pt_tilemax", tw, th, local=8, uQSize=(qW, qH), uTiles=(tw, th), uTile=T)
    qb = gl.tex(qW, qH, 4, "f2")
    q.use(0); tm.use(1); qb.bind_to_image(0, read=False, write=True)
    gl.run("pt_bokeh", qW, qH, uQSize=(qW, qH), uTiles=(tw, th), uTile=T, uTaps=cfg.get("taps", 128), uScale=1.0)
    src = qb
    if cfg.get("pass2", True):
        qb2 = gl.tex(qW, qH, 4, "f2")
        qb.use(0); tm.use(1); qb2.bind_to_image(0, read=False, write=True)
        gl.run("pt_bokeh", qW, qH, uQSize=(qW, qH), uTiles=(tw, th), uTile=T, uTaps=24, uScale=0.3)
        src = qb2
    out = gl.ctx.texture((W, H), 4, dtype="f1")
    img.bind_to_image(0, read=True, write=False); out.bind_to_image(1, read=False, write=True)
    src.use(0); dbuf.bind_to_storage_buffer(6); gbuf.bind_to_storage_buffer(7)
    gl.run("pt_comp", FW, FH, uImgSize=(FW, FH), uQSize=(qW, qH), uBlocks=(bw, bh), uMap=umap, uJbu=jbu,
           uCoc=coc, uRInf=rInfFull, uSharp=cfg.get("sharp", (1.0, 3.0)))
    result = np.frombuffer(out.read(), np.uint8).reshape(H, W, 4)[..., :3]

    # Ölçümler: özne korunuyor mu, arka plan bulanık mı, kenarda hale
    from scipy.ndimage import binary_erosion, binary_dilation, uniform_filter
    subj = depth == 1.0
    core = binary_erosion(subj, iterations=4)
    diff = np.abs(result.astype(float) - rgb8.astype(float)).mean(-1)
    # yüz (dokusuz ten) blokları
    hb = np.zeros(bw * bh, bool)
    yy, xx = np.mgrid[0:bh, 0:bw]
    cxb, cyb = (W * 0.45) / (2 * B), (H * 0.42) / (2 * B)
    hb = ((((xx + 0.5) - cxb) / (W * 0.11 / (2 * B) - 1.5)) ** 2 + (((yy + 0.5) - cyb) / (H * 0.19 / (2 * B) - 1.5)) ** 2 < 1).reshape(-1)
    res["yüz: doldurulmuş p10/ortanca"] = [round(float(np.percentile(filled[hb], 10)), 2), round(float(np.median(filled[hb])), 2)]
    res["özne iç fark (0-255)"] = round(float(diff[core].mean()), 2)
    bgm = (depth == 0.15) & ~binary_dilation(subj, iterations=60)
    lap = lambda a: (4 * a[1:-1, 1:-1] - a[:-2, 1:-1] - a[2:, 1:-1] - a[1:-1, :-2] - a[1:-1, 2:])
    gs = lap(rgb8.mean(-1).astype(float)); gr = lap(result.mean(-1).astype(float))
    res["arka plan ayrıntı oranı"] = round(float((gr ** 2)[bgm[1:-1, 1:-1]].mean() / (gs ** 2)[bgm[1:-1, 1:-1]].mean()), 3)
    ring = binary_dilation(subj, iterations=12) & ~subj & (depth == 0.15)
    # hale: halka bölgesinde, özne rengine (kırmızı/ten) kayma: kırmızı - yeşil farkı artışı
    rr = result.astype(float); ss = rgb8.astype(float)
    res["kenar halkası R-G kayması"] = round(float(((rr[..., 0] - rr[..., 1]) - (ss[..., 0] - ss[..., 1]))[ring].mean()), 2)
    res["süre (sn, llvmpipe)"] = round(time.time() - t0, 1)
    print(json.dumps(res, ensure_ascii=False, indent=1))

    tag = cfg.get("tag", "a")
    Image.fromarray(rgb8).save(f"{OUT}/{tag}_net.png")
    Image.fromarray(result).save(f"{OUT}/{tag}_portre.png")
    def dimg(d):
        return np.clip(d / 2.6 * 255, 0, 255).astype(np.uint8).reshape(bh, bw)
    panel = np.concatenate([dimg(bd), dimg(np.where(conf > 0.5, est, 0)), (conf.reshape(bh, bw) * 255).astype(np.uint8), dimg(filled)], 1)
    Image.fromarray(panel).resize((panel.shape[1] * 3, panel.shape[0] * 3), Image.NEAREST).save(f"{OUT}/{tag}_derinlik.png")
    return res


if __name__ == "__main__":
    cfg = json.loads(sys.argv[1]) if len(sys.argv) > 1 else {}
    main(cfg)

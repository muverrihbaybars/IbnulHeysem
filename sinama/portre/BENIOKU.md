# Portre sentetik sınaması

Depodaki shader'lar (gray, down, align, pt_*) llvmpipe üzerinde (moderngl, EGL) çalıştırılır; CPU kısmı
(`portrait.py`) `Portrait.kt`'nin karşılığıdır (`estimate` birebir, `fill2` aynı denklem).

    pip install moderngl numpy scipy pillow
    python3 run.py '{"tag":"a","boost":8,"tol":0.3}'

`out/` altına net görüntü, portre sonucu ve derinlik paneli (gerçek / ölçülen / güven / doldurulmuş) yazılır.

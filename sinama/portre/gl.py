"""Depo shader'larını llvmpipe üzerinde (moderngl, EGL) çalıştırma yardımcıları.
HdrProcessor.kt'deki gibi: '#version 310 es' + precision + common.glsl + gövde."""
import moderngl
import numpy as np
import sys

import os
SH = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "app", "src", "main", "assets", "shaders")


class GL:
    def __init__(self, shader_dir=SH):
        self.ctx = moderngl.create_standalone_context(backend="egl", require=430)
        self.dir = shader_dir
        self.common = open(f"{shader_dir}/common.glsl").read()
        self.progs = {}

    def prog(self, name):
        if name not in self.progs:
            body = open(f"{self.dir}/{name}.comp").read()
            src = "#version 310 es\nprecision highp float;\nprecision highp int;\n" + self.common + "\n" + body
            self.progs[name] = self.ctx.compute_shader(src)
        return self.progs[name]

    def tex(self, w, h, comps=1, dtype="f4", data=None):
        t = self.ctx.texture((w, h), comps, data=data, dtype=dtype)
        t.filter = (moderngl.NEAREST, moderngl.NEAREST)
        t.repeat_x = False
        t.repeat_y = False
        return t

    def buf(self, data=None, size=None):
        if data is not None:
            return self.ctx.buffer(np.ascontiguousarray(data).tobytes())
        return self.ctx.buffer(reserve=int(size))

    def run(self, name, gx, gy, local=16, **u):
        p = self.prog(name)
        for k, v in u.items():
            if k in p:
                p[k].value = v
        p.run((gx + local - 1) // local, (gy + local - 1) // local, 1)
        self.ctx.finish()


def read_tex(t, comps, dtype="f4"):
    a = np.frombuffer(t.read(), dtype=dtype)
    return a.reshape(t.height, t.width, comps) if comps > 1 else a.reshape(t.height, t.width)

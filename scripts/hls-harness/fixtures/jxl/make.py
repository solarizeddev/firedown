import sys, numpy as np, imagecodecs
out = sys.argv[1]
def img(w, h, seed):
    y, x = np.mgrid[0:h, 0:w]
    a = np.stack([(x * 255 // max(1, w - 1)), (y * 255 // max(1, h - 1)), ((x + y + seed * 37) % 256)], -1)
    return a.astype(np.uint8)
def save(name, data, **kw):
    open(out + "/" + name, "wb").write(imagecodecs.jpegxl_encode(data, **kw))
save("div8.jxl", img(640, 480, 1), distance=1.0)
save("odd.jxl", img(301, 203, 2), distance=1.0)
save("ratio169.jxl", img(1280, 720, 3), distance=1.0)
save("big.jxl", img(5000, 40, 4), distance=1.0)
save("tall.jxl", img(33, 4000, 5), distance=1.0)
save("container.jxl", img(500, 300, 6), distance=1.0, usecontainer=True)
save("lossless.jxl", img(200, 150, 7), lossless=True)
rgba = np.concatenate([img(320, 240, 8), np.full((240, 320, 1), 128, np.uint8)], -1)
save("alpha.jxl", rgba, distance=1.0)
frames = np.stack([img(160, 120, i) for i in range(5)])
save("anim.jxl", frames, distance=1.0)

from PIL import Image, ImageFilter
import numpy as np

src = Image.open("src_approved.png").convert("RGB")
W = 1600
im = src.resize((W, W), Image.LANCZOS)
a = np.asarray(im).astype(np.float32)
mn = a.min(axis=2); sat = a.max(axis=2) - mn
alpha = np.clip((mn - 150) / (218 - 150), 0, 1) * np.clip((70 - sat) / 45, 0, 1)
al = Image.fromarray((alpha * 255).astype(np.uint8)).filter(ImageFilter.GaussianBlur(1.2))
grown = np.asarray(Image.fromarray(((alpha > 0.01) * 255).astype(np.uint8)).filter(ImageFilter.MaxFilter(41))) > 127
known = ~grown

# 用已知蓝色像素拟合二次曲面（无残影、天然平滑）
ys, xs = np.nonzero(known)
step = max(1, len(xs) // 120000)
xs, ys = xs[::step], ys[::step]
X = xs / W; Y = ys / W
A = np.stack([np.ones_like(X), X, Y, X*X, X*Y, Y*Y], axis=1)
vals = a[ys, xs, :]
coef, *_ = np.linalg.lstsq(A, vals, rcond=None)

gx, gy = np.meshgrid(np.linspace(0, 1, W), np.linspace(0, 1, W))
B = np.stack([np.ones_like(gx), gx, gy, gx*gx, gx*gy, gy*gy], axis=-1)
bg = (B @ coef).clip(0, 255)
bgI = Image.fromarray(bg.astype(np.uint8))

# 叠回原图的柔和光照（大半径模糊，避开箭头）
hf = np.asarray(im.filter(ImageFilter.GaussianBlur(180))).astype(np.float32)
hf_s = np.asarray(im.filter(ImageFilter.GaussianBlur(400))).astype(np.float32)
relief = (hf - hf_s) * 1.6
off = (a[known].mean(axis=0) - bg[known].mean(axis=0))
bg = bg + off + relief * 0.25
# 提一点饱和度，贴近原图观感
lum = bg.mean(axis=2, keepdims=True)
bg = lum + (bg - lum) * 1.12
bgI = Image.fromarray(bg.clip(0, 255).astype(np.uint8))

bgI.save("layer_bg_1600.png")
bgI.resize((2048, 2048), Image.LANCZOS).save("layer_bg_2048.png")

al_full = al.resize((2048, 2048), Image.LANCZOS)
white = Image.new("RGBA", (2048, 2048), (255, 255, 255, 255)); white.putalpha(al_full)
shadow = Image.new("RGBA", (2048, 2048), (0, 0, 0, 0))
shadow.paste(Image.new("RGBA", (2048, 2048), (8, 22, 70, 255)), (0, 22), al_full.point(lambda x: int(x * 0.5)))
fg = Image.alpha_composite(shadow.filter(ImageFilter.GaussianBlur(18)), white)
fg.save("layer_fg_2048.png")

comp = Image.alpha_composite(bgI.resize((2048,2048), Image.LANCZOS).convert("RGBA"), fg)
comp.resize((512, 512), Image.LANCZOS).save("split_check.png")
bgI.resize((420, 420), Image.LANCZOS).save("x_bg.png")
print("ok")

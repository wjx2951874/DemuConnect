from PIL import Image, ImageDraw
import os, base64, io

ROOT = "/home/user/Doubao/chats/38453481291533570"
bg = Image.open("layer_bg_2048.png").convert("RGB")
fg = Image.open("layer_fg_2048.png").convert("RGBA")

def squircle(im, radius_frac=0.235):
    S = im.size[0]
    m = Image.new("L", (S, S), 0)
    ImageDraw.Draw(m).rounded_rectangle([0, 0, S - 1, S - 1], radius=int(S * radius_frac), fill=255)
    out = im.convert("RGBA"); out.putalpha(m); return out

def compose(arrow_scale=1.0):
    """箭头层按比例缩放后居中叠加到背景上"""
    S = bg.size[0]
    f = fg
    if arrow_scale != 1.0:
        n = int(S * arrow_scale)
        f = Image.new("RGBA", (S, S), (0,0,0,0))
        sm = fg.resize((n, n), Image.LANCZOS)
        f.paste(sm, ((S - n)//2, (S - n)//2), sm)
    return Image.alpha_composite(bg.convert("RGBA"), f)

full = compose()                     # 设计原貌（用于旧版图标/桌面/网页）
adaptive_arrow = fg                  # 自适应前景：原样，系统会按 66% 安全区裁
# 自适应前景需要缩到安全区：把箭头整体缩到 66%
S = fg.size[0]
fg_safe = Image.new("RGBA", (S, S), (0,0,0,0))
sm = fg.resize((int(S*0.66), int(S*0.66)), Image.LANCZOS)
fg_safe.paste(sm, ((S-int(S*0.66))//2, (S-int(S*0.66))//2), sm)

DENS = {"mdpi":1, "hdpi":1.5, "xhdpi":2, "xxhdpi":3, "xxxhdpi":4}
for d, k in DENS.items():
    out = f"{ROOT}/app/src/main/res/mipmap-{d}"
    os.makedirs(out, exist_ok=True)
    squircle(full).resize((int(48*k), int(48*k)), Image.LANCZOS).save(f"{out}/ic_launcher.png")
    bg.resize((int(108*k), int(108*k)), Image.LANCZOS).save(f"{out}/ic_launcher_background.png")
    fg_safe.resize((int(108*k), int(108*k)), Image.LANCZOS).save(f"{out}/ic_launcher_foreground.png")

# 通知栏小图标（单色剪影，白色箭头）
for d in ["mdpi","hdpi","xhdpi","xxhdpi","xxxhdpi"]:
    pass

# 桌面端
dt = f"{ROOT}/desktop/src/assets"
os.makedirs(dt, exist_ok=True)
icon512 = squircle(full).resize((512, 512), Image.LANCZOS)
icon512.save(f"{dt}/icon.png")
icon512.resize((256, 256), Image.LANCZOS).save(f"{dt}/icon-256.png")
squircle(full).resize((256, 256), Image.LANCZOS).save(
    f"{dt}/icon.ico", sizes=[(16,16),(24,24),(32,32),(48,48),(64,64),(128,128),(256,256)])
squircle(full).resize((64, 64), Image.LANCZOS).save(f"{dt}/tray.png")

# 网页 / PWA
pw = f"{ROOT}/assets/pwa"
os.makedirs(pw, exist_ok=True)
def svg_wrap(png_img, name, pad_frac=0.0, bgfill=True):
    buf = io.BytesIO(); png_img.save(buf, format="PNG"); b64 = base64.b64encode(buf.getvalue()).decode()
    S = png_img.size[0]
    open(f"{pw}/{name}.svg", "w").write(
        f'<svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" '
        f'width="{S}" height="{S}" viewBox="0 0 {S} {S}">'
        f'<image width="{S}" height="{S}" xlink:href="data:image/png;base64,{b64}"/></svg>')

svg_wrap(squircle(full).resize((192,192), Image.LANCZOS), "icon-192")
svg_wrap(squircle(full).resize((512,512), Image.LANCZOS), "icon-512")
# maskable：满底 + 箭头缩到 66% 安全区
maskable = Image.new("RGBA", (2048, 2048))
maskable.paste(bg, (0,0))
maskable = Image.alpha_composite(maskable.convert("RGBA"), fg_safe)
svg_wrap(maskable.resize((512,512), Image.LANCZOS), "maskable-512")

# 品牌 favicon
br = f"{ROOT}/assets/brand"
svg_wrap(squircle(full).resize((64,64), Image.LANCZOS), "favicon")
svg_wrap(squircle(full).resize((256,256), Image.LANCZOS), "logo-mark")

# 浏览器标签用的小图（内嵌到 console.html 用）
squircle(full).resize((64,64), Image.LANCZOS).save("favicon64.png")
print("all ok")

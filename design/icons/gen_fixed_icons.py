#!/usr/bin/env python3
"""从用户选定的原图生成各端图标（修正版）。

原则：不重绘箭头，只做“裁切 + 缩放 + 遮罩”，保住原图的立体倒角和投影。
产出：
  mipmap-*/ic_launcher.png        传统图标（圆角方，外部透明）
  mipmap-*/ic_launcher_background.png  自适应背景层（满底渐变）
  mipmap-*/ic_launcher_foreground.png  自适应前景层（箭头居中，占 72/108）
"""
import os

from PIL import Image, ImageDraw, ImageFilter

ROOT = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(ROOT, "src_approved.png")
RES = os.path.abspath(os.path.join(ROOT, "..", "..", "app", "src", "main", "res"))

DENSITIES = {
    "mdpi": 1.0,
    "hdpi": 1.5,
    "xhdpi": 2.0,
    "xxhdpi": 3.0,
    "xxxhdpi": 4.0,
}
LEGACY_DP = 48
ADAPTIVE_DP = 108
# 自适应图标 108dp 里只有中间 72dp 是安全可见区，箭头按 72/108 缩放。
SAFE_RATIO = 72 / 108


def load_source() -> Image.Image:
    image = Image.open(SRC).convert("RGBA")
    return image.resize((1536, 1536), Image.LANCZOS)


def rounded_mask(size: int, radius_ratio: float) -> Image.Image:
    mask = Image.new("L", (size, size), 0)
    draw = ImageDraw.Draw(mask)
    draw.rounded_rectangle([0, 0, size - 1, size - 1], radius=int(size * radius_ratio), fill=255)
    return mask


def legacy_icon(src: Image.Image, size: int) -> Image.Image:
    """原图整体缩小 + 圆角遮罩：外部那块白底直接抠成透明，箭头一点不动。"""
    scaled = src.resize((size, size), Image.LANCZOS)
    scaled.putalpha(rounded_mask(size, 288 / 1536))
    return scaled


def arrow_layer(src: Image.Image) -> Image.Image:
    """把箭头从蓝色底上取出来。

    判据用“中性色 + 亮”：箭头是白/浅灰（色度接近 0），蓝底和它四角那圈
    玻璃高光是带蓝的，按色度就能分开；外圈白底另外用内缩的圆角遮罩挡掉。
    """
    width, height = src.size
    px = src.load()
    inner = 40
    mask = Image.new("L", (width, height), 0)
    ImageDraw.Draw(mask).rounded_rectangle(
        [inner, inner, width - inner - 1, height - inner - 1],
        radius=max(10, 288 - inner),
        fill=255,
    )
    mask_px = mask.load()
    layer = Image.new("RGBA", (width, height), (0, 0, 0, 0))
    out = layer.load()
    for y in range(height):
        for x in range(width):
            if mask_px[x, y] < 250:
                continue
            r, g, b = px[x, y][:3]
            high, low = max(r, g, b), min(r, g, b)
            if low <= 180 or high - low >= 16:
                continue
            alpha = 255 if low >= 225 else int((low - 180) / 45 * 255)
            out[x, y] = (255, 255, 255, alpha)
    bbox = layer.getbbox()
    return layer.crop(bbox) if bbox else layer


def background_layer(src: Image.Image, size: int) -> Image.Image:
    """满底渐变：取原图上下两端的蓝色，中间用插值，保证任何尺寸都不露白。"""
    top = src.getpixel((src.width // 2, int(src.height * 0.12)))
    bottom = src.getpixel((src.width // 2, int(src.height * 0.88)))
    column = Image.new("RGB", (1, size))
    for y in range(size):
        t = y / max(1, size - 1)
        column.putpixel(
            (0, y),
            (
                int(top[0] + (bottom[0] - top[0]) * t),
                int(top[1] + (bottom[1] - top[1]) * t),
                int(top[2] + (bottom[2] - top[2]) * t),
            ),
        )
    return column.resize((size, size)).convert("RGBA")


def foreground_layer(arrows: Image.Image, size: int) -> Image.Image:
    canvas = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    target = int(size * SAFE_RATIO * 0.94)
    scale = min(target / arrows.width, target / arrows.height)
    art = arrows.resize((max(1, int(arrows.width * scale)), max(1, int(arrows.height * scale))), Image.LANCZOS)
    # 轻微投影，叠在深色背景上也立得住
    shadow = Image.new("RGBA", canvas.size, (0, 0, 0, 0))
    shadow.paste((0, 0, 0, 90), ((size - art.width) // 2, (size - art.height) // 2 + int(size * 0.012)), art)
    canvas.alpha_composite(shadow.filter(ImageFilter.GaussianBlur(size * 0.012)))
    canvas.alpha_composite(art, ((size - art.width) // 2, (size - art.height) // 2))
    return canvas


def main() -> None:
    src = load_source()
    arrows = arrow_layer(src)
    print(f"箭头图层 {arrows.width}x{arrows.height}")
    for name, scale in DENSITIES.items():
        folder = os.path.join(RES, f"mipmap-{name}")
        os.makedirs(folder, exist_ok=True)
        legacy = int(LEGACY_DP * scale)
        adaptive = int(ADAPTIVE_DP * scale)
        legacy_icon(src, legacy).save(os.path.join(folder, "ic_launcher.png"))
        background_layer(src, adaptive).save(os.path.join(folder, "ic_launcher_background.png"))
        foreground_layer(arrows, adaptive).save(os.path.join(folder, "ic_launcher_foreground.png"))
        print(f"{name}: legacy={legacy} adaptive={adaptive}")

    # 桌面端 / 网页端同源
    for path, size in [
        ("desktop/src/assets/icon.png", 512),
        ("desktop/src/assets/icon-256.png", 256),
        ("desktop/src/assets/tray.png", 64),
    ]:
        full = os.path.abspath(os.path.join(ROOT, "..", "..", path))
        if os.path.isdir(os.path.dirname(full)):
            legacy_icon(src, size).save(full)

    ico = os.path.abspath(os.path.join(ROOT, "..", "..", "desktop", "src", "assets", "icon.ico"))
    if os.path.isdir(os.path.dirname(ico)):
        legacy_icon(src, 256).save(ico, sizes=[(16, 16), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)])
    print("done")


if __name__ == "__main__":
    main()
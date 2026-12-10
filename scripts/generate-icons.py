#!/usr/bin/env python3
"""Generate launcher + splash PNGs (dark premium: near-black bg, white '9').

Binary PNGs are not stored in the GitHub repo (snapshot push is UTF-8 only),
so CI runs this before building. Locally: pip install pillow && python3 scripts/generate-icons.py
"""
import os
from PIL import Image, ImageDraw, ImageFont

BG = (10, 10, 12)
FG = (255, 255, 255)
RES = os.path.join(os.path.dirname(__file__), "..", "android", "app", "src", "main", "res")
FONT_CANDIDATES = [
    "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",
    "/usr/share/fonts/truetype/liberation/LiberationSans-Bold.ttf",
]


def font(size):
    for path in FONT_CANDIDATES:
        if os.path.exists(path):
            return ImageFont.truetype(path, size)
    return ImageFont.load_default()


def make(w, h, path, round_icon=False, transparent=False):
    img = Image.new("RGBA", (w, h), (0, 0, 0, 0) if transparent else BG + (255,))
    d = ImageDraw.Draw(img)
    if round_icon:
        d.ellipse([0, 0, w - 1, h - 1], fill=BG + (255,))
    size = int(min(w, h) * 0.62)
    f = font(size)
    bbox = d.textbbox((0, 0), "9", font=f)
    tw, th = bbox[2] - bbox[0], bbox[3] - bbox[1]
    d.text(((w - tw) / 2 - bbox[0], (h - th) / 2 - bbox[1]), "9", font=f, fill=FG + (255,))
    os.makedirs(os.path.dirname(path), exist_ok=True)
    img.save(path)
    print("wrote", os.path.relpath(path))


# Launcher icons: mdpi 48, hdpi 72, xhdpi 96, xxhdpi 144, xxxhdpi 192
# Foreground (adaptive, 108dp): mdpi 108 ... xxxhdpi 432
for density, icon, fg in [
    ("mdpi", 48, 108), ("hdpi", 72, 162), ("xhdpi", 96, 216),
    ("xxhdpi", 144, 324), ("xxxhdpi", 192, 432),
]:
    base = os.path.join(RES, f"mipmap-{density}")
    make(icon, icon, os.path.join(base, "ic_launcher.png"))
    make(icon, icon, os.path.join(base, "ic_launcher_round.png"), round_icon=True)
    make(fg, fg, os.path.join(base, "ic_launcher_foreground.png"), transparent=True)

# Splash screens
for density, (lw, lh) in [
    ("mdpi", (480, 320)), ("hdpi", (800, 480)), ("xhdpi", (1280, 720)),
    ("xxhdpi", (1600, 960)), ("xxxhdpi", (1920, 1280)),
]:
    make(lw, lh, os.path.join(RES, f"drawable-land-{density}", "splash.png"))
    make(lh, lw, os.path.join(RES, f"drawable-port-{density}", "splash.png"))
make(480, 800, os.path.join(RES, "drawable", "splash.png"))
print("done: 26 PNGs")

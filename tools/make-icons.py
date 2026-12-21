#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Generates every launcher icon ReteSpice ships: the legacy PNGs in src/android/res/drawable-*/ and
the adaptive icon's foreground and monochrome layers for API 26 and up.

The icon follows the rete family: a chili pepper (#9B1B30) rounded square with RETE across the top
and a remote-desktop monitor + stand + pointer cursor glyph below.

Transparency, layer by layer:
  - legacy PNG: opaque #9B1B30 plate, transparent outside the rounded corners, anti-aliased at 8x;
  - adaptive foreground: white lettering and glyph on a transparent layer;
  - monochrome (Android 13+ themed icons): opaque black lettering and glyph on a transparent layer,
    with a hollow monitor interior and clear gap between bezel, cursor, and stand so themed
    launchers never invert or merge shapes.

Usage: python3 tools/make-icons.py
"""

import os
import sys

from PIL import Image, ImageDraw, ImageFont

DENSITIES = {"ldpi": 36, "mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}

# An adaptive layer is 108dp; the middle 66dp survives every launcher mask.
ADAPTIVE_DENSITIES = {"mdpi": 108, "hdpi": 162, "xhdpi": 216, "xxhdpi": 324, "xxxhdpi": 432}
SAFE_ZONE = 66.0 / 108.0

PLATE = (155, 27, 48, 255)  # #9B1B30 chili pepper / Rubra red
LETTERING = (255, 255, 255, 255)
PLATE_RADIUS = 0.22

FONT_CANDIDATES = [
    "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf",
    "/usr/share/fonts/TTF/DejaVuSans.ttf",
    "/usr/share/fonts/dejavu/DejaVuSans.ttf",
]
BOLD_FONT_CANDIDATES = [
    "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",
    "/usr/share/fonts/TTF/DejaVuSans-Bold.ttf",
    "/usr/share/fonts/dejavu/DejaVuSans-Bold.ttf",
] + FONT_CANDIDATES

WORDMARK = "RETE"
TRACKING = 0.14

WORD_BOX = (0.13, 0.16, 0.87, 0.36)
PICTURE_BOX = (0.15, 0.43, 0.85, 0.86)

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RES = os.path.join(ROOT, "src", "android", "res")
README_DIR = os.path.join(ROOT, "docs", "screenshots")
README_SIZE = 192
THEMED_PLATE = (214, 227, 255, 255)
THEMED_INK = (27, 46, 94, 255)
SUPERSAMPLE = 8


def load_font(size, candidates):
    for path in candidates:
        if os.path.exists(path):
            return ImageFont.truetype(path, size)
    raise SystemExit("no usable TTF font found; install the DejaVu fonts")


def tracked_width(draw, text, font, tracking):
    return sum(draw.textlength(c, font=font) for c in text) + tracking * font.size * (len(text) - 1)


def fit_tracked(draw, text, box, candidates, tracking):
    width, height = box[2] - box[0], box[3] - box[1]
    probe = load_font(100, candidates)
    left, top, right, bottom = draw.textbbox((0, 0), text, font=probe)
    scale = min(width / tracked_width(draw, text, probe, tracking), height / (bottom - top))
    return load_font(max(1, int(100 * scale)), candidates)


def draw_tracked(draw, text, font, box, tracking, fill):
    left, top, right, bottom = draw.textbbox((0, 0), text, font=font)
    x = box[0] + (box[2] - box[0] - tracked_width(draw, text, font, tracking)) / 2
    y = box[1] + (box[3] - box[1] - (bottom - top)) / 2 - top
    for c in text:
        draw.text((x, y), c, font=font, fill=fill)
        x += draw.textlength(c, font=font) + tracking * font.size


def draw_spice_monitor(draw, box, fill, weight=1.0):
    """Hollow rounded monitor bezel + stand + crisp pointer cursor arrow inside."""
    x, y, x2, y2 = box
    w = x2 - x
    h = y2 - y
    cx = (x + x2) / 2
    stroke = max(1.0, h * 0.115 * weight)

    # Outer monitor bezel (hollow stroke only -> interior stays transparent!)
    mon_top = y
    mon_bottom = y + h * 0.72
    bezel_r = h * 0.10
    draw.rounded_rectangle(
        [x, mon_top, x2, mon_bottom],
        radius=bezel_r,
        outline=fill,
        width=int(round(stroke)),
    )

    # Stand neck and rounded foot underneath with clean spacing
    neck_half = w * 0.065 * weight
    neck_top = mon_bottom - stroke * 0.3
    foot_top = y2 - stroke * 1.05
    foot_half = w * 0.28
    draw.rectangle([cx - neck_half, neck_top, cx + neck_half, foot_top + stroke * 0.3], fill=fill)
    draw.rounded_rectangle(
        [cx - foot_half, foot_top, cx + foot_half, y2],
        radius=stroke * 0.52,
        fill=fill,
    )

    # Pointer arrow cursor centered inside hollow monitor interior with generous gap from bezel
    inner_l = x + stroke * 1.85
    inner_r = x2 - stroke * 1.85
    inner_t = mon_top + stroke * 1.65
    inner_b = mon_bottom - stroke * 1.65
    iw = inner_r - inner_l
    ih = inner_b - inner_t
    icx = (inner_l + inner_r) / 2
    icy = (inner_t + inner_b) / 2
    s = min(iw, ih) * 0.88
    ax = icx - s * 0.34
    ay = icy - s * 0.44
    pts = [
        (ax, ay),
        (ax + s * 0.74, ay + s * 0.42),
        (ax + s * 0.43, ay + s * 0.50),
        (ax + s * 0.59, ay + s * 0.82),
        (ax + s * 0.44, ay + s * 0.90),
        (ax + s * 0.28, ay + s * 0.58),
        (ax, ay + s * 0.76),
    ]
    draw.polygon(pts, fill=fill)


def draw_face(draw, origin, side, fill, bold=True):
    def place(f):
        return (origin[0] + side * f[0], origin[1] + side * f[1],
                origin[0] + side * f[2], origin[1] + side * f[3])

    word_box = place(WORD_BOX)
    font = fit_tracked(draw, WORDMARK, word_box, BOLD_FONT_CANDIDATES if bold else FONT_CANDIDATES, TRACKING)
    draw_tracked(draw, WORDMARK, font, word_box, TRACKING, fill)
    draw_spice_monitor(draw, place(PICTURE_BOX), fill, 1.0 if bold else 0.85)


def render(size):
    big = size * SUPERSAMPLE
    image = Image.new("RGBA", (big, big), (0, 0, 0, 0))
    draw = ImageDraw.Draw(image)
    draw.rounded_rectangle([0, 0, big - 1, big - 1], radius=big * PLATE_RADIUS, fill=PLATE)
    draw_face(draw, (0, 0), big, LETTERING, True)
    return image.resize((size, size), Image.LANCZOS)


def render_layer(size, fill, bold):
    big = size * SUPERSAMPLE
    side = big * SAFE_ZONE
    image = Image.new("RGBA", (big, big), (0, 0, 0, 0))
    draw_face(ImageDraw.Draw(image), ((big - side) / 2, (big - side) / 2), side, fill, bold)
    return image.resize((size, size), Image.LANCZOS)


def render_themed_preview(size):
    mono = render_layer(size, (0, 0, 0, 255), False)
    plate = Image.new("RGBA", (size * SUPERSAMPLE, size * SUPERSAMPLE), (0, 0, 0, 0))
    ImageDraw.Draw(plate).ellipse([0, 0, plate.size[0] - 1, plate.size[1] - 1], fill=THEMED_PLATE)
    plate = plate.resize((size, size), Image.LANCZOS)
    ink = Image.new("RGBA", (size, size), THEMED_INK)
    plate.paste(ink, (0, 0), mono.split()[3])
    return plate


def write(image, path):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    image = image.quantize(colors=64, method=Image.Quantize.FASTOCTREE, dither=Image.Dither.NONE)
    palette = image.getpalette("RGBA")
    for i in range(3, len(palette), 4):
        if palette[i] >= 248:
            palette[i] = 255
        elif palette[i] <= 7:
            palette[i] = 0
    image.putpalette(palette, "RGBA")
    image.save(path, "PNG", optimize=True)
    print("wrote", os.path.relpath(path, ROOT))


def main():
    for density, size in DENSITIES.items():
        write(render(size), os.path.join(RES, "drawable-" + density, "ic_launcher.png"))
    for density, size in ADAPTIVE_DENSITIES.items():
        d = os.path.join(RES, "drawable-" + density)
        write(render_layer(size, LETTERING, True), os.path.join(d, "ic_launcher_foreground.png"))
        write(render_layer(size, (0, 0, 0, 255), False), os.path.join(d, "ic_launcher_monochrome.png"))
    write(render(README_SIZE), os.path.join(README_DIR, "icon.png"))
    write(render_themed_preview(README_SIZE), os.path.join(README_DIR, "icon-monochrome.png"))
    return 0


if __name__ == "__main__":
    sys.exit(main())

#!/usr/bin/env python3
"""Regenerates the committed image fixtures for image-lambda. Run once; outputs are committed.

Why Pillow: it is an independent implementation of EXIF orientation (ImageOps.exif_transpose), so the expected
results in the manifest are computed by a different library than the Java code under test, not assumed by hand.

Usage (from repo root; Pillow is only needed here, never at runtime):
    python3 -m venv /tmp/fixvenv && /tmp/fixvenv/bin/pip install Pillow==11.3.0
    /tmp/fixvenv/bin/python scripts/fixtures/generate_image_fixtures.py

Writes:
  image-lambda/src/test/resources/fixtures/exif/orientation-{1..8}.jpg  real JPEGs with an EXIF Orientation tag
  image-lambda/src/test/resources/fixtures/exif/manifest.json            expected upright size + red-corner per file
  image-lambda/src/test/resources/fixtures/cmyk.jpg                      Adobe CMYK JPEG (rejected as UNSUPPORTED_COLOR_SPACE)
  image-lambda/src/main/resources/watermark/proof-watermark.png          pre-rendered watermark (no runtime fonts)
"""
import json
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont, ImageOps

ROOT = Path(__file__).resolve().parents[2]
TEST_RES = ROOT / "image-lambda/src/test/resources/fixtures"
MAIN_RES = ROOT / "image-lambda/src/main/resources/watermark"
FONT = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"

ORIENTATION_TAG = 0x0112
RED = (255, 0, 0)


def stored_raster() -> Image.Image:
    """120x80 white image with a 30x30 red block in the top-left corner of the STORED pixels."""
    img = Image.new("RGB", (120, 80), "white")
    ImageDraw.Draw(img).rectangle([0, 0, 29, 29], fill=RED)
    return img


def red_corner(img: Image.Image) -> str:
    """Which quadrant holds the red block after Pillow's own orientation handling."""
    w, h = img.size
    xs, ys = [], []
    px = img.load()
    for y in range(h):
        for x in range(w):
            r, g, b = px[x, y]
            if r > 200 and g < 80 and b < 80:
                xs.append(x)
                ys.append(y)
    cx, cy = sum(xs) / len(xs), sum(ys) / len(ys)
    return ("top" if cy < h / 2 else "bottom") + "-" + ("left" if cx < w / 2 else "right")


def write_exif_fixtures() -> None:
    out = TEST_RES / "exif"
    out.mkdir(parents=True, exist_ok=True)
    manifest = {}
    for orientation in range(1, 9):
        path = out / f"orientation-{orientation}.jpg"
        exif = Image.Exif()
        exif[ORIENTATION_TAG] = orientation
        stored_raster().save(path, "JPEG", quality=95, exif=exif.tobytes())

        with Image.open(path) as reread:
            assert reread.getexif().get(ORIENTATION_TAG) == orientation, path
            upright = ImageOps.exif_transpose(reread).convert("RGB")
        manifest[path.name] = {
            "orientation": orientation,
            "width": upright.size[0],
            "height": upright.size[1],
            "redCorner": red_corner(upright),
        }
    (out / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")


def write_cmyk_fixture() -> None:
    Image.new("CMYK", (64, 48), (0, 200, 200, 0)).save(TEST_RES / "cmyk.jpg", "JPEG", quality=90)


def write_watermark() -> None:
    """White text with a dark outline on a transparent background, readable on light and dark photos.
    Opacity is applied at runtime; this file is fully opaque where the text is."""
    MAIN_RES.mkdir(parents=True, exist_ok=True)
    font = ImageFont.truetype(FONT, 140)
    text = "PROOF · NOT FOR USE"
    stroke = 8
    probe = ImageDraw.Draw(Image.new("RGBA", (1, 1)))
    left, top, right, bottom = probe.textbbox((0, 0), text, font=font, stroke_width=stroke)
    pad = 24
    img = Image.new("RGBA", (right - left + 2 * pad, bottom - top + 2 * pad), (0, 0, 0, 0))
    ImageDraw.Draw(img).text((pad - left, pad - top), text, font=font, fill=(255, 255, 255, 255),
                             stroke_width=stroke, stroke_fill=(20, 20, 20, 255))
    img.save(MAIN_RES / "proof-watermark.png", optimize=True)


if __name__ == "__main__":
    write_exif_fixtures()
    write_cmyk_fixture()
    write_watermark()
    print("fixtures written")

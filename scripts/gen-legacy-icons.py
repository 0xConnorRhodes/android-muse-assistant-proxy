#!/usr/bin/env python3
"""Regenerate the legacy (API 24 and below) launcher icon bitmaps.

The adaptive icon (mipmap-anydpi-v26) covers API 26+; Android 7.x
launchers fall back to plain bitmaps. This script renders the adaptive
icon's real sources — the ic_launcher_foreground vector drawable over
the launcher_background theme color — into
mipmap-{mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi}/ic_launcher.png at the standard
launcher sizes (48/72/96/144/192 px). The full 108-unit adaptive
viewport maps onto the whole bitmap, so the legacy icon shows the same
composition a masked launcher shows; the glyph already sits inside the
adaptive safe zone (center 54,54, radius 31), so no launcher mask
clips it.

Keep the rendered PNGs in git; run this script only when the adaptive
icon sources change. Needs resvg on PATH (nix-shell -p resvg):

    nix-shell -p resvg --run 'python3 scripts/gen-legacy-icons.py'

Only the vector features the foreground actually uses are supported
(viewport, translate/scale groups, filled paths); anything else fails
loudly instead of rendering a wrong icon.
"""

import os
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path

RES = Path(__file__).resolve().parents[1] / "app" / "src" / "main" / "res"
FOREGROUND = RES / "drawable" / "ic_launcher_foreground.xml"
THEMES = RES / "values" / "themes.xml"
BACKGROUND_COLOR_NAME = "launcher_background"
SIZES = {
    "mipmap-mdpi": 48,
    "mipmap-hdpi": 72,
    "mipmap-xhdpi": 96,
    "mipmap-xxhdpi": 144,
    "mipmap-xxxhdpi": 192,
}
ANDROID_NS = "http://schemas.android.com/apk/res/android"


def prop(element, name):
    return element.get("{%s}%s" % (ANDROID_NS, name))


def parse_color(value, where):
    """Android #RGB/#ARGB/#RRGGBB/#AARRGGBB to SVG #RRGGBB(alpha)."""
    hexpart = value[1:] if value.startswith("#") else value
    if len(hexpart) == 3:
        hexpart = "".join(c * 2 for c in hexpart)
    if len(hexpart) == 4:
        hexpart = "".join(c * 2 for c in hexpart)
    if len(hexpart) == 6:
        return "#" + hexpart, 1.0
    if len(hexpart) == 8:
        return "#" + hexpart[2:], int(hexpart[:2], 16) / 255.0
    sys.exit(f"error: unparsable color {value!r} in {where}")


def background_color():
    root = ET.parse(THEMES).getroot()
    for color in root.iter("color"):
        if color.get("name") == BACKGROUND_COLOR_NAME:
            return parse_color(color.text.strip(), THEMES)
    sys.exit(f"error: no <color name={BACKGROUND_COLOR_NAME!r}> in {THEMES}")


def render_foreground_svg():
    """The foreground vector drawable as an SVG fragment plus its viewport."""
    root = ET.parse(FOREGROUND).getroot()
    if root.tag != "vector":
        sys.exit(f"error: {FOREGROUND} root is {root.tag}, expected vector")
    vw = float(prop(root, "viewportWidth"))
    vh = float(prop(root, "viewportHeight"))
    # width/height are the drawable's nominal dp size; the viewport
    # defines the coordinates, so they carry nothing to render.
    if prop(root, "alpha"):
        sys.exit(f"error: unsupported vector alpha in {FOREGROUND}")

    parts = []
    for child in root:
        tag = child.tag.split("}")[-1]
        if tag == "path":
            for attr in ("fillAlpha", "fillType", "strokeColor", "strokeWidth",
                         "trimPathStart", "trimPathEnd", "trimPathOffset",
                         "pathAlpha"):
                if prop(child, attr):
                    sys.exit(f"error: unsupported path {attr} in {FOREGROUND}")
            fill, alpha = parse_color(prop(child, "fillColor"), FOREGROUND)
            opacity = f' fill-opacity="{alpha:.3f}"' if alpha < 1.0 else ""
            parts.append(
                f'<path d="{prop(child, "pathData")}" fill="{fill}"{opacity}/>'
            )
        elif tag == "group":
            if prop(child, "rotation") or prop(child, "pivotX") or prop(child, "pivotY"):
                sys.exit(f"error: unsupported group rotation/pivot in {FOREGROUND}")
            if prop(child, "scaleX") is None and prop(child, "scaleY") is None \
                    and prop(child, "translateX") is None and prop(child, "translateY") is None:
                sys.exit(f"error: empty group transform in {FOREGROUND}")
            sx = float(prop(child, "scaleX") or 1.0)
            sy = float(prop(child, "scaleY") or 1.0)
            tx = float(prop(child, "translateX") or 0.0)
            ty = float(prop(child, "translateY") or 0.0)
            inner = []
            for sub in child:
                if sub.tag.split("}")[-1] != "path":
                    sys.exit(f"error: unsupported group child {sub.tag} in {FOREGROUND}")
                fill, alpha = parse_color(prop(sub, "fillColor"), FOREGROUND)
                opacity = f' fill-opacity="{alpha:.3f}"' if alpha < 1.0 else ""
                inner.append(
                    f'<path d="{prop(sub, "pathData")}" fill="{fill}"{opacity}/>'
                )
            parts.append(
                f'<g transform="translate({g(tx)},{g(ty)}) scale({g(sx)},{g(sy)})">'
                + "".join(inner)
                + "</g>"
            )
        else:
            sys.exit(f"error: unsupported vector child {tag} in {FOREGROUND}")
    return vw, vh, "".join(parts)


def g(number):
    """Trim trailing zeros: 2.0 -> 2, 0.5 -> 0.5 (stable SVG output)."""
    text = ("%.6f" % number).rstrip("0").rstrip(".")
    return text if text else "0"


def main():
    resvg = shutil.which("resvg")
    if not resvg:
        sys.exit("error: resvg not on PATH (nix-shell -p resvg)")

    bg, bg_alpha = background_color()
    vw, vh, glyph = render_foreground_svg()
    bg_opacity = f' fill-opacity="{bg_alpha:.3f}"' if bg_alpha < 1.0 else ""
    svg = (
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {g(vw)} {g(vh)}" '
        f'width="{g(vw)}" height="{g(vh)}">'
        f'<rect width="{g(vw)}" height="{g(vh)}" fill="{bg}"{bg_opacity}/>'
        f"{glyph}</svg>"
    )

    with tempfile.TemporaryDirectory() as td:
        svg_path = Path(td) / "ic_launcher.svg"
        svg_path.write_text(svg)
        for folder, px in sorted(SIZES.items()):
            out_dir = RES / folder
            out_dir.mkdir(parents=True, exist_ok=True)
            out = out_dir / "ic_launcher.png"
            subprocess.run(
                [resvg, "--width", str(px), "--height", str(px),
                 str(svg_path), str(out)],
                check=True,
            )
            print(f"rendered {out.relative_to(RES.parent)} {px}x{px}")


if __name__ == "__main__":
    main()

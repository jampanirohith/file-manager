#!/usr/bin/env python3
"""
Draws the pictures File Explorer shows for the drives of the user's devices (phone, tablet, laptop, desktop, and the Common Storage folder) and writes them as .ico files
into src/PersonalServer.Windows/Shell/DriveIcons. The shapes are the ones the app itself draws (src/PersonalServer.App/Views/IconData.cs), so a phone looks like a phone everywhere.

Needs Python 3 with the `playwright` package and its Chromium (only to draw the shapes; nothing here is needed to build or run Personal Server):
    python tools/make-drive-icons/make_drive_icons.py
"""
import base64, os, re, struct, sys
from playwright.sync_api import sync_playwright

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
ICON_DATA = os.path.join(ROOT, "src", "PersonalServer.App", "Views", "IconData.cs")
OUT = os.path.join(ROOT, "src", "PersonalServer.Windows", "Shell", "DriveIcons")
SIZES = [16, 20, 24, 32, 40, 48, 64, 128, 256]
# A small badge in the lower right corner says where the files are, the way Google Drive for desktop does:
#   a green circle with a white check = the files are on this PC (Common Storage);
#   a white circle with a blue cloud   = the files stay on the device and are fetched when opened (a device's drive).
BADGES = {"common": "check", "phone": "cloud", "tablet": "cloud", "laptop": "cloud", "desktop": "cloud"}
KINDS = {                       # kind -> (glyph name in IconData, circle colour)
    "phone":   ("phone",         "#1A73E8"),
    "tablet":  ("tablet",        "#188038"),
    "laptop":  ("laptop",        "#E8710A"),
    "desktop": ("desktop",       "#9334E6"),
    "common":  ("folder_shared", "#00897B"),
}

def glyph_paths():
    text = open(ICON_DATA, encoding="utf-8").read()
    return {m.group(1): m.group(2) for m in re.finditer(r'\["([a-z_]+)"\]\s*=\s*"([^"]+)"', text)}

BADGE_FILL = {"check": "#34A853", "cloud": "#FFFFFF"}
BADGE_GLYPH = {"check": "#FFFFFF", "cloud": "#1A73E8"}

def badge_svg(kind, size, paths):
    b = BADGES.get(kind)
    if b is None or size < 24:                      # too small to read: the main picture alone is clearer
        return ""
    r = 52                                          # radius of the badge in the 256 grid (its white ring is 7 more, and stays inside the picture)
    cx, cy = 256 - r - 8, 256 - r - 8
    ring = f'<circle cx="{cx}" cy="{cy}" r="{r + 7}" fill="#FFFFFF"/>' if b == "check" else f'<circle cx="{cx}" cy="{cy}" r="{r + 7}" fill="#DADCE0"/>'
    disc = f'<circle cx="{cx}" cy="{cy}" r="{r}" fill="{BADGE_FILL[b]}"/>'
    return ring + disc + f'<path data-badge="1" data-cx="{cx}" data-cy="{cy}" data-box="{r * 1.35}" d="{paths[b]}" fill="{BADGE_GLYPH[b]}" fill-rule="evenodd"/>'

def page_html(paths):
    cells = []
    for kind, (glyph, colour) in KINDS.items():
        for size in SIZES:
            ratio = 0.70 if size <= 24 else 0.60          # small pictures need a bigger shape to be read
            cells.append(
                f'<svg id="{kind}-{size}" width="{size}" height="{size}" viewBox="0 0 256 256" style="display:block;margin:8px">'
                f'<circle cx="128" cy="128" r="125" fill="{colour}"/>'
                f'<path id="g-{kind}-{size}" data-ratio="{ratio}" d="{paths[glyph]}" fill="#fff" fill-rule="evenodd"/>{badge_svg(kind, size, paths)}</svg>')
    script = """
    for (const p of document.querySelectorAll('path[data-badge]')) {
      const b = p.getBBox(), box = parseFloat(p.dataset.box), s = box / Math.max(b.width, b.height);
      const cx = b.x + b.width / 2, cy = b.y + b.height / 2;
      p.setAttribute('transform', `translate(${parseFloat(p.dataset.cx) - cx * s} ${parseFloat(p.dataset.cy) - cy * s}) scale(${s})`);
    }
    for (const p of document.querySelectorAll('path[data-ratio]')) {
      const b = p.getBBox(), r = parseFloat(p.dataset.ratio) * 256, s = r / Math.max(b.width, b.height);
      const cx = b.x + b.width / 2, cy = b.y + b.height / 2;
      p.setAttribute('transform', `translate(${128 - cx * s} ${128 - cy * s}) scale(${s})`);
    }"""
    return f"<html><body style='margin:0;background:transparent'>{''.join(cells)}<script>{script}</script></body></html>"

def make_ico(pngs):
    """pngs: list of (size, bytes). PNG-compressed entries, which Windows Vista and later read at every size."""
    head = struct.pack("<HHH", 0, 1, len(pngs)); entries = b""; data = b""
    offset = 6 + 16 * len(pngs)
    for size, png in pngs:
        entries += struct.pack("<BBBBHHII", 0 if size >= 256 else size, 0 if size >= 256 else size, 0, 0, 1, 32, len(png), offset + len(data))
        data += png
    return head + entries + data

def main():
    paths = glyph_paths()
    os.makedirs(OUT, exist_ok=True)
    with sync_playwright() as p:
        browser = p.chromium.launch(); page = browser.new_page(device_scale_factor=1)
        page.set_content(page_html(paths))
        for kind in KINDS:
            pngs = []
            for size in SIZES:
                png = page.locator(f"#{kind}-{size}").screenshot(omit_background=True)
                pngs.append((size, png))
            with open(os.path.join(OUT, f"drive-{kind}.ico"), "wb") as f: f.write(make_ico(pngs))
            print("wrote", f"drive-{kind}.ico", sum(len(b) for _, b in pngs), "bytes of pictures")
            if os.environ.get("PS_ICON_PREVIEW"):
                for size, png in pngs: open(os.path.join(os.environ["PS_ICON_PREVIEW"], f"{kind}-{size}.png"), "wb").write(png)
        browser.close()

if __name__ == "__main__":
    sys.exit(main())

"""Android 12+ splash assets: the icon tile and the Woodbeat logo on transparent backgrounds.

splash_icon.png  - 288 dp canvas (icon without background); the tile fits inside Android's 192 dp circle,
                   so its rounded-square shape is shown whole instead of being cut to a circle.
splash_brand.png - 200 x 80 dp branding image (bottom centre): the logo with its dark wood keyed out.
Both are drawn at 4x (1 dp = 4 px).
"""
import math
from pathlib import Path

from PIL import Image

ROOT = Path(__file__).resolve().parent.parent
IMG = ROOT / "images"
OUT = ROOT / "src" / "main" / "res" / "drawable-nodpi"
S = 4  # px per dp

# Icon: scale the tile so its farthest opaque pixel touches the 192 dp circle.
fg = Image.open(IMG / "WoodBeat_Adaptive_Foreground_Corrected_432x432.png").convert("RGBA")
alpha = fg.getchannel("A").load()
c = fg.width / 2
rmax = max(math.hypot(x - c, y - c) for y in range(fg.height) for x in range(fg.width) if alpha[x, y] > 8)
canvas = 288 * S
scale = (192 * S) / (2 * rmax)
tile = fg.resize((round(fg.width * scale),) * 2, Image.LANCZOS)
icon = Image.new("RGBA", (canvas, canvas), (0, 0, 0, 0))
icon.alpha_composite(tile, ((canvas - tile.width) // 2, (canvas - tile.height) // 2))
icon.save(OUT / "splash_icon.png", optimize=True)

# Branding: lettering + ornaments only; the dark wood behind them fades out by brightness.
logo = Image.open(IMG / "WoodBeat_Logo_1024x256.png").convert("RGBA").crop((0, 32, 1024, 200))
px = logo.load()
for y in range(logo.height):
    for x in range(logo.width):
        r, g, b, a = px[x, y]
        lum = 0.299 * r + 0.587 * g + 0.114 * b
        k = min(1.0, max(0.0, (lum - 40) / 50))
        px[x, y] = (r, g, b, round(a * k))
bw, bh = 200 * S, 80 * S
logo = logo.resize((bw, round(logo.height * bw / logo.width)), Image.LANCZOS)
brand = Image.new("RGBA", (bw, bh), (0, 0, 0, 0))
brand.alpha_composite(logo, (0, (bh - logo.height) // 2))
brand.save(OUT / "splash_brand.png", optimize=True)
print("splash_icon", icon.size, "tile", tile.size, "| splash_brand", brand.size)

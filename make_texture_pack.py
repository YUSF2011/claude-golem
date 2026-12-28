"""Makes a black copper golem resource pack from YOUR copy of the game.
Usage: python make_texture_pack.py path/to/26.3.jar [logo.png]   (needs: pip install pillow)
"""
import io, json, sys, zipfile
from PIL import Image

jar = zipfile.ZipFile(sys.argv[1])
name = next(n for n in jar.namelist()
            if n.startswith("assets/minecraft/textures/entity/") and n.endswith(".png")
            and "copper_golem" in n and "oxidized" in n and "eyes" not in n)
img = Image.open(io.BytesIO(jar.read(name))).convert("RGBA")
px = img.load()
for x in range(img.width):
    for y in range(img.height):
        r, g, b, a = px[x, y]
        v = (r + g + b) // 3 // 5 + 8
        px[x, y] = (v, v, v, a)
if len(sys.argv) > 2:  # your logo image goes on the chest
    logo = Image.open(sys.argv[2]).convert("RGBA").resize((6, 6), Image.LANCZOS)
    img.alpha_composite(logo, (7, 21))
buf = io.BytesIO()
img.save(buf, "PNG")
with zipfile.ZipFile("black-golem-pack.zip", "w") as z:
    z.writestr("pack.mcmeta", json.dumps({"pack": {"description": "Black golem", "min_format": 75, "max_format": 999}}))
    z.writestr(name, buf.getvalue())
print("Made black-golem-pack.zip")

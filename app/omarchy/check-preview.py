"""Check the headless session layout with tolerances for font rasterization."""
import sys
from PIL import Image


def luminance(pixel):
    def linear(channel):
        value = channel / 255
        return value / 12.92 if value <= 0.04045 else ((value + 0.055) / 1.055) ** 2.4

    return sum(linear(c) * weight for c, weight in zip(pixel, (0.2126, 0.7152, 0.0722)))


image = Image.open(sys.argv[1]).convert("RGB")
height = int(sys.argv[2]) if len(sys.argv) > 2 else 440
assert image.size == (1040, height * 2), image.size
background = luminance(image.getpixel((0, 0)))


def check(name, bounds, minimum, ratio=3):
    region = image.crop(tuple(2 * value for value in bounds))
    count = 0
    for pixels, color in region.getcolors(region.width * region.height):
        ink = luminance(color)
        if (max(ink, background) + 0.05) / (min(ink, background) + 0.05) >= ratio:
            count += pixels
    if count < minimum:
        raise ValueError(f"{name} missing, clipped or too faint ({count} pixels)")


# Use the same top-relative regions for both compact and tall windows.
# Regions in logical pixels. Check both sides independently so a collapsed
# trailing control or a missing device list fails even with a visible header.
check("heading", (76, 12, 245, 95), 100)
check("pair action", (320, 12, 510, 95), 100)
check("sharing labels", (46, 96, 300, 170), 200, 4.5)
check("sharing switch", (425, 96, 510, 170), 180)
check("nearby switch", (425, 170, 510, 236), 180)
check("paired devices", (46, 300, 270, 435), 250)
check("device actions", (404, 300, 510, 435), 100)

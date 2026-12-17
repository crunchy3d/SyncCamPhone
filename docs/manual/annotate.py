"""Screenshots for the user manual: numbered markers (and crops) -> docs/manual/img/*.jpg.

Usage: python docs/manual/annotate.py
Authors: Damir Vrancic and Claude
"""
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

HERE = Path(__file__).resolve().parent
SHOTS, OUT = HERE / 'shots', HERE / 'img'
OUT.mkdir(exist_ok=True)
FONT = ImageFont.truetype('C:/Windows/Fonts/calibrib.ttf', 44)
BLUE = (31, 90, 150)


def mark(im, pts):
    d = ImageDraw.Draw(im)
    for n, (x, y) in enumerate(pts, start=1):
        r = 34
        d.ellipse((x - r, y - r, x + r, y + r), fill=BLUE, outline=(255, 255, 255), width=5)
        d.text((x, y + 1), str(n), font=FONT, fill=(255, 255, 255), anchor='mm')
    return im


def save(name, im, crop=None, width=1600):
    im = im.convert('RGB')
    if crop:
        im = im.crop(crop)
    if im.width > width:
        im = im.resize((width, round(im.height * width / im.width)), Image.LANCZOS)
    im.save(OUT / (name + '.jpg'), quality=88)


def shot(n):
    return Image.open(SHOTS / (n + '.png')).convert('RGB')


# V0.211: grey Pixel 10 Pro (2410 x 1080), settings panel from x = 1100
P = 1100
save('master_photo', mark(shot('master_photo'), [
    (175, 75), (205, 460), (440, 765), (770, 765), (960, 765), (1200, 765), (1500, 765), (150, 985),
    (710, 985), (1100, 300), (1950, 160), (1930, 440), (2080, 980), (1620, 470)]))
save('camera_photo', mark(shot('camera_photo'), [(175, 75), (150, 845), (1490, 985), (1950, 140), (2080, 980)]))
save('master_video', mark(shot('master_video'), [(1950, 160), (590, 765), (1930, 440)]))
save('master_slider', shot('master_slider'), crop=(170, 480, 2200, 1060))
save('ae_panel', shot('master_ae_panel'), crop=(900, 700, 1880, 1055))
save('master_astro', mark(shot('master_astro'), [(440, 765), (1020, 765), (1990, 615)]))
for n, y0, y1 in [('set_photo', 0, 1080), ('set_photo_jpeg', 0, 1080), ('set_photo_hdr', 0, 860),
                  ('set_photo_astro', 0, 720), ('set_photo2', 340, 1080), ('set_video_top', 0, 1080),
                  ('set_video', 0, 1080), ('set_look', 0, 830), ('set_system', 0, 1080), ('set_system2', 0, 1080),
                  ('set_system_long', 0, 800), ('set_system_sync', 0, 1080), ('set_system_level', 0, 1080),
                  ('set_system3', 0, 1080), ('set_system_led', 0, 400), ('set_reset', 90, 960)]:
    save(n, shot(n), crop=(P, y0, 2410, y1), width=1100)
save('start_screen', shot('start_screen'), crop=(170, 200, 2290, 1080), width=1400)
save('position_dialog', shot('position_dialog'), crop=(170, 300, 2290, 840), width=1400)
save('probe_screen', shot('probe_screen'), crop=(0, 300, 1080, 1850), width=700)
print('ok')

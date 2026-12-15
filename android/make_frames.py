"""Buat 3 frame animasi Airis-chan untuk notifikasi (bob + kedip + not melayang)."""
from PIL import Image, ImageDraw, ImageFont

S = 1024
BLONDE = (255, 201, 77, 255); BLONDE_D = (240, 168, 50, 255); SKIN = (255, 231, 214, 255)
PINK = (255, 95, 162, 255); PINK_L = (255, 126, 182, 255)
BLUE = (90, 169, 255, 255); BLUE_D = (59, 111, 212, 255)


def gradient_bg():
    small = Image.new('RGB', (256, 256))
    px = small.load()
    for y in range(256):
        for x in range(256):
            t = (x + y) / 510
            px[x, y] = (int(255 + (160 - 255) * t), int(214 + (216 - 214) * t),
                        int(232 + (255 - 232) * t))
    return small.resize((S, S)).convert('RGBA')


def mascot(blink=False, mouth_open=False):
    img = Image.new('RGBA', (S, S), (0, 0, 0, 0))
    d = ImageDraw.Draw(img, 'RGBA')
    d.ellipse([120, 300, 330, 880], fill=BLONDE)
    d.ellipse([694, 300, 904, 880], fill=BLONDE)
    d.ellipse([160, 360, 250, 820], fill=BLONDE_D)
    d.ellipse([774, 360, 864, 820], fill=BLONDE_D)
    d.polygon([(340, 1024), (380, 800), (644, 800), (684, 1024)], fill=BLUE_D)
    d.polygon([(400, 810), (512, 900), (624, 810), (580, 780), (512, 835), (444, 780)],
              fill=(255, 255, 255, 255))
    d.polygon([(512, 885), (440, 845), (440, 925)], fill=PINK)
    d.polygon([(512, 885), (584, 845), (584, 925)], fill=PINK)
    d.ellipse([492, 865, 532, 905], fill=PINK_L)
    d.ellipse([282, 240, 742, 720], fill=SKIN)
    d.pieslice([262, 150, 762, 560], 180, 360, fill=BLONDE)
    d.rectangle([262, 300, 762, 360], fill=BLONDE)
    for cx in range(330, 720, 78):
        d.ellipse([cx - 52, 300, cx + 52, 445], fill=BLONDE)
    d.ellipse([262, 330, 345, 720], fill=BLONDE)
    d.ellipse([679, 330, 762, 720], fill=BLONDE)
    for cx, flip in [(268, 1), (756, -1)]:
        d.polygon([(cx, 250), (cx - 95 * flip, 195), (cx - 95 * flip, 305)], fill=BLUE)
        d.polygon([(cx, 250), (cx + 80 * flip, 200), (cx + 80 * flip, 300)], fill=BLUE)
        d.ellipse([cx - 28, 222, cx + 28, 278], fill=(59, 130, 246, 255))
    d.arc([240, 170, 784, 640], 180, 360, fill=PINK_L, width=42)
    d.rounded_rectangle([205, 430, 305, 625], radius=48, fill=PINK_L,
                        outline=(255, 255, 255, 255), width=12)
    d.rounded_rectangle([719, 430, 819, 625], radius=48, fill=PINK_L,
                        outline=(255, 255, 255, 255), width=12)
    try:
        font = ImageFont.truetype('/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf', 76)
        d.text((255, 528), '♪', font=font, fill=(255, 255, 255, 255), anchor='mm')
        d.text((769, 528), '♪', font=font, fill=(255, 255, 255, 255), anchor='mm')
    except Exception:
        pass
    for cx in (425, 599):
        if blink:
            d.arc([cx - 46, 490, cx + 46, 580], 15, 165, fill=(91, 58, 41, 255), width=16)
        else:
            d.ellipse([cx - 42, 480, cx + 42, 610], fill=(37, 99, 235, 255))
            d.ellipse([cx - 42, 480, cx + 42, 560], fill=(124, 196, 255, 255))
            d.ellipse([cx - 20, 520, cx + 20, 600], fill=(30, 58, 138, 255))
            d.ellipse([cx - 24, 492, cx + 2, 518], fill=(255, 255, 255, 255))
            d.ellipse([cx + 8, 565, cx + 24, 581], fill=(255, 255, 255, 230))
            d.arc([cx - 52, 455, cx + 52, 545], 180, 330, fill=(91, 58, 41, 255), width=15)
    d.ellipse([330, 600, 430, 648], fill=(255, 158, 196, 190))
    d.ellipse([594, 600, 694, 648], fill=(255, 158, 196, 190))
    if mouth_open:
        d.ellipse([478, 602, 546, 662], fill=(224, 82, 122, 255))
    else:
        d.pieslice([472, 600, 552, 665], 0, 180, fill=(224, 82, 122, 255))
    return img


def frame(dy, blink, mouth_open, notes):
    img = gradient_bg()
    d = ImageDraw.Draw(img, 'RGBA')
    try:
        for x, y, ch, size, color in notes:
            f = ImageFont.truetype('/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf', size)
            d.text((x, y), ch, font=f, fill=color, anchor='mm')
    except Exception:
        pass
    img.alpha_composite(mascot(blink, mouth_open), (0, dy))
    return img.resize((256, 256), Image.LANCZOS)


base = '/home/hatch/workspace/musik-minimalis/android/res/drawable-nodpi/'
frame(0, False, False, [(140, 150, '♪', 80, PINK), (884, 160, '♫', 92, BLUE)]).save(base + 'airis_frame1.png')
frame(-26, False, True, [(150, 105, '♫', 88, PINK), (874, 110, '♪', 96, BLUE),
                         (512, 70, '♪', 64, PINK_L)]).save(base + 'airis_frame2.png')
frame(0, True, False, [(140, 185, '♫', 76, BLUE), (884, 195, '♪', 88, PINK)]).save(base + 'airis_frame3.png')
print('frames saved')

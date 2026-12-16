#!/usr/bin/env python
"""生成 App 图标：DSH 原版鲸鱼 + 右下角安卓小人角标。"""
import os
from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
SRC_LOGO = os.path.join(HERE, 'dsh-logo.png')
OUT = os.path.join(HERE, '..', 'app', 'src', 'main', 'res')
SIZES = {
    'mipmap-mdpi': 48,
    'mipmap-hdpi': 72,
    'mipmap-xhdpi': 96,
    'mipmap-xxhdpi': 144,
    'mipmap-xxxhdpi': 192,
}

BG_TOP = (255, 255, 255)
BG_BOTTOM = (233, 240, 248)
ROBOT = (61, 220, 132)
ROBOT_DARK = (30, 140, 80)


def rounded_mask(size, radius_ratio=0.22):
    mask = Image.new('L', (size * 4, size * 4), 0)
    d = ImageDraw.Draw(mask)
    d.rounded_rectangle([0, 0, size * 4 - 1, size * 4 - 1],
                        radius=int(size * 4 * radius_ratio), fill=255)
    return mask.resize((size, size), Image.LANCZOS)


def draw_robot(size):
    """安卓小人：中等身材（比标准略窄，但不像瘦长版那么细）。"""
    s = size
    layer = Image.new('RGBA', (s, s), (0, 0, 0, 0))
    d = ImageDraw.Draw(layer)

    # 头（半圆）
    d.pieslice([s * 0.29, s * 0.27, s * 0.71, s * 0.66], 180, 360, fill=ROBOT)
    # 身体
    d.rounded_rectangle([s * 0.29, s * 0.47, s * 0.71, s * 0.88],
                        radius=int(s * 0.08), fill=ROBOT)
    # 天线
    w = max(1, int(s * 0.040))
    d.line([(s * 0.38, s * 0.28), (s * 0.32, s * 0.15)], fill=ROBOT_DARK, width=w)
    d.line([(s * 0.62, s * 0.28), (s * 0.68, s * 0.15)], fill=ROBOT_DARK, width=w)
    # 眼睛
    eye = max(1, int(s * 0.046))
    for cx in (s * 0.415, s * 0.585):
        d.ellipse([cx - eye, s * 0.36, cx + eye, s * 0.36 + eye * 2], fill=(255, 255, 255))
    # 胳膊
    d.rounded_rectangle([s * 0.20, s * 0.49, s * 0.30, s * 0.81], radius=int(s * 0.036), fill=ROBOT)
    d.rounded_rectangle([s * 0.70, s * 0.49, s * 0.80, s * 0.81], radius=int(s * 0.036), fill=ROBOT)
    # 腿
    d.rounded_rectangle([s * 0.36, s * 0.86, s * 0.47, s * 0.99], radius=int(s * 0.030), fill=ROBOT)
    d.rounded_rectangle([s * 0.53, s * 0.86, s * 0.64, s * 0.99], radius=int(s * 0.030), fill=ROBOT)
    return layer


def make_icon(size, with_badge=True):
    # 背景渐变
    img = Image.new('RGB', (size, size), BG_TOP)
    d = ImageDraw.Draw(img)
    for y in range(size):
        t = y / max(size - 1, 1)
        d.line([(0, y), (size, y)], fill=(
            int(BG_TOP[0] + (BG_BOTTOM[0] - BG_TOP[0]) * t),
            int(BG_TOP[1] + (BG_BOTTOM[1] - BG_TOP[1]) * t),
            int(BG_TOP[2] + (BG_BOTTOM[2] - BG_TOP[2]) * t),
        ))

    # 鲸鱼：原图是白底，用亮度当 alpha（深色不透明、浅色透明），边缘过渡自然
    logo = Image.open(SRC_LOGO).convert('RGBA')
    px = logo.load()
    w, h = logo.size
    for yy in range(h):
        for xx in range(w):
            r, g, b, _ = px[xx, yy]
            lum = 0.299 * r + 0.587 * g + 0.114 * b
            # 亮度 140 以下全不透明，235 以上全透明，中间线性过渡
            a = int(max(0.0, min(255.0, (235.0 - lum) * 255.0 / 95.0)))
            px[xx, yy] = (r, g, b, a)

    # 按不透明区域裁掉多余空白，鲸鱼就不会偏
    bbox = logo.getbbox()
    if bbox:
        logo = logo.crop(bbox)

    # 鲸鱼：偏左下（右下角留给安卓小人）
    box = int(size * (0.80 if with_badge else 0.90))
    ratio = box / max(logo.width, logo.height)
    logo = logo.resize((max(1, int(logo.width * ratio)), max(1, int(logo.height * ratio))),
                       Image.LANCZOS)
    # 用实际不透明区域来居中，否则 PNG 自带留白会让鲸鱼偏
    bb = logo.getbbox() or (0, 0, logo.width, logo.height)
    cw, ch = bb[2] - bb[0], bb[3] - bb[1]
    off_x = (size - cw) // 2 - bb[0] - int(size * 0.055)
    off_y = (size - ch) // 2 - bb[1] + int(size * 0.06)
    img.paste(logo, (off_x, off_y), logo)

    if with_badge:
        # 安卓小人：瘦一点，再往鲸鱼右下角贴（左上收）
        badge = int(size * 0.36)
        b = draw_robot(badge)
        px = off_x + logo.width - int(badge * 0.95)
        py = off_y + logo.height - int(badge * 0.90)
        px = max(0, min(px, size - badge))
        py = max(0, min(py, size - badge))
        img.paste(b, (px, py), b)

    img = img.convert('RGBA')
    img.putalpha(rounded_mask(size))
    return img


def main():
    for folder, size in SIZES.items():
        path = os.path.join(OUT, folder)
        os.makedirs(path, exist_ok=True)
        make_icon(size).save(os.path.join(path, 'ic_launcher.png'))
        print(f'  {folder}/ic_launcher.png  {size}x{size}')


if __name__ == '__main__':
    main()

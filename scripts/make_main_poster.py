#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""生成「啵啵贝控制台」主海报（1080×1440）。"""
from pathlib import Path
import sys

from PIL import Image, ImageDraw, ImageFilter

sys.path.insert(0, str(Path(__file__).resolve().parent))
from make_feature_posters import (  # noqa: E402
    ROOT, OUT, DOCS, font, background, pill, rounded_mask, footer,
    TEXT, MUTED, FAINT, ACCENT, PURPLE, MINT, AMBER,
    CARD_BG, CARD_LINE, DIM_LINE, PILL_DARK,
)


def tilted_card(img, src, crop, size, center, angle, border, radius=28):
    """裁切截图 → 圆角卡片 → 轻微旋转 → 阴影后贴到海报。"""
    shot = Image.open(src).convert("RGB").crop(crop).resize(size, Image.LANCZOS).convert("RGBA")
    shot.putalpha(rounded_mask(size, radius))
    pad = 60
    card = Image.new("RGBA", (size[0] + pad * 2, size[1] + pad * 2), (0, 0, 0, 0))
    card.alpha_composite(shot, (pad, pad))
    cd = ImageDraw.Draw(card)
    cd.rounded_rectangle((pad, pad, pad + size[0] - 1, pad + size[1] - 1), radius=radius, outline=border, width=4)
    rotated = card.rotate(angle, resample=Image.BICUBIC, expand=True)
    alpha = rotated.split()[3]
    shadow = Image.new("RGBA", rotated.size, (0, 0, 0, 0))
    shadow.putalpha(alpha.point(lambda a: int(a * 0.58)))
    shadow = shadow.filter(ImageFilter.GaussianBlur(18))
    x = center[0] - rotated.width // 2
    y = center[1] - rotated.height // 2
    img.alpha_composite(shadow, (x, y + 24))
    img.alpha_composite(rotated, (x, y))


def main():
    img = background(0)
    draw = ImageDraw.Draw(img, "RGBA")

    # 淡水印
    wm = Image.new("RGBA", img.size, (0, 0, 0, 0))
    wd = ImageDraw.Draw(wm)
    wd.text((1032, 360), "LOCAL", font=font(190, bold=True, latin=True), fill=(255, 255, 255, 7), anchor="ra")
    img.alpha_composite(wm)
    draw = ImageDraw.Draw(img, "RGBA")

    brand = ROOT / "android/app/src/main/res/drawable-xxxhdpi/ic_brand_logo.png"

    # 顶部品牌行
    lg = Image.open(brand).convert("RGBA").resize((80, 80), Image.LANCZOS)
    img.alpha_composite(lg, (62, 46))
    draw = ImageDraw.Draw(img, "RGBA")
    draw.text((160, 58), "啵啵贝控制台", font=font(42, bold=True), fill=TEXT)
    draw.text((162, 112), "BOBOBEI CONSOLE  ·  v1.1.3", font=font(17, latin=True), fill=MUTED)
    pill(draw, (760, 60), "MAIN POSTER  ·  ANDROID 10+", ACCENT, bg=PILL_DARK, outline=ACCENT, f=font(16, bold=True, latin=True), pad_x=18, pad_y=11)
    draw.line((64, 158, 1016, 158), fill=DIM_LINE, width=1)
    for i, c in enumerate((ACCENT, PURPLE, MINT)):
        draw.ellipse((970 + i * 18, 152, 978 + i * 18, 160), fill=c)

    # 主标题
    draw.rounded_rectangle((68, 190, 76, 218), radius=4, fill=ACCENT)
    draw.text((94, 189), "LOCAL FIRST   /   本地优先的互动控制台", font=font(23, bold=True), fill=ACCENT)
    draw.text((64, 238), "让每一次互动", font=font(82, bold=True), fill=TEXT)
    draw.text((64, 334), "都有回应", font=font(82, bold=True), fill=TEXT)
    draw.text((68, 448), "声控、传统模式与五款小游戏，", font=font(27), fill=MUTED)
    draw.text((68, 488), "装进同一个本地控制台。", font=font(27), fill=MUTED)

    # 右上大图标（品牌视觉锚点）
    icon_card = Image.new("RGBA", img.size, (0, 0, 0, 0))
    icd = ImageDraw.Draw(icon_card)
    glow = Image.new("RGBA", img.size, (0, 0, 0, 0))
    ImageDraw.Draw(glow).rounded_rectangle((792, 204, 1008, 420), radius=54, fill=(255, 127, 168, 95))
    img.alpha_composite(glow.filter(ImageFilter.GaussianBlur(28)))
    icd.rounded_rectangle((786, 196, 1002, 412), radius=50, fill=(24, 17, 36, 245), outline=(255, 127, 168, 200), width=3)
    big_logo = Image.open(brand).convert("RGBA").resize((168, 168), Image.LANCZOS)
    icon_card.alpha_composite(big_logo, ((786 + 1002 - 168) // 2, (196 + 412 - 168) // 2))
    img.alpha_composite(icon_card)
    draw = ImageDraw.Draw(img, "RGBA")

    # 三张倾斜的界面卡片（后两张在两侧，传统模式居中靠前）
    tilted_card(
        img, DOCS / "android-v113-sound-mapping.png",
        crop=(530, 270, 1470, 926), size=(400, 280), center=(248, 744), angle=-6,
        border=(255, 127, 168, 225), radius=26,
    )
    tilted_card(
        img, DOCS / "android-v113-games.png",
        crop=(530, 200, 1470, 856), size=(400, 280), center=(832, 744), angle=6,
        border=(255, 180, 94, 225), radius=26,
    )
    tilted_card(
        img, DOCS / "android-traditional-live-100.png",
        crop=(530, 250, 1470, 1039), size=(500, 420), center=(540, 758), angle=0,
        border=(177, 140, 255, 235), radius=30,
    )
    draw = ImageDraw.Draw(img, "RGBA")

    # 四个核心功能卡片
    cards = [
        ("01", "直连蓝牙", "无需电脑\n实时电量", ACCENT),
        ("02", "声控互动", "系统音频\n麦克风兜底", MINT),
        ("03", "传统模式", "自定义强度频率\n40 个手册预设", PURPLE),
        ("04", "五款小游戏", "玩法驱动输出\n得分失误有反馈", AMBER),
    ]
    x0, gap, cw, top, height = 66, 16, 222, 1034, 158
    for i, (num, title, desc, color) in enumerate(cards):
        x = x0 + i * (cw + gap)
        y = top
        draw.rounded_rectangle((x, y, x + cw, y + height), radius=24, fill=CARD_BG, outline=CARD_LINE, width=1)
        draw.rounded_rectangle((x + 22, y + 22, x + 22 + 34, y + 22 + 5), radius=3, fill=color)
        draw.text((x + 22, y + 34), num, font=font(18, bold=True, latin=True), fill=color)
        draw.text((x + 22, y + 62), title, font=font(23, bold=True), fill=TEXT)
        for j, line in enumerate(desc.split("\n")):
            draw.text((x + 22, y + 100 + j * 24), line, font=font(15), fill=MUTED)

    # 能力补充条
    draw.rounded_rectangle((66, 1214, 1014, 1260), radius=23, fill=CARD_BG, outline=CARD_LINE, width=1)
    draw.text((540, 1237), "悬浮控制窗   ·   本地离线可用   ·   断链自动重连   ·   安全归零", font=font(17, bold=True), fill=MUTED, anchor="mm")

    footer(img, draw)
    out_png = OUT / "main-poster-v1.1.3.png"
    img.convert("RGB").save(out_png, optimize=True)
    img.convert("RGB").save(OUT / "main-poster-v1.1.3.pdf", resolution=150.0)
    print("wrote", out_png, img.size)


if __name__ == "__main__":
    main()

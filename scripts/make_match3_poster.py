#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""生成「消消乐 · 回甘」小游戏示例海报（1080×1440）。"""
from pathlib import Path
import sys

from PIL import Image, ImageDraw

sys.path.insert(0, str(Path(__file__).resolve().parent))
from make_feature_posters import (  # noqa: E402
    ROOT, OUT, DOCS, font, background, pill, paste_round_photo, feature_cards, footer,
    TEXT, MUTED, FAINT, ACCENT, PURPLE, MINT, AMBER, DIM_LINE, PILL_DARK,
)


def main():
    img = background(2)
    draw = ImageDraw.Draw(img, "RGBA")

    # 淡水印
    wm = Image.new("RGBA", img.size, (0, 0, 0, 0))
    wd = ImageDraw.Draw(wm)
    wd.text((1030, 330), "回甘", font=font(230, bold=True), fill=(255, 255, 255, 8), anchor="ra")
    img.alpha_composite(wm)
    draw = ImageDraw.Draw(img, "RGBA")

    # 品牌头
    brand = ROOT / "android/app/src/main/res/drawable-xxxhdpi/ic_brand_logo.png"
    lg = Image.open(brand).convert("RGBA").resize((86, 86), Image.LANCZOS)
    img.alpha_composite(lg, (62, 50))
    draw = ImageDraw.Draw(img, "RGBA")
    draw.text((168, 62), "啵啵贝控制台", font=font(44, bold=True), fill=TEXT)
    draw.text((170, 120), "BOBOBEI CONSOLE  ·  v1.1.3", font=font(18, latin=True), fill=MUTED)
    ptxt = "GAME FEATURE  01 / 05"
    pf = font(18, bold=True, latin=True)
    bbox = draw.textbbox((0, 0), ptxt, font=pf)
    pw = bbox[2] - bbox[0] + 44
    pill(draw, (1016 - pw, 62), ptxt, ACCENT, bg=PILL_DARK, outline=ACCENT, f=pf, pad_x=22, pad_y=12)
    draw.line((64, 162, 1016, 162), fill=DIM_LINE, width=1)
    for i, c in enumerate((ACCENT, PURPLE, MINT)):
        draw.ellipse((970 + i * 18, 156, 978 + i * 18, 164), fill=c)

    # Kicker / 标题 / 副标题
    draw.rounded_rectangle((68, 194, 76, 222), radius=4, fill=ACCENT)
    draw.text((94, 193), "MINI GAME   /   消消乐 · 回甘", font=font(23, bold=True), fill=ACCENT)
    draw.text((64, 240), "把每一颗糖", font=font(74, bold=True), fill=TEXT)
    draw.text((64, 328), "消成回甘", font=font(74, bold=True), fill=TEXT)
    draw.text((68, 430), "8×8 五色三消，消除、连锁与特殊糖，都变成三路真实反馈。", font=font(27), fill=MUTED)
    draw.text((68, 470), "糖度越堆越高：封罐结算，或溢罐爆表。", font=font(27), fill=MUTED)

    # 两张竖屏游戏截图（裁掉底部多余留白，保持 860:1344 比例）
    crop = (0, 10, 860, 1354)
    size = (320, 500)
    draw = paste_round_photo(
        img, draw, DOCS / "android-match3-blast.png",
        crop=crop, size=size, pos=(174, 516), radius=28, border=PURPLE,
    )
    draw = paste_round_photo(
        img, draw, DOCS / "android-match3-animation.png",
        crop=crop, size=size, pos=(586, 516), radius=28, border=ACCENT,
    )
    # 截图说明
    draw.ellipse((244, 1028, 252, 1036), fill=PURPLE)
    draw.text((260, 1022), "直线糖引爆 · 先回甘后清场", font=font(18, bold=True), fill=TEXT)
    draw.ellipse((658, 1028, 666, 1036), fill=ACCENT)
    draw.text((674, 1022), "三连消除 · 闪白与糖屑连锁", font=font(18, bold=True), fill=TEXT)

    # 三个规则亮点
    cards = [
        ("01", "8×8 五色三消", "交换相邻两格，三连即消\n连锁掉落 · 每颗糖 H+1", ACCENT),
        ("02", "特殊糖 · 回甘", "直线糖 / 炸弹 / 彩虹糖\n先释放回甘 G，再清场", PURPLE),
        ("03", "封罐 / 溢罐", "H=100 安全封罐结算\n超过 100 溢罐爆表", AMBER),
    ]
    feature_cards(img, draw, cards, top=1062, height=166)

    # 模式补充条
    draw.rounded_rectangle((72, 1244, 1008, 1288), radius=22, fill=(24, 18, 35), outline=(62, 50, 82), width=1)
    draw.text((540, 1266), "慢品 / 焦糖模式   ·   存货加成   ·   可选电流加罚（默认关闭）", font=font(16, bold=True), fill=MUTED, anchor="mm")

    footer(img, draw)
    out_png = OUT / "match3-huigan-poster.png"
    img.convert("RGB").save(out_png, optimize=True)
    img.convert("RGB").save(OUT / "match3-huigan-poster.pdf", resolution=150.0)
    print("wrote", out_png, img.size)


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""生成一页版「更新报告 1.0.6 → 1.1.3」海报（1080×1440）。"""
from pathlib import Path
import sys

from PIL import Image, ImageDraw

sys.path.insert(0, str(Path(__file__).resolve().parent))
from make_feature_posters import (  # noqa: E402
    ROOT, OUT, W, H, font, background, pill,
    TEXT, MUTED, FAINT, ACCENT, PURPLE, MINT, AMBER,
    CARD_BG, CARD_LINE, DIM_LINE, PILL_DARK,
)


ROWS = [
    ("1.0.6", "小游戏重开体验优化", "体验优化",
     "取消冷却，结束后统一显示「开始游戏」，点击即可重置并立即开始。", ACCENT),
    ("1.0.7 – 1.0.8", "《消消乐：回甘》上线", "游戏内容",
     "新增三消玩法与完整消除动画。", PURPLE),
    ("1.0.9 – 1.0.12", "小游戏阵容扩充", "小游戏",
     "新增《扑翅》《跳一跳》；跳一跳采用完整上游原版，\n支持落地浪继续操作、失败即时结算、爆表后台执行。", MINT),
    ("1.1.0", "新增「传统模式」", "传统模式",
     "自定义强度与频率；40 个手册预设，每行 4 个按钮；点击开始、再点结束、切换自动归零。", ACCENT),
    ("1.1.1 – 1.1.2", "蓝牙连接稳定性优化", "连接稳定",
     "写入限速、延长超时、优先无响应写、Android 13 新接口；意外断链自动重连并归零。", AMBER),
    ("1.1.3", "品牌与界面升级", "品牌升级",
     "新 Logo 与桌面图标、导航栏实时电量、传统模式输出单行适配、预设按钮去掉括号说明。", PURPLE),
]


def wrap(draw, text, f, max_width):
    lines, cur = [], ""
    for ch in text:
        if draw.textlength(cur + ch, font=f) <= max_width:
            cur += ch
        else:
            if cur:
                lines.append(cur)
            cur = ch
    if cur:
        lines.append(cur)
    return lines


def main():
    img = background(0)
    draw = ImageDraw.Draw(img, "RGBA")

    # 淡水印页码
    wm = Image.new("RGBA", img.size, (0, 0, 0, 0))
    ImageDraw.Draw(wm).text((1030, 330), "v1.1.3", font=font(170, bold=True, latin=True), fill=(255, 255, 255, 9), anchor="ra")
    img.alpha_composite(wm)
    draw = ImageDraw.Draw(img, "RGBA")

    # 品牌头
    brand = ROOT / "android/app/src/main/res/drawable-xxxhdpi/ic_brand_logo.png"
    lg = Image.open(brand).convert("RGBA").resize((82, 82), Image.LANCZOS)
    img.alpha_composite(lg, (62, 48))
    draw = ImageDraw.Draw(img, "RGBA")
    draw.text((160, 58), "啵啵贝控制台", font=font(42, bold=True), fill=TEXT)
    draw.text((162, 114), "BOBOBEI CONSOLE  ·  UPDATE REPORT", font=font(17, latin=True), fill=MUTED)
    pill(draw, (722, 62), "UPDATE REPORT  1.0.6 → 1.1.3", ACCENT, bg=PILL_DARK, outline=ACCENT, f=font(16, bold=True, latin=True), pad_x=18, pad_y=11)
    draw.line((64, 160, 1016, 160), fill=DIM_LINE, width=1)
    for i, c in enumerate((ACCENT, PURPLE, MINT)):
        draw.ellipse((970 + i * 18, 154, 978 + i * 18, 162), fill=c)

    # 标题区
    draw.rounded_rectangle((68, 190, 76, 218), radius=4, fill=ACCENT)
    draw.text((94, 189), "VERSION HISTORY   /   更新报告", font=font(23, bold=True), fill=ACCENT)
    draw.text((64, 236), "从 1.0.6", font=font(72, bold=True), fill=TEXT)
    draw.text((64, 320), "到 1.1.3", font=font(72, bold=True), fill=TEXT)
    draw.text((68, 420), "六次关键迭代，把控制、互动与体验做得更完整。", font=font(25), fill=MUTED)

    # 时间线
    top, row_h, gap = 492, 120, 9
    centers = []
    for i, (ver, title, tag, desc, color) in enumerate(ROWS):
        y = top + i * (row_h + gap)
        cy = y + row_h // 2
        centers.append(cy)
        # 卡片
        x0, x1 = 252, 1016
        draw.rounded_rectangle((x0, y, x1, y + row_h), radius=24, fill=CARD_BG, outline=CARD_LINE, width=1)
        draw.rounded_rectangle((x0 + 14, y + 22, x0 + 19, y + row_h - 22), radius=3, fill=color)
        draw.text((x0 + 38, y + 15), title, font=font(25, bold=True), fill=TEXT)
        draw.text((x1 - 22, y + 20), tag, font=font(16, bold=True), fill=color, anchor="ra")
        f = font(17)
        lines = []
        for para in desc.split("\n"):
            lines.extend(wrap(draw, para, f, x1 - (x0 + 38) - 30))
        for j, line in enumerate(lines[:2]):
            draw.text((x0 + 38, y + 55 + j * 25), line, font=f, fill=MUTED)
        # 左侧版本号
        vf = font(21 if len(ver) >= 12 else (24 if len(ver) <= 5 else 22), bold=True)
        draw.text((198, cy), ver, font=vf, fill=color, anchor="rm")

    # 时间线轴线与节点
    lx = 226
    draw.line((lx, centers[0], lx, centers[-1]), fill=DIM_LINE, width=2)
    for cy, (_, _, _, _, color) in zip(centers, ROWS):
        draw.ellipse((lx - 10, cy - 10, lx + 10, cy + 10), fill=(11, 8, 18))
        draw.ellipse((lx - 9, cy - 9, lx + 9, cy + 9), outline=color, width=2)
        draw.ellipse((lx - 4, cy - 4, lx + 4, cy + 4), fill=color)

    # 底部结论条
    draw.rounded_rectangle((64, 1264, 1016, 1300), radius=18, fill=(30, 22, 43), outline=DIM_LINE, width=1)
    draw.text((540, 1282), "更好用的啵啵贝控制台  ·  当前版本 v1.1.3", font=font(18, bold=True), fill=TEXT, anchor="mm")

    # 页脚
    draw.line((64, 1318, 1016, 1318), fill=DIM_LINE, width=1)
    lg2 = Image.open(brand).convert("RGBA").resize((38, 38), Image.LANCZOS)
    img.alpha_composite(lg2, (62, 1332))
    draw = ImageDraw.Draw(img, "RGBA")
    draw.text((112, 1336), "直连本机  ·  悬浮声控  ·  传统模式  ·  五款小游戏", font=font(17, bold=True), fill=TEXT)
    draw.text((112, 1365), "仅限成年人使用  ·  非官方社区实现  ·  与 FUNF 无关", font=font(14), fill=FAINT)
    draw.text((1016, 1336), "v1.1.3", font=font(21, bold=True, latin=True), fill=ACCENT, anchor="ra")
    draw.text((1016, 1365), "Android 10+", font=font(14, latin=True), fill=FAINT, anchor="ra")

    out_png = OUT / "update-report-1.0.6-to-1.1.3.png"
    img.convert("RGB").save(out_png, optimize=True)
    img.convert("RGB").save(OUT / "update-report-1.0.6-to-1.1.3.pdf", resolution=150.0)
    print("wrote", out_png, img.size)


if __name__ == "__main__":
    main()

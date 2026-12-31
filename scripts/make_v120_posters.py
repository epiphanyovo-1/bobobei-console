#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""生成 v1.2.0 两张海报（1080×1440）：
1) v1.2.0 更新亮点（寸止模式上线 / 节拍 / 结算强度 / 体验修复）
2) 寸止模式 Edgeing 玩法指南（节拍联动 / 停与恢复 / 结算 / 安全）
"""
from pathlib import Path
import sys

import numpy as np
from PIL import Image, ImageDraw, ImageFilter

sys.path.insert(0, str(Path(__file__).resolve().parent))
from make_feature_posters import (  # noqa: E402
    ROOT, OUT, DOCS, W, H, font, pill, rounded_mask,
    TEXT, MUTED, FAINT, ACCENT, PURPLE, MINT, AMBER,
    CARD_BG, CARD_LINE, DIM_LINE, PILL_DARK,
)

BRAND = ROOT / "android/app/src/main/res/drawable-xxxhdpi/ic_brand_logo.png"
SHOT_EDGEING = DOCS / "android-v120-edgeing-running.png"
SHOT_SETTLE = DOCS / "android-v120-settlement-settings.png"


# ============================================================ 基础绘制
def right_pill(draw, right, top, text, fg, bg=None, outline=None, f=None, pad_x=18, pad_y=10):
    f = f or font(16, bold=True, latin=True)
    bbox = draw.textbbox((0, 0), text, font=f)
    tw = bbox[2] - bbox[0]
    w = tw + pad_x * 2
    pill(draw, (right - w, top), text, fg, bg=bg, outline=outline, f=f, pad_x=pad_x, pad_y=pad_y)
    return w


def brand_header(img, draw, subline, pill_text, pill_top=60):
    lg = Image.open(BRAND).convert("RGBA").resize((76, 76), Image.LANCZOS)
    img.alpha_composite(lg, (62, 44))
    draw = ImageDraw.Draw(img, "RGBA")
    draw.text((152, 52), "啵啵贝控制台", font=font(40, bold=True), fill=TEXT)
    draw.text((154, 104), subline, font=font(15, latin=True), fill=MUTED)
    right_pill(draw, 1016, pill_top, pill_text, ACCENT, bg=PILL_DARK, outline=ACCENT, f=font(15, bold=True, latin=True), pad_x=16, pad_y=10)
    draw.line((64, 154, 1016, 154), fill=DIM_LINE, width=1)
    for i, c in enumerate((ACCENT, PURPLE, MINT)):
        draw.ellipse((970 + i * 18, 148, 978 + i * 18, 156), fill=c)
    return draw


def footer(img, draw, left_title, left_sub, right_title="v1.2.0", right_sub="ANDROID 10+ · VERSIONCODE 18"):
    draw.line((64, 1332, 1016, 1332), fill=DIM_LINE, width=1)
    lg = Image.open(BRAND).convert("RGBA").resize((38, 38), Image.LANCZOS)
    img.alpha_composite(lg, (62, 1346))
    draw = ImageDraw.Draw(img, "RGBA")
    draw.text((112, 1347), left_title, font=font(17, bold=True), fill=TEXT)
    draw.text((112, 1376), left_sub, font=font(13), fill=FAINT)
    draw.text((1016, 1348), right_title, font=font(20, bold=True, latin=True), fill=ACCENT, anchor="ra")
    draw.text((1016, 1377), right_sub, font=font(12, latin=True), fill=FAINT, anchor="ra")
    return draw


def screenshot_card(src, crop, size, angle=0, border=ACCENT, radius=30, pad=60):
    shot = Image.open(src).convert("RGB").crop(crop).resize(size, Image.LANCZOS).convert("RGBA")
    shot.putalpha(rounded_mask(size, radius))
    card = Image.new("RGBA", (size[0] + pad * 2, size[1] + pad * 2), (0, 0, 0, 0))
    card.alpha_composite(shot, (pad, pad))
    cd = ImageDraw.Draw(card)
    cd.rounded_rectangle((pad, pad, pad + size[0] - 1, pad + size[1] - 1), radius=radius, outline=tuple(border[:3]), width=3)
    if angle:
        card = card.rotate(angle, resample=Image.BICUBIC, expand=True)
    return card


def paste_card(img, card, center, shadow_alpha=0.58, shadow_blur=18, shadow_dy=22):
    alpha = card.split()[3]
    shadow = Image.new("RGBA", card.size, (0, 0, 0, 0))
    shadow.putalpha(alpha.point(lambda a: int(a * shadow_alpha)))
    shadow = shadow.filter(ImageFilter.GaussianBlur(shadow_blur))
    x = center[0] - card.width // 2
    y = center[1] - card.height // 2
    img.alpha_composite(shadow, (x, y + shadow_dy))
    img.alpha_composite(card, (x, y))


def rounded_panel(draw, box, radius=24, fill=CARD_BG, outline=CARD_LINE, width=1):
    draw.rounded_rectangle(box, radius=radius, fill=fill, outline=outline, width=width)


def pill_button(draw, box, text, fg, f, bg=None, outline=None, width=2):
    draw.rounded_rectangle(box, radius=(box[3] - box[1]) // 2, fill=bg, outline=outline, width=width)
    cx = (box[0] + box[2]) / 2
    cy = (box[1] + box[3]) / 2 - 1
    draw.text((cx, cy), text, font=f, fill=fg, anchor="mm")


CROP_APP = (525, 36, 1475, 1140)


# ============================================================ 海报一：更新亮点
def make_update_poster():
    from make_feature_posters import background
    img = background(2)
    draw = ImageDraw.Draw(img, "RGBA")

    # 淡水印
    wm = Image.new("RGBA", img.size, (0, 0, 0, 0))
    ImageDraw.Draw(wm).text((1036, 288), "v1.2.0", font=font(150, bold=True, latin=True), fill=(255, 255, 255, 8), anchor="ra")
    img.alpha_composite(wm)
    draw = ImageDraw.Draw(img, "RGBA")

    draw = brand_header(img, draw, "BOBOBEI CONSOLE  ·  v1.2.0 UPDATE HIGHLIGHTS", "UPDATE HIGHLIGHTS  ·  ANDROID 10+")

    # 标题区
    draw.rounded_rectangle((68, 184, 76, 212), radius=4, fill=ACCENT)
    draw.text((94, 182), "VERSION HIGHLIGHTS   /   更新亮点", font=font(23, bold=True), fill=ACCENT)
    draw.text((64, 222), "寸止模式上线", font=font(80, bold=True), fill=TEXT)
    draw.text((68, 326), "把节奏交给 TA，把忍耐留给自己。", font=font(32, bold=True), fill=ACCENT)
    draw.text((68, 376), "v1.2.0  ·  新玩法 / 新设置 / 更顺手的手机端体验", font=font(22), fill=MUTED)

    # 两张倾斜截图卡片
    game_card = screenshot_card(SHOT_EDGEING, CROP_APP, (318, 370), angle=-5, border=(255, 127, 168, 230), radius=28, pad=58)
    paste_card(img, game_card, (300, 650), shadow_alpha=0.62)
    settle_card = screenshot_card(SHOT_SETTLE, CROP_APP, (318, 370), angle=5, border=(255, 180, 94, 230), radius=28, pad=58)
    paste_card(img, settle_card, (780, 650), shadow_alpha=0.62)
    draw = ImageDraw.Draw(img, "RGBA")

    # 截图下方标注条
    for x0, x1, text, color in (
        (64, 528, "寸止游戏  ·  节拍跟随输出", ACCENT),
        (552, 1016, "结算强度  ·  三路独立可调", AMBER),
    ):
        rounded_panel(draw, (x0, 858, x1, 902), radius=22, fill=(20, 15, 30, 235), outline=DIM_LINE)
        draw.ellipse((x0 + 20, 875, x0 + 30, 885), fill=color)
        draw.text(((x0 + x1) // 2 + 10, 880), text, font=font(18, bold=True), fill=TEXT, anchor="mm")

    # 功能亮点 2×2
    features = [
        ("01", "寸止模式上线", "女性向 18+ 互动游戏 · 六种收尾\n节拍、指示词、强度都可自选", ACCENT),
        ("02", "玩具跟随节拍", "每个节拍点输出 · 周期随 BPM 变化\n节拍器「咚」声更响、更厚", MINT),
        ("03", "结算强度自选", "吮吸 / 震动 / 电击 独立调节\n强度 0–100 · 持续 0–120 秒", AMBER),
        ("04", "允许后自动结算", "抽中「可以了」立即按设定输出\n紧急停止 → 归零并返回设置", PURPLE),
    ]
    x0, top, cw, ch, gapx, gapy = 64, 922, 466, 140, 20, 14
    for i, (num, title, desc, color) in enumerate(features):
        x = x0 + (i % 2) * (cw + gapx)
        y = top + (i // 2) * (ch + gapy)
        rounded_panel(draw, (x, y, x + cw, y + ch), radius=24, fill=CARD_BG, outline=CARD_LINE)
        draw.rounded_rectangle((x + 18, y + 22, x + 23, y + ch - 22), radius=3, fill=color)
        draw.text((x + 38, y + 15), num, font=font(16, bold=True, latin=True), fill=color)
        draw.text((x + 38, y + 40), title, font=font(26, bold=True), fill=TEXT)
        for j, line in enumerate(desc.split("\n")):
            draw.text((x + 38, y + 84 + j * 25), line, font=font(16), fill=MUTED)

    # 底部优化条
    rounded_panel(draw, (64, 1238, 1016, 1294), radius=28, fill=(25, 18, 37), outline=DIM_LINE)
    draw.text((540, 1266), "五页签导航  ·  电量独立顶行  ·  游戏页紧凑无留白  ·  开始页居中可滑动  ·  指示词可滑动", font=font(17, bold=True), fill=MUTED, anchor="mm")

    draw = footer(img, draw, "啵啵贝控制台  ·  v1.2.0 更新亮点", "直连本机  ·  寸止模式  ·  声控  ·  传统模式  ·  五款小游戏", right_title="v1.2.0", right_sub="UPDATE HIGHLIGHTS  ·  ANDROID 10+")

    out_png = OUT / "v1.2.0-update-highlights.png"
    img.convert("RGB").save(out_png, optimize=True)
    print("wrote", out_png, img.size)


# ============================================================ 海报二：寸止模式玩法
def wine_background():
    yy, xx = np.mgrid[0:H, 0:W].astype(np.float32)
    t = (yy / (H - 1))[..., None]
    top = np.array([16, 7, 14], dtype=np.float32)
    bottom = np.array([43, 13, 29], dtype=np.float32)
    rgb = top * (1 - t) + bottom * t

    def glow(cx, cy, radius, color, strength):
        d2 = (xx - cx) ** 2 + (yy - cy) ** 2
        g = np.exp(-d2 / (2 * (radius * 0.55) ** 2)) * strength
        return g[..., None] * np.array(color, dtype=np.float32)

    rgb += glow(930, -40, 560, (255, 85, 145), 0.24)
    rgb += glow(-90, 590, 540, (130, 72, 200), 0.16)
    rgb += glow(980, 1320, 520, (255, 110, 160), 0.10)
    rgb = np.clip(rgb, 0, 255).astype(np.uint8)
    img = Image.fromarray(np.dstack([rgb, np.full((H, W), 255, dtype=np.uint8)]), "RGBA")

    over = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    od = ImageDraw.Draw(over)
    for x in range(0, W, 60):
        od.line((x, 0, x, H), fill=(255, 255, 255, 4), width=1)
    for y in range(0, H, 60):
        od.line((0, y, W, y), fill=(255, 255, 255, 4), width=1)
    img.alpha_composite(over)
    return img


def make_gameplay_poster():
    img = wine_background()
    draw = ImageDraw.Draw(img, "RGBA")

    # 淡水印
    wm = Image.new("RGBA", img.size, (0, 0, 0, 0))
    ImageDraw.Draw(wm).text((1040, 380), "EDGEING", font=font(180, bold=True, latin=True), fill=(255, 255, 255, 8), anchor="ra")
    img.alpha_composite(wm)
    draw = ImageDraw.Draw(img, "RGBA")

    draw = brand_header(img, draw, "BOBOBEI CONSOLE  ·  EDGEING MODE  ·  PLAYER GUIDE", "FEMME 18+  ·  PLAYER GUIDE")

    # 标题区
    draw.rounded_rectangle((68, 180, 76, 208), radius=4, fill=ACCENT)
    draw.text((94, 178), "EDGEING MODE   /   玩法指南", font=font(23, bold=True), fill=ACCENT)
    draw.text((64, 214), "寸止模式", font=font(94, bold=True), fill=TEXT)
    draw.text((68, 334), "把节奏交给 TA，把忍耐留给自己。", font=font(31, bold=True), fill=ACCENT)
    # 三个概要胶囊
    px = 68
    for text, col, bg in (
        ("3–30 分钟 / 自定义 / 随机", MUTED, PILL_DARK),
        ("四档难度", PURPLE, PILL_DARK),
        ("六种收尾方式", AMBER, PILL_DARK),
    ):
        w, h = pill(draw, (px, 386), text, col, bg=bg, outline=DIM_LINE, f=font(16, bold=True), pad_x=16, pad_y=9)
        px += w + 12

    # 左侧：游戏实机截图（直立手机卡片）
    card = screenshot_card(SHOT_EDGEING, CROP_APP, (400, 460), angle=0, border=(255, 127, 168, 235), radius=30, pad=0)
    paste_card(img, card, (264, 700), shadow_alpha=0.62, shadow_blur=22, shadow_dy=22)
    draw = ImageDraw.Draw(img, "RGBA")

    # 右侧：三块说明面板
    rx0, rx1 = 490, 1016
    tx = rx0 + 22
    rounded_panel(draw, (rx0, 466, rx1, 636), radius=22, fill=(23, 13, 24, 235), outline=(78, 44, 66))
    draw.text((tx, 480), "01  跟着节拍走", font=font(24, bold=True), fill=ACCENT)
    draw.text((rx1 - 22, 487), "频率 = BPM", font=font(14, bold=True, latin=False), fill=FAINT, anchor="ra")
    draw.text((tx, 518), "每个节拍点输出高位，拍间回落到低位。", font=font(16), fill=TEXT)
    # 节拍脉冲示意
    bx, base = tx, 594
    for i in range(14):
        high = i % 2 == 0
        h = 32 if high else 15
        color = ACCENT if high else (255, 150, 185, 120)
        draw.rounded_rectangle((bx + i * 19, base - h, bx + i * 19 + 10, base), radius=3, fill=color)
    draw.text((858, 552), "BPM 100 ≈ 0.6 秒", font=font(15, bold=True), fill=TEXT)
    draw.text((858, 575), "BPM 150 ≈ 0.4 秒", font=font(15), fill=MUTED)
    draw.text((tx, 604), "默认：快速 吮80/震40/电0 · 慢速 40/15/0", font=font(14), fill=MUTED)

    rounded_panel(draw, (rx0, 648, rx1, 790), radius=22, fill=(23, 13, 24, 235), outline=(78, 44, 66))
    draw.text((tx, 662), "02  想停就停", font=font(24, bold=True), fill=MINT)
    draw.text((rx1 - 22, 669), "全程可紧急停止", font=font(14), fill=FAINT, anchor="ra")
    pill_button(draw, (tx, 704, tx + 188, 742), "我快到了 / 停", (28, 10, 20), f=font(18, bold=True), bg=ACCENT)
    draw.text((tx + 206, 723), "→ 立即三路归零", font=font(18, bold=True), fill=TEXT, anchor="lm")
    pill_button(draw, (tx, 750, tx + 150, 786), "我忍住了", ACCENT, f=font(17, bold=True), bg=(28, 15, 28), outline=ACCENT, width=2)
    draw.text((tx + 168, 768), "→ 恢复节拍输出", font=font(18, bold=True), fill=TEXT, anchor="lm")

    rounded_panel(draw, (rx0, 802, rx1, 946), radius=22, fill=(23, 13, 24, 235), outline=(78, 44, 66))
    draw.text((tx, 816), "03  结算强度由你定", font=font(24, bold=True), fill=AMBER)
    draw.text((tx, 852), "吮吸 / 震动 / 电击 · 强度 0–100 · 持续 0–120 秒", font=font(15), fill=TEXT)
    draw.text((tx, 877), "默认：吮60/10s · 震30/10s · 电0/0s（电击默认关闭）", font=font(14), fill=MUTED)
    draw.text((tx, 902), "抽中「可以了」等允许结果后自动开始结算", font=font(16, bold=True), fill=ACCENT)

    # 结算流程
    draw.rounded_rectangle((68, 970, 76, 998), radius=4, fill=AMBER)
    draw.text((94, 962), "允许之后，开始结算", font=font(30, bold=True), fill=TEXT)
    draw.text((1016, 974), "抽选允许 / 一定允许 / 连续 / 延长战许可 等", font=font(14), fill=MUTED, anchor="ra")

    steps = [
        ("01", "抽中 / 允许", "抽选抽中「可以了」\n或其他允许结果时开始结算", ACCENT),
        ("02", "按设定输出", "吮吸 / 震动 / 电击各自输出\n强度与持续时间按设置生效", AMBER),
        ("03", "到点自动停止", "某路到点先归零\n全部结束显示「结算完成」", MINT),
    ]
    sx, sy, sw, sh, sgap = 64, 1018, 306, 136, 17
    for i, (num, title, desc, color) in enumerate(steps):
        x = sx + i * (sw + sgap)
        rounded_panel(draw, (x, sy, x + sw, sy + sh), radius=22, fill=(24, 13, 24, 235), outline=(78, 44, 66))
        draw.rounded_rectangle((x + 20, sy + 18, x + 46, sy + 23), radius=2, fill=color)
        draw.text((x + 20, sy + 28), num, font=font(15, bold=True, latin=True), fill=color)
        draw.text((x + 20, sy + 50), title, font=font(23, bold=True), fill=TEXT)
        for j, line in enumerate(desc.split("\n")):
            draw.text((x + 20, sy + 86 + j * 23), line, font=font(14), fill=MUTED)

    # 安全联动/紧急停止
    rounded_panel(draw, (64, 1172, 1016, 1314), radius=24, fill=(37, 14, 27), outline=(255, 127, 168, 140), width=2)
    # 左侧警示图标
    draw.rounded_rectangle((86, 1190, 118, 1222), radius=9, fill=ACCENT)
    draw.text((102, 1206), "■", font=font(16, bold=True), fill=(30, 10, 18), anchor="mm")
    draw.text((132, 1188), "紧急停止与安全联动", font=font(23, bold=True), fill=ACCENT)
    draw.text((88, 1230), "结算期间点击左上角「紧急停止」→ 立即停止结算、三路归零、返回设置界面。", font=font(16), fill=TEXT)
    draw.text((88, 1258), "离开页签 / 退后台 / 蓝牙断链 / 切换模式同样立即归零；自动重连不恢复本局。", font=font(15), fill=MUTED)
    draw.text((88, 1285), "仅直连本机 + 蓝牙就绪可用 · 电击默认 0 · 仅限 18+ 成年人在知情自愿前提下使用", font=font(14), fill=MUTED)

    draw = footer(img, draw, "啵啵贝控制台  ·  寸止模式 Edgeing", "仅限 18 岁以上  ·  非官方社区实现  ·  与 FUNF 无关", right_title="v1.2.0", right_sub="PLAYER GUIDE  ·  ANDROID 10+")

    out_png = OUT / "v1.2.0-edgeing-gameplay.png"
    img.convert("RGB").save(out_png, optimize=True)
    print("wrote", out_png, img.size)


if __name__ == "__main__":
    make_update_poster()
    make_gameplay_poster()

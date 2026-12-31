#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""生成「啵啵贝控制台」功能海报（声控 / 传统模式 / 小游戏，每种功能一页）。

输出：posters/01-sound-control.png、02-traditional-mode.png、03-mini-games.png
以及三页合订 PDF posters/BoboBei-Console-v1.1.3-feature-posters.pdf。
纯本地 Pillow 生成，不依赖网络。
"""
from pathlib import Path
from PIL import Image, ImageDraw, ImageFont, ImageFilter
import numpy as np

ROOT = Path(__file__).resolve().parent.parent
DOCS = ROOT / "docs"
OUT = ROOT / "posters"
OUT.mkdir(exist_ok=True)
W, H = 1080, 1440

FONT_REG = r"C:\Windows\Fonts\msyh.ttc"
FONT_BOLD = r"C:\Windows\Fonts\msyhbd.ttc"
FONT_LATIN = r"C:\Windows\Fonts\seguisb.ttf"
FONT_LATIN_B = r"C:\Windows\Fonts\seguisb.ttf"

TEXT = (247, 241, 245)
MUTED = (165, 156, 175)
FAINT = (118, 109, 128)
ACCENT = (255, 127, 168)
PURPLE = (177, 140, 255)
MINT = (79, 227, 193)
AMBER = (255, 180, 94)
CARD_BG = (24, 18, 35)
CARD_LINE = (62, 50, 82)
DIM_LINE = (48, 40, 62)
PILL_DARK = (17, 13, 26)
BG_TOP = np.array([11, 8, 18], dtype=np.float32)
BG_BOTTOM = np.array([25, 17, 36], dtype=np.float32)


def font(size, bold=False, latin=False):
    path = FONT_BOLD if bold else FONT_REG
    if latin:
        path = FONT_LATIN_B if bold else FONT_LATIN
    return ImageFont.truetype(path, size=size)


def background(seed: int) -> Image.Image:
    yy, xx = np.mgrid[0:H, 0:W].astype(np.float32)
    t = (yy / (H - 1))[..., None]
    rgb = BG_TOP * (1 - t) + BG_BOTTOM * t

    def glow(cx, cy, radius, color, strength):
        d2 = (xx - cx) ** 2 + (yy - cy) ** 2
        g = np.exp(-d2 / (2 * (radius * 0.55) ** 2)) * strength
        return g[..., None] * np.array(color, dtype=np.float32)

    # 偏右上粉光、左下紫光，不同页略微移动色块
    rgb += glow(930 + seed * 28, -40, 520, (255, 95, 150), 0.20)
    rgb += glow(-90 - seed * 12, 560 + seed * 35, 560, (115, 88, 235), 0.20)
    rgb += glow(960, 1280, 520, (255, 127, 168), 0.07)
    rgb = np.clip(rgb, 0, 255).astype(np.uint8)
    img = Image.fromarray(np.dstack([rgb, np.full((H, W), 255, dtype=np.uint8)]), "RGBA")

    # 细网格 + 暗角
    over = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    od = ImageDraw.Draw(over)
    for x in range(0, W, 60):
        od.line((x, 0, x, H), fill=(255, 255, 255, 5), width=1)
    for y in range(0, H, 60):
        od.line((0, y, W, y), fill=(255, 255, 255, 5), width=1)
    img.alpha_composite(over)
    return img


def rounded_mask(size, radius):
    mask = Image.new("L", size, 0)
    ImageDraw.Draw(mask).rounded_rectangle((0, 0, size[0] - 1, size[1] - 1), radius=radius, fill=255)
    return mask


def paste_round_photo(img, draw, src, crop, size, pos, radius=28, border=(255, 127, 168, 130), shadow=True):
    """裁切并粘贴带圆角/阴影/描边的应用截图，返回重新创建的 draw。"""
    shot = Image.open(src).convert("RGB").crop(crop).resize(size, Image.LANCZOS)
    x, y = pos
    w, h = size
    if shadow:
        sh = Image.new("RGBA", img.size, (0, 0, 0, 0))
        ImageDraw.Draw(sh).rounded_rectangle((x, y + 18, x + w, y + h + 18), radius=radius + 4, fill=(0, 0, 0, 165))
        img.alpha_composite(sh.filter(ImageFilter.GaussianBlur(22)))
    rgba = shot.convert("RGBA")
    rgba.putalpha(rounded_mask(size, radius))
    img.alpha_composite(rgba, (x, y))
    draw = ImageDraw.Draw(img, "RGBA")
    draw.rounded_rectangle((x, y, x + w - 1, y + h - 1), radius=radius, outline=tuple(border[:3]), width=2)
    return draw


def pill(draw, xy, text, fg, bg=None, outline=None, f=None, pad_x=18, pad_y=9, radius=None):
    x, y = xy
    f = f or font(19, bold=True)
    bbox = draw.textbbox((0, 0), text, font=f)
    tw, th = bbox[2] - bbox[0], bbox[3] - bbox[1]
    w, h = tw + pad_x * 2, th + pad_y * 2
    r = radius if radius is not None else h // 2
    if bg:
        draw.rounded_rectangle((x, y, x + w, y + h), radius=r, fill=tuple(bg[:3]))
    if outline:
        draw.rounded_rectangle((x, y, x + w, y + h), radius=r, outline=tuple(outline[:3]), width=2)
    draw.text((x + w / 2, y + h / 2 - 1), text, font=f, fill=tuple(fg[:3]), anchor="mm")
    return w, h


def feature_cards(img, draw, cards, top=1032, height=176):
    x0, gap, cw = 72, 24, 296
    for i, (num, title, desc, color) in enumerate(cards):
        x = x0 + i * (cw + gap)
        y = top
        draw.rounded_rectangle((x, y, x + cw, y + height), radius=24, fill=CARD_BG, outline=CARD_LINE, width=1)
        # 顶部小色条 + 编号
        draw.rounded_rectangle((x + 24, y + 24, x + 24 + 36, y + 24 + 5), radius=3, fill=color)
        draw.text((x + 24, y + 38), num, font=font(20, bold=True, latin=True), fill=color)
        draw.text((x + 24, y + 70), title, font=font(26, bold=True), fill=TEXT)
        for j, line in enumerate(desc.split("\n")):
            draw.text((x + 24, y + 112 + j * 25), line, font=font(17), fill=MUTED)
    return draw


def header(img, draw, page_no, kicker, headline, subtitle):
    # 巨大淡页码
    wm = Image.new("RGBA", img.size, (0, 0, 0, 0))
    wd = ImageDraw.Draw(wm)
    wd.text((1030, 330), f"{page_no:02d}", font=font(310, bold=True, latin=True), fill=(255, 255, 255, 10), anchor="ra")
    img.alpha_composite(wm)

    # 品牌行
    brand = ROOT / "android/app/src/main/res/drawable-xxxhdpi/ic_brand_logo.png"
    lg = Image.open(brand).convert("RGBA").resize((86, 86), Image.LANCZOS)
    img.alpha_composite(lg, (62, 50))
    draw = ImageDraw.Draw(img, "RGBA")
    draw.text((168, 62), "啵啵贝控制台", font=font(44, bold=True), fill=TEXT)
    draw.text((170, 120), "BOBOBEI CONSOLE  ·  v1.1.3", font=font(18, latin=True), fill=MUTED)
    # 右上页码胶囊
    ptxt = f"FEATURE  {page_no:02d} / 03"
    pf = font(18, bold=True, latin=True)
    bbox = draw.textbbox((0, 0), ptxt, font=pf)
    pw = bbox[2] - bbox[0] + 44
    pill(draw, (1016 - pw, 62), ptxt, ACCENT, bg=PILL_DARK, outline=(255, 127, 168, 110), f=pf, pad_x=22, pad_y=12)
    # 顶部分隔线与小装饰点
    draw.line((64, 162, 1016, 162), fill=DIM_LINE, width=1)
    for i, c in enumerate((ACCENT, PURPLE, MINT)):
        draw.ellipse((970 + i * 18, 156, 978 + i * 18, 164), fill=c)

    # Kicker
    draw.rounded_rectangle((68, 194, 76, 222), radius=4, fill=ACCENT)
    draw.text((94, 193), kicker, font=font(23, bold=True), fill=ACCENT)

    # 大标题
    y = 240
    for line in headline.split("\n"):
        draw.text((64, y), line, font=font(74, bold=True), fill=TEXT)
        y += 88
    # 副标题
    sy = y + 12
    for line in subtitle.split("\n"):
        draw.text((68, sy), line, font=font(27), fill=MUTED)
        sy += 40
    return draw, sy


def footer(img, draw):
    draw.line((64, 1308, 1016, 1308), fill=DIM_LINE, width=1)
    brand = ROOT / "android/app/src/main/res/drawable-xxxhdpi/ic_brand_logo.png"
    lg = Image.open(brand).convert("RGBA").resize((42, 42), Image.LANCZOS)
    img.alpha_composite(lg, (62, 1325))
    draw = ImageDraw.Draw(img, "RGBA")
    draw.text((116, 1326), "直连本机  ·  悬浮声控  ·  传统模式  ·  五款小游戏", font=font(19, bold=True), fill=TEXT)
    draw.text((116, 1360), "仅限成年人使用  ·  非官方社区实现  ·  与 FUNF 无关", font=font(15), fill=FAINT)
    draw.text((1016, 1326), "v1.1.3", font=font(23, bold=True, latin=True), fill=ACCENT, anchor="ra")
    draw.text((1016, 1360), "Android 10+", font=font(15, latin=True), fill=FAINT, anchor="ra")
    return draw


def poster_sound():
    img = background(0)
    draw = ImageDraw.Draw(img, "RGBA")
    kicker = "SOUND CONTROL   /   声控"
    headline = "让声音\n有迹可循"
    subtitle = "系统音频或麦克风采集，把音乐变成三路真实律动。\n响度、频率自由组合，悬浮控制窗随时掌握节奏。"
    draw, sy = header(img, draw, 1, kicker, headline, subtitle)

    # 主视觉：声控映射参数截图（新 logo/导航版本）
    draw = paste_round_photo(
        img, draw, DOCS / "android-v113-sound-mapping.png",
        crop=(530, 270, 1470, 792), size=(900, 500), pos=(90, 520), radius=30,
    )
    cards = [
        ("01", "双音源采集", "系统音频 / 麦克风兜底\nAndroid 10+ 可用", ACCENT),
        ("02", "三种驱动方式", "响度 + 频率 / 仅响度 / 仅频率\n灵敏度可调", PURPLE),
        ("03", "悬浮控制窗", "三路实时输出 / 全部停止\n切到后台也能掌控", MINT),
    ]
    feature_cards(img, draw, cards, top=1040, height=176)
    draw = ImageDraw.Draw(img, "RGBA")
    footer(img, draw)
    return img


def poster_traditional():
    img = background(1)
    draw = ImageDraw.Draw(img, "RGBA")
    kicker = "TRADITIONAL MODE   /   传统模式"
    headline = "经典节拍\n一手掌握"
    subtitle = "自定义强度与频率，或从 40 个手册预设中点选。\n点击即开始，再次点击结束，切换预设自动归零。"
    draw, sy = header(img, draw, 2, kicker, headline, subtitle)

    # 双卡：左自定义，右预设
    draw = paste_round_photo(
        img, draw, DOCS / "android-traditional-custom.png",
        crop=(530, 30, 1470, 949), size=(440, 430), pos=(72, 520), radius=28,
        border=(255, 127, 168, 120),
    )
    draw = paste_round_photo(
        img, draw, DOCS / "android-traditional-presets-clean.png",
        crop=(530, 20, 1470, 939), size=(440, 430), pos=(548, 520), radius=28,
        border=(177, 140, 255, 120),
    )
    cards = [
        ("01", "自定义模式", "吮吸 / 震动 / 电击强度\n吮吸 / 震动频率，电流无频率", ACCENT),
        ("02", "40 个手册预设", "每行 4 个正方形按钮\n点击开始 · 再点结束 · 切换即换", PURPLE),
        ("03", "安全自动归零", "离页 / 退后台 / 断链 / 开始采集\n立即停止并三路归零", MINT),
    ]
    feature_cards(img, draw, cards, top=1040, height=176)
    draw = ImageDraw.Draw(img, "RGBA")
    footer(img, draw)
    return img


def poster_games():
    img = background(2)
    draw = ImageDraw.Draw(img, "RGBA")
    kicker = "MINI GAMES   /   小游戏"
    headline = "把互动\n玩成一场游戏"
    subtitle = "五款小游戏，把每一次得分、连击与失误，\n都变成三路真实反馈；直连本机即可开玩。"
    draw, sy = header(img, draw, 3, kicker, headline, subtitle)

    draw = paste_round_photo(
        img, draw, DOCS / "android-v113-games.png",
        crop=(530, 320, 1470, 842), size=(900, 500), pos=(90, 520), radius=30,
        border=(255, 180, 94, 130),
    )
    cards = [
        ("01", "五款小游戏", "打地鼠 · 贪吃蛇 · 消消乐\n扑翅 · 跳一跳", AMBER),
        ("02", "规则驱动输出", "得分 / 连击 / 失误\n实时联动吮吸、震动与电流", ACCENT),
        ("03", "安全互斥", "仅支持直连本机\n离页 / 退后台立即停止并归零", MINT),
    ]
    feature_cards(img, draw, cards, top=1040, height=176)
    draw = ImageDraw.Draw(img, "RGBA")
    footer(img, draw)
    return img


def main():
    pages = [
        ("01-sound-control.png", poster_sound()),
        ("02-traditional-mode.png", poster_traditional()),
        ("03-mini-games.png", poster_games()),
    ]
    for name, img in pages:
        img.convert("RGB").save(OUT / name, optimize=True)
        print("wrote", OUT / name, img.size)
    # 三页合订 PDF
    rgb_pages = [img.convert("RGB") for _, img in pages]
    rgb_pages[0].save(
        OUT / "BoboBei-Console-v1.1.3-feature-posters.pdf",
        save_all=True, append_images=rgb_pages[1:], resolution=150.0,
    )
    print("wrote", OUT / "BoboBei-Console-v1.1.3-feature-posters.pdf")


if __name__ == "__main__":
    main()

"""Draw reproducible, original editorial covers for the demo community."""

import hashlib
import io
import json
import math
import re
from pathlib import Path
from PIL import Image, ImageDraw, ImageFont


def _digest(value):
    return hashlib.sha256(
        json.dumps(value, ensure_ascii=False, sort_keys=True).encode()
    ).hexdigest()


def render_cover(post):
    """Draw an original editorial cover; the motif follows the article's topic."""
    title = post["title"]
    topics = " ".join([title, *post["tags"]]).lower()
    palettes = [
        (
            ("数据库", "缓存", "kafka", "redis", "java", "接口", "后端", "系统"),
            "mesh",
            "#12343C",
            "#99E8CF",
        ),
        (
            ("摄影", "拍照", "镜头", "相机", "设计", "电影", "构图"),
            "aperture",
            "#412B55",
            "#E0ACFF",
        ),
        (
            ("跑步", "路线", "徒步", "旅行", "运动", "骑行", "自然"),
            "trail",
            "#253D2C",
            "#D4EC8C",
        ),
        (
            ("论文", "实验", "模型", "数据", "算法", "ai", "指标", "统计"),
            "graph",
            "#233A5C",
            "#98CCFE",
        ),
    ]
    motif, background, accent = "book", "#613D31", "#FAD49B"
    for keywords, shape, bg, fg in palettes:
        if any(key in topics for key in keywords):
            motif, background, accent = shape, bg, fg
            break
    seed = int(_digest(post["slug"])[:8], 16)
    image = Image.new("RGB", (800, 460), background)
    draw = ImageDraw.Draw(image)
    ink = "#FCF7ED"
    if motif == "mesh":
        points = [(525, 142), (678, 85), (732, 225), (585, 288), (680, 344), (630, 191)]
        for a, b in [
            (0, 1),
            (0, 3),
            (1, 2),
            (2, 4),
            (3, 4),
            (0, 5),
            (1, 5),
            (2, 5),
            (3, 5),
        ]:
            draw.line([points[a], points[b]], fill=accent, width=4)
        for x, y in points:
            draw.ellipse((x - 9, y - 9, x + 9, y + 9), fill=ink)
    elif motif == "aperture":
        draw.rounded_rectangle((510, 106, 752, 301), radius=32, outline=accent, width=5)
        for radius in (72, 55, 23):
            draw.ellipse(
                (630 - radius, 203 - radius, 630 + radius, 203 + radius),
                outline=ink,
                width=4,
            )
    elif motif in ("trail", "graph"):
        for n in range(3):
            points = [
                (
                    x,
                    round(
                        210
                        + 25 * n
                        + (45 + 8 * n) * math.sin(x / (29 + 3 * n) + seed % 7)
                    ),
                )
                for x in range(507, 756)
            ]
            draw.line(points, fill=ink if n == 1 else accent, width=4)
    else:
        draw.line(
            [
                (512, 119),
                (624, 154),
                (742, 114),
                (742, 269),
                (624, 305),
                (512, 271),
                (512, 119),
            ],
            fill=accent,
            width=5,
        )
        draw.line([(624, 154), (624, 305)], fill=accent, width=4)
        for dy in (46, 71, 96):
            draw.line([(530, 118 + dy), (602, 140 + dy)], fill=ink, width=3)
    draw.line([(44, 60), (123 + seed % 70, 60)], fill=accent, width=5)
    fonts = [
        "/System/Library/Fonts/Hiragino Sans GB.ttc",
        "/System/Library/Fonts/STHeiti Medium.ttc",
        "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc",
        "C:/Windows/Fonts/msyh.ttc",
    ]
    font_path = next((f for f in fonts if Path(f).is_file()), None)
    heading = (
        ImageFont.truetype(font_path, 39)
        if font_path
        else ImageFont.load_default(size=37)
    )
    small = (
        ImageFont.truetype(font_path, 21)
        if font_path
        else ImageFont.load_default(size=21)
    )
    caption = (
        title
        if font_path
        else re.sub(r"[^A-Za-z0-9 ]", " ", post["slug"]).strip() or "FIELD NOTES"
    )
    lines, line = [], ""
    for character in caption:
        if line and draw.textlength(line + character, font=heading) > 421:
            lines.append(line)
            line = ""
        line += character
    lines.append(line)
    if len(lines) > 4:
        lines = lines[:4]
        lines[-1] = lines[-1].rstrip()[:-1] + ("…" if font_path else ".")
    for i, line in enumerate(lines):
        draw.text((44, 112 + 53 * i), line, font=heading, fill=ink)
    label = "  ·  ".join(post["tags"][:3]) if font_path else "ZHIGUANG"
    while label and draw.textlength(label, font=small) > 710:
        label = label[:-1]
    draw.text((44, 385), label, font=small, fill=accent)
    out = io.BytesIO()
    image.save(out, format="JPEG", quality=85, optimize=True)
    return out.getvalue()

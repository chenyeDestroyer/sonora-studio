"""Typeset confirmed wording in a contrast-safe caption panel on a generated image."""
import os
from pathlib import Path
from PIL import Image, ImageDraw, ImageFont


def typeset(image, title, details):
    width, height = image.size
    font_path = os.getenv("SONORA_POSTER_FONT") or str(Path(os.getenv("WINDIR", "C:/Windows")) / "Fonts/msyh.ttc")
    margin = width // 20
    overlay = Image.new("RGBA", image.size)
    draw = ImageDraw.Draw(overlay)
    # Some model drafts echo the headline as their first line of details.
    title = " ".join(title.split())
    details = "\n".join(line.strip() for line in details.splitlines()
                        if line.strip() and line.strip() != title)

    def wrap(text, font):
        lines = []
        for paragraph in text.splitlines():
            line = ""
            for char in paragraph:
                if line and draw.textlength(line + char, font=font) > width - 2 * margin:
                    lines.append(line)
                    line = ""
                line += char
            lines.append(line)
        return lines

    for size in range(width // 11, 10, -1):
        heading = ImageFont.truetype(font_path, size)
        body = ImageFont.truetype(font_path, max(13, size // 2))
        rows = [(s, heading) for s in wrap(title, heading)] + [(s, body) for s in wrap(details, body)]
        panel = 2 * margin + sum(sum(f.getmetrics()) + 2 for _, f in rows)
        if panel <= height * 0.49:
            break
    else:
        raise ValueError("Poster copy exceeds the printable caption area")
    draw.rectangle((0, 0, width, panel), fill=(24, 25, 27, 229))
    y = margin
    for line, font in rows:
        draw.text((margin, y), line, font=font, fill="#fff7e9", anchor="lt")
        y += sum(font.getmetrics()) + 2
    return Image.alpha_composite(image.convert("RGBA"), overlay).convert("RGB")

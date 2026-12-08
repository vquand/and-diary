#!/usr/bin/env python3
"""Cut assets/hanzi/rare_han.ttf: glyphs for the rare characters that parts.txt.gz quotes.

Wiktionary's glyph origins name old and rare forms (𡢗, 㚔) that Android's Noto CJK cannot draw.
HanziPracticeDialog draws those, and only those, with this font.

Usage (run after tools/import_hanzi_parts.py; needs fontTools):
    curl -LO https://kamichikoichi.github.io/jigmo/Jigmo-20250912.zip && unzip Jigmo-20250912.zip -d jigmo
    python3 tools/subset_hanzi_font.py jigmo

Jigmo (GlyphWiki glyphs) is CC0; see assets/hanzi/PARTS_LICENSE.txt.
"""

import gzip
import sys
from pathlib import Path

from fontTools import subset
from fontTools.merge import Merger
from fontTools.ttLib import TTFont

ROOT = Path(__file__).resolve().parent.parent
PARTS = ROOT / "assets" / "hanzi" / "parts.txt.gz"
OUT = ROOT / "assets" / "hanzi" / "rare_han.ttf"


def rare(o: int) -> bool:
    # Everything Han outside the basic URO block, which every Android CJK font covers.
    return 0x2E80 <= o <= 0x2FDF or 0x31C0 <= o <= 0x31EF or 0x3400 <= o <= 0x4DBF or 0xF900 <= o <= 0xFAFF or o >= 0x20000


def main(jigmo: Path) -> None:
    with gzip.open(PARTS, "rt", encoding="utf-8") as src:
        wanted = sorted({ord(c) for c in src.read() if rare(ord(c))})
    pieces = []
    for name in ("Jigmo.ttf", "Jigmo2.ttf", "Jigmo3.ttf"):
        font = TTFont(jigmo / name)
        have = [cp for cp in wanted if cp in font.getBestCmap()]
        if not have:
            continue
        options = subset.Options()
        options.layout_features = []
        options.name_IDs = [0, 1, 2]
        sub = subset.Subsetter(options)
        sub.populate(unicodes=have)
        sub.subset(font)
        path = OUT.with_suffix(f".{name}")
        font.save(path)
        pieces.append(path)
    merged = Merger().merge([str(p) for p in pieces]) if len(pieces) > 1 else TTFont(pieces[0])
    merged.save(OUT)
    for p in pieces:
        p.unlink()
    missing = len(wanted) - len(set(wanted) & set(TTFont(OUT).getBestCmap()))
    print(f"{len(wanted)} characters ({missing} without a glyph) -> {OUT} ({OUT.stat().st_size // 1024} KB)")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    main(Path(sys.argv[1]))

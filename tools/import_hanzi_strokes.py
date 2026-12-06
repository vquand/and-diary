#!/usr/bin/env python3
"""Pack Make Me a Hanzi stroke medians into assets/hanzi/strokes.txt.gz.

Usage:
    curl -LO https://raw.githubusercontent.com/skishore/makemeahanzi/master/graphics.txt
    python3 tools/import_hanzi_strokes.py graphics.txt

Output: one line per character, `char<TAB>stroke|stroke|...`, each stroke
`x,y x,y ...` in the 0-100 box with y pointing down (the words.json convention).
graphics.txt is under the Arphic Public License; see assets/hanzi/STROKES_LICENSE.txt.
"""

import gzip
import json
import sys
from pathlib import Path

OUT = Path(__file__).resolve().parent.parent / "assets" / "hanzi" / "strokes.txt.gz"


def to_box(x: float, y: float) -> str:
    # Make Me a Hanzi: 1024 box, y up, baseline at 900.
    return f"{round(x / 10.24)},{round((900 - y) / 10.24)}"


def main(graphics: Path) -> None:
    lines = []
    with graphics.open(encoding="utf-8") as src:
        for raw in src:
            entry = json.loads(raw)
            strokes = "|".join(" ".join(to_box(x, y) for x, y in median) for median in entry["medians"])
            lines.append(f"{entry['character']}\t{strokes}")
    payload = ("\n".join(lines) + "\n").encode("utf-8")
    OUT.write_bytes(gzip.compress(payload, compresslevel=9, mtime=0))
    print(f"{len(lines)} characters -> {OUT} ({OUT.stat().st_size // 1024} KB)")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    main(Path(sys.argv[1]))

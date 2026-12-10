#!/usr/bin/env python3
"""Pack simplified <-> traditional conversion tables into assets/hanzi/convert.txt.gz.

Usage:
    for f in STCharacters STPhrases TSCharacters TSPhrases; do
        curl -LO https://raw.githubusercontent.com/BYVoid/OpenCC/master/data/dictionary/$f.txt
    done
    python3 tools/import_opencc.py .

Output: one line per entry, `dir<TAB>from<TAB>to`, where dir is `s` (simplified to traditional)
or `t` (traditional to simplified). Characters take OpenCC's first candidate. Upper case `S`/`T`
marks a character that is also valid in the target script (后 -> 後, but 后 is "queen" in
traditional too), so text already in that script keeps it. A phrase is kept
only when character-by-character conversion gets it wrong (头发 -> 頭髮, not 頭發). Every entry
maps one character to one character, so saved song ink keeps its line and column.
License: OpenCC is Apache 2.0; see assets/hanzi/CONVERT_LICENSE.txt.
"""

import gzip
import sys
from pathlib import Path

OUT = Path(__file__).resolve().parent.parent / "assets" / "hanzi" / "convert.txt.gz"


def read(path: Path) -> dict[str, list[str]]:
    out = {}
    for line in path.open(encoding="utf-8"):
        if line.startswith("#") or "\t" not in line:
            continue
        key, values = line.rstrip("\n").split("\t", 1)
        candidates = values.split(" ")
        value = candidates[0]
        # BMP only: the app walks lyrics by UTF-16 char.
        if len(key) == len(value) and all(ord(c) < 0x10000 for c in key + value):
            out[key] = candidates
    return out


def main(src: Path) -> None:
    lines = []
    for direction, prefix in (("s", "ST"), ("t", "TS")):
        candidates = {k: v for k, v in read(src / f"{prefix}Characters.txt").items() if len(k) == 1 and k != v[0]}
        chars = {k: v[0] for k, v in candidates.items()}
        phrases = {k: v[0] for k, v in read(src / f"{prefix}Phrases.txt").items()}
        lines += [f"{direction.upper() if k in v else direction}\t{k}\t{v[0]}" for k, v in sorted(candidates.items())]
        lines += [
            f"{direction}\t{k}\t{v}"
            for k, v in sorted(phrases.items())
            if len(k) > 1 and "".join(chars.get(c, c) for c in k) != v
        ]
    OUT.write_bytes(gzip.compress(("\n".join(lines) + "\n").encode("utf-8"), compresslevel=9, mtime=0))
    print(f"{len(lines)} entries -> {OUT} ({OUT.stat().st_size // 1024} KB)")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    main(Path(sys.argv[1]))

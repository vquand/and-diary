#!/usr/bin/env python3
"""Pack per-character Hán-Việt readings and English meanings into assets/hanzi/info.txt.gz.

Usage:
    curl -LO https://raw.githubusercontent.com/ph0ngp/hanviet-pinyin-wordlist/master/hanviet.csv
    curl -LO https://www.unicode.org/Public/UCD/latest/ucd/Unihan.zip && unzip Unihan.zip -d unihan
    python3 tools/import_hanzi_info.py hanviet.csv unihan

Output: one line per character that has stroke data, `char<TAB>readings<TAB>meaning`, where
readings is `pinyin=hv,hv;pinyin=hv` (pinyin with tone marks). hanviet.csv lists traditional
characters only, so a simplified character also takes the readings of its traditional variants.
Licenses: hanviet.csv is MIT, Unihan is Unicode License v3; see assets/hanzi/INFO_LICENSE.txt.
"""

import ast
import csv
import gzip
import sys
from collections import defaultdict
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from import_pinyin import tone_mark  # noqa: E402

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "assets" / "hanzi" / "info.txt.gz"
STROKES = ROOT / "assets" / "hanzi" / "strokes.txt.gz"


def unihan_fields(path: Path, keys: set[str]) -> dict[str, dict[str, str]]:
    out: dict[str, dict[str, str]] = defaultdict(dict)
    for line in path.open(encoding="utf-8"):
        if line.startswith("#") or not line.strip():
            continue
        cp, key, value = line.rstrip("\n").split("\t", 2)
        if key in keys:
            out[chr(int(cp[2:], 16))][key] = value
    return out


def main(hanviet_csv: Path, unihan_dir: Path) -> None:
    readings: dict[str, dict[str, list[str]]] = defaultdict(lambda: defaultdict(list))
    with hanviet_csv.open(encoding="utf-8") as src:
        for row in csv.DictReader(src):
            pinyin = tone_mark(row["pinyin"]) or row["pinyin"]
            for hv in ast.literal_eval(row["hanviet"]):
                if hv not in readings[row["char"]][pinyin]:
                    readings[row["char"]][pinyin].append(hv)

    meanings = unihan_fields(unihan_dir / "Unihan_Readings.txt", {"kDefinition"})
    variants = unihan_fields(unihan_dir / "Unihan_Variants.txt", {"kTraditionalVariant"})
    with gzip.open(STROKES, "rt", encoding="utf-8") as src:
        chars = [line.split("\t", 1)[0] for line in src]

    lines = []
    for char in chars:
        # A simplified character often has a rare reading of its own (万 mò) and its common one
        # only through its traditional form (萬 wàn), so both are merged, traditional first.
        own: dict[str, list[str]] = defaultdict(list)
        sources = [chr(int(cp[2:], 16)) for cp in variants.get(char, {}).get("kTraditionalVariant", "").split()]
        for source in [c for c in sources if c != char] + [char]:
            for pinyin, hvs in readings.get(source, {}).items():
                own[pinyin] += [hv for hv in hvs if hv not in own[pinyin]]
        packed = ";".join(f"{p}={','.join(hvs)}" for p, hvs in own.items())
        meaning = meanings.get(char, {}).get("kDefinition", "").replace("\t", " ")
        if packed or meaning:
            lines.append(f"{char}\t{packed}\t{meaning}")
    OUT.write_bytes(gzip.compress(("\n".join(lines) + "\n").encode("utf-8"), compresslevel=9, mtime=0))
    print(f"{len(lines)} characters -> {OUT} ({OUT.stat().st_size // 1024} KB)")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        raise SystemExit(__doc__)
    main(Path(sys.argv[1]), Path(sys.argv[2]))

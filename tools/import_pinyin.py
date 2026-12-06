#!/usr/bin/env python3
"""Pack word and character pinyin into assets/hanzi/pinyin.txt.gz.

Usage:
    curl -LO https://www.mdbg.net/chinese/export/cedict/cedict_1_0_ts_utf-8_mdbg.zip && unzip cedict_1_0_ts_utf-8_mdbg.zip
    curl -LO https://www.unicode.org/Public/UCD/latest/ucd/Unihan.zip && unzip Unihan.zip -d unihan
    python3 tools/import_pinyin.py cedict_ts.u8 unihan

Output: one line per headword (1-4 Han characters, simplified and traditional),
`word<TAB>syl syl ...` with tone marks. The app matches the longest word first, so
polyphones in known words (银行 háng) get their reading in context. A lone character
uses Unihan's kMandarin (customary reading first) unless CHAR_OVERRIDES says otherwise.
Licenses: CC-CEDICT is CC BY-SA 4.0, Unihan is Unicode License v3; see assets/hanzi/PINYIN_LICENSE.txt.
"""

import gzip
import re
import sys
from pathlib import Path

OUT = Path(__file__).resolve().parent.parent / "assets" / "hanzi" / "pinyin.txt.gz"
STROKES = OUT.with_name("strokes.txt.gz")

# Lone-character readings where Unihan's first reading is the rarer one in song lyrics.
CHAR_OVERRIDES = {
    "长": "cháng", "長": "cháng",
    "只": "zhǐ", "隻": "zhī",
    "曲": "qǔ",
    "地": "dì",
    "谁": "shéi", "誰": "shéi",
}

MARKS = {"a": "āáǎà", "e": "ēéěè", "i": "īíǐì", "o": "ōóǒò", "u": "ūúǔù", "ü": "ǖǘǚǜ"}


def tone_mark(syllable: str) -> str | None:
    m = re.fullmatch(r"([a-zü]+)([1-5])", syllable.lower().replace("u:", "ü"))
    if not m:
        return None
    base, tone = m.group(1), int(m.group(2))
    if tone == 5:
        return base
    # Standard placement: a or e first, then the o of "ou", else the last vowel.
    for v in ("a", "e"):
        if v in base:
            return base.replace(v, MARKS[v][tone - 1], 1)
    if "ou" in base:
        return base.replace("o", MARKS["o"][tone - 1], 1)
    for i in range(len(base) - 1, -1, -1):
        if base[i] in MARKS:
            return base[:i] + MARKS[base[i]][tone - 1] + base[i + 1:]
    return None


def is_han(word: str) -> bool:
    return all("㐀" <= c <= "鿿" or "豈" <= c <= "﫿" for c in word)


def main(cedict: Path, unihan: Path) -> None:
    words: dict[str, tuple[str, bool]] = {}
    line_re = re.compile(r"(\S+) (\S+) \[([^\]]+)\] /(.*)/")
    for line in cedict.open(encoding="utf-8"):
        if line.startswith("#"):
            continue
        m = line_re.match(line)
        if not m:
            continue
        trad, simp, pinyin, defs = m.groups()
        syllables = [tone_mark(s) for s in pinyin.split()]
        if None in syllables:
            continue
        # Surname, proper-noun, and variant entries lose to an ordinary reading of the same word.
        weak = pinyin[:1].isupper() or "surname" in defs.split("/")[0] or "variant of" in defs
        for word in {trad, simp}:
            if len(word) > 4 or len(word) != len(syllables) or not is_han(word):
                continue
            current = words.get(word)
            if current is None or (current[1] and not weak):
                words[word] = (" ".join(syllables), weak)

    # Only characters the app can draw; Unihan lists tens of thousands more.
    with gzip.open(STROKES, "rt", encoding="utf-8") as src:
        drawable = {line.split("\t", 1)[0] for line in src}
    for line in (unihan / "Unihan_Readings.txt").open(encoding="utf-8"):
        cp, key, value = (line.rstrip("\n").split("\t", 2) + ["", ""])[:3]
        if key == "kMandarin" and cp.startswith("U+"):
            char = chr(int(cp[2:], 16))
            if char in drawable:
                words[char] = (value.split()[0], False)
    for char, reading in CHAR_OVERRIDES.items():
        words[char] = (reading, False)

    payload = "".join(f"{w}\t{p}\n" for w, (p, _) in sorted(words.items())).encode("utf-8")
    OUT.write_bytes(gzip.compress(payload, compresslevel=9, mtime=0))
    print(f"{len(words)} headwords -> {OUT} ({OUT.stat().st_size // 1024} KB)")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        raise SystemExit(__doc__)
    main(Path(sys.argv[1]), Path(sys.argv[2]))

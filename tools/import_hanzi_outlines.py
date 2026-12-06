#!/usr/bin/env python3
"""Pack Make Me a Hanzi stroke outlines into assets/hanzi/outlines.bin.gz.

Usage:
    curl -LO https://raw.githubusercontent.com/skishore/makemeahanzi/master/graphics.txt
    python3 tools/import_hanzi_outlines.py graphics.txt

Binary, per character: u8 UTF-8 length, the character, u8 stroke count, then per stroke
u16 (big-endian) byte length and the stroke's path. A path is a run of commands, each an
ASCII letter (M L Q C Z) followed by its points. The first point of a stroke is absolute
(u8 x, u8 y); later points are signed i8 deltas from the previous one in -127..127, and the
byte pair (-128, any) escapes to an absolute u8 x, u8 y for a long jump. Coordinates are the
1024 font box divided by 4 with y up: box x = 4*qx/10.24, box y = (1024 - 4*qy)/10.24 in the
0-100, y-down box that strokes.txt.gz uses. Same Arphic Public License as strokes.txt.gz.
"""

import gzip
import json
import re
import struct
import sys
from pathlib import Path

OUT = Path(__file__).resolve().parent.parent / "assets" / "hanzi" / "outlines.bin.gz"
ARGS = {"M": 2, "L": 2, "Q": 4, "C": 6, "Z": 0}


def quantize(x: float, y: float) -> tuple[int, int]:
    # graphics.txt y runs from about -124 to 900; shifting by 124 keeps it in 0-1023.
    return min(255, max(0, round(x / 4))), min(255, max(0, round((y + 124) / 4)))


def encode(path: str) -> bytes:
    tokens = re.findall(r"[A-Za-z]|-?\d+(?:\.\d+)?", path)
    out = bytearray()
    prev = None
    i = 0
    while i < len(tokens):
        cmd = tokens[i]
        i += 1
        out.append(ord(cmd))
        for k in range(0, ARGS[cmd], 2):
            x, y = quantize(float(tokens[i + k]), float(tokens[i + k + 1]))
            if prev is None:
                out += bytes([x, y])
            else:
                dx, dy = x - prev[0], y - prev[1]
                if -127 <= dx <= 127 and -127 <= dy <= 127:
                    out += struct.pack("bb", dx, dy)
                else:
                    out += struct.pack("bb", -128, 0) + bytes([x, y])
            prev = (x, y)
        i += ARGS[cmd]
    return bytes(out)


def main(graphics: Path) -> None:
    out = bytearray()
    count = 0
    for line in graphics.open(encoding="utf-8"):
        entry = json.loads(line)
        char = entry["character"].encode("utf-8")
        out += bytes([len(char)]) + char + bytes([len(entry["strokes"])])
        for stroke in entry["strokes"]:
            data = encode(stroke)
            out += struct.pack(">H", len(data)) + data
        count += 1
    OUT.write_bytes(gzip.compress(bytes(out), compresslevel=9, mtime=0))
    print(f"{count} characters -> {OUT} ({OUT.stat().st_size // 1024} KB)")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    main(Path(sys.argv[1]))

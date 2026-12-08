#!/usr/bin/env python3
"""Collect each character's Wiktionary "Glyph origin" into a small kaikki-style JSONL for import_hanzi_parts.py.

kaikki.org's extract merges the glyph origin into etymology_text only on pages with a single etymology.
On pages with numbered etymologies (已: "Etymology 1", "Etymology 2") it keeps the spoken-word etymologies
and drops the glyph origin, so those pages are read from Wiktionary's rendered HTML instead.

Usage (needs beautifulsoup4):
    curl -LO https://kaikki.org/dictionary/Chinese/kaikki.org-dictionary-Chinese.jsonl
    python3 tools/fetch_wiktionary_glyphs.py kaikki.org-dictionary-Chinese.jsonl dictionary.txt CVDICT.u8 \\
        glyphs.jsonl [html-cache-dir]
    then pass glyphs.jsonl to import_hanzi_parts.py in place of the kaikki file.

Output records: {"word", "etymology_text", "senses"}; etymology_text is the glyph origin only, paragraphs
on separate lines and list items starting "* ". Wiktionary text is CC BY-SA.
"""

import json
import re
import sys
import time
import urllib.parse
import urllib.request
from pathlib import Path

from bs4 import BeautifulSoup

API = "https://en.wiktionary.org/api/rest_v1/page/html/"
HEADERS = {"User-Agent": "hanzi-glyph-origin-fetch/1.0 (offline dictionary build)"}


def fetch(char: str, cache: Path) -> str | None:
    """The page's HTML ("" when Wiktionary has no page), or None when it could not be read."""
    path = cache / f"{ord(char):X}.html"
    if path.exists():
        return path.read_text(encoding="utf-8")
    for attempt in range(10):
        try:
            with urllib.request.urlopen(urllib.request.Request(API + urllib.parse.quote(char), headers=HEADERS), timeout=30) as r:
                html = r.read().decode("utf-8")
            break
        except urllib.error.HTTPError as e:
            if e.code == 404:
                html = ""
                break
            # Wiktionary answers 429 with Retry-After when asked too fast.
            time.sleep(float(e.headers.get("Retry-After") or 2 ** attempt) + 1)
        except OSError:
            time.sleep(2 ** min(attempt, 5))
    else:
        print(f"gave up on {char}", file=sys.stderr)
        return None
    path.write_text(html, encoding="utf-8")
    time.sleep(1.0)
    return html


def glyph_origin(html: str) -> str:
    soup = BeautifulSoup(html, "html.parser")
    chinese = next((h for h in soup.find_all("h2") if h.get_text(strip=True) == "Chinese"), None)
    section = chinese and chinese.find_parent("section")
    heading = section and next((h for h in section.find_all("h3") if h.get_text(strip=True) == "Glyph origin"), None)
    if not heading:
        return ""
    for junk in heading.find_parent("section").find_all(["sup", "style", "table", "figure", "img"]):
        junk.decompose()
    # Sister-project boxes ("天 (Chinese) Wikipedia") and other print-hidden asides are not the origin.
    for junk in heading.find_parent("section").select(".noprint, .sister-project, .interproject-box"):
        junk.decompose()
    lines = []
    for node in heading.find_parent("section").find_all(["p", "li"]):
        if node.find_parent("li") or node.find_parent("table"):
            continue  # nested lists repeat their parent's text
        text = re.sub(r"\s+", " ", node.get_text(" ")).strip()
        text = re.sub(r"\s+([,.;:)”])", r"\1", text).replace("( ", "(")
        text = re.sub(r",“\s*", ", “", re.sub(r"“\s+", "“", text))
        if text:
            lines.append(("* " if node.name == "li" else "") + text)
    return "\n".join(lines)


def main(kaikki: Path, dictionary: Path, cvdict: Path, out: Path, cache: Path) -> None:
    chars = {json.loads(l)["character"] for l in dictionary.open(encoding="utf-8")}
    traditional = {}
    for line in cvdict.open(encoding="utf-8"):
        m = re.match(r"(\S) (\S) \[", line)
        if m and m.group(1) != m.group(2):
            traditional.setdefault(m.group(2), m.group(1))
    wanted = chars | {traditional[c] for c in chars if c in traditional}
    wanted |= {c for l in dictionary.open(encoding="utf-8") for c in json.loads(l)["decomposition"]}

    single: dict[str, str] = {}
    senses: dict[str, list] = {}
    for line in kaikki.open(encoding="utf-8"):
        record = json.loads(line)
        word = record.get("word", "")
        if word not in wanted:
            continue
        senses.setdefault(word, record.get("senses") or [])
        if record.get("etymology_number") is None and record.get("etymology_text"):
            single.setdefault(word, record["etymology_text"])
    need = sorted(wanted - single.keys())
    print(f"{len(single)} origins from the extract, fetching {len(need)} pages", flush=True)
    cache.mkdir(parents=True, exist_ok=True)
    fetched = {}
    for i, char in enumerate(need):
        html = fetch(char, cache)
        fetched[char] = glyph_origin(html) if html else ""
        if i % 200 == 0:
            print(f"{i}/{len(need)} pages", flush=True)
    with out.open("w", encoding="utf-8") as dst:
        for word in sorted(wanted):
            text = single.get(word) or fetched.get(word, "")
            if text or senses.get(word):
                dst.write(json.dumps({"word": word, "etymology_text": text, "senses": senses.get(word, [])[:1]}, ensure_ascii=False) + "\n")
    print(f"{sum(1 for t in fetched.values() if t)} glyph origins read from pages -> {out}")


if __name__ == "__main__":
    if len(sys.argv) not in (5, 6):
        raise SystemExit(__doc__)
    args = list(map(Path, sys.argv[1:]))
    main(*args[:4], args[4] if len(args) == 5 else Path("wiktionary-html"))

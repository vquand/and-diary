#!/usr/bin/env python3
"""Pack character components, their meanings and each character's origin into assets/hanzi/parts.txt.gz.

Usage (run after tools/import_hanzi_info.py, whose info.txt.gz gives Hán-Việt and English glosses):
    curl -LO https://raw.githubusercontent.com/skishore/makemeahanzi/master/dictionary.txt
    curl -LO https://kaikki.org/dictionary/Chinese/kaikki.org-dictionary-Chinese.jsonl
    curl -LO https://www.unicode.org/Public/UCD/latest/ucd/CJKRadicals.txt
    curl -LO https://www.unicode.org/Public/UCD/latest/ucd/UnicodeData.txt
    curl -L -o khanghi.wiki 'https://vi.wikipedia.org/w/index.php?title=B%E1%BB%99_th%E1%BB%A7_Khang_Hi&action=raw'
    curl -LO https://raw.githubusercontent.com/ph0ngp/CVDICT/master/CVDICT.u8
    curl -LO https://raw.githubusercontent.com/ph0ngp/hanviet-pinyin-wordlist/master/hanviet.csv
    curl -LO https://www.unicode.org/Public/UCD/latest/ucd/Unihan.zip && unzip Unihan.zip -d unihan
    python3 tools/import_hanzi_parts.py dictionary.txt kaikki.org-dictionary-Chinese.jsonl \\
        CJKRadicals.txt UnicodeData.txt khanghi.wiki CVDICT.u8 hanviet.csv unihan [vi.jsonl]

vi.jsonl (tools/data/hanzi_vi.jsonl.gz, from tools/translate_hanzi_texts.py) maps each English text the
popup shows (origin, hint, a component's English-only meaning) to Vietnamese. Texts it lacks stay English
and are listed in vi.jsonl.missing.jsonl, ready for the translator.

Sources:
- Make Me a Hanzi dictionary.txt (Arphic PL): the split into components, which strokes draw each one,
  the sound/meaning roles, and a short hint used when Wiktionary has nothing.
- English Wiktionary glyph origins through kaikki.org / wiktextract (CC BY-SA): the "why".
- The 214 Kangxi radicals: Unicode CJKRadicals.txt and names (Unicode License), with Vietnamese names
  and meanings from vi.wikipedia "Bộ thủ Khang Hi" (CC BY-SA).
- hanviet.csv and Unihan (as in tools/import_hanzi_info.py): Hán-Việt and English for components
  info.txt.gz lacks, since it only lists characters with stroke data (冄 in 那).
- CVDICT (CC BY-SA): Vietnamese meanings of components that are not radicals, and simplified to
  traditional pairs so a simplified character can show its traditional form's origin.

Output, one line per character, tab-separated:

    char  type  semantic  phonetic  hint  origin  part  part ...

type is pictophonetic, ideographic, pictographic or empty. Each part is
`component|hanviet|meaning|stroke,stroke,...|role` (hanviet is the pinyin in brackets when no Hán-Việt is known;
role is m when the part gives the meaning, s the sound, ms both, empty when no source says), the strokes being indices into the character's
strokes in strokes.txt / outlines.bin (empty when the source does not say). Nested decompositions
are flattened to their leaves.
"""

import ast
import csv
import gzip
import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "assets" / "hanzi" / "parts.txt.gz"
INFO = ROOT / "assets" / "hanzi" / "info.txt.gz"

# Component forms the radical tables miss: look them up as the full character.
RADICAL_FORMS = {
    "訁": "言", "㣺": "心", "糹": "糸", "釒": "金", "飠": "食", "⺾": "艸", "龵": "手", "𠆢": "人",
    "⺈": "刀", "⺼": "肉", "𧾷": "足", "罒": "网",
}
OPERATORS = {"⿰": 2, "⿱": 2, "⿴": 2, "⿵": 2, "⿶": 2, "⿷": 2, "⿸": 2, "⿹": 2, "⿺": 2, "⿻": 2, "⿲": 3, "⿳": 3}
# First paragraphs about the spoken word, not the written form.
NOT_GLYPH = ("From Proto", "Borrowing", "Borrowed", "Cognate", "Related to", "Compare", "Etymology", "Probably from", "Possibly from")
MAX_ORIGIN = 480


def is_han(c: str) -> bool:
    o = ord(c)
    return 0x2E80 <= o <= 0x2FDF or 0x3400 <= o <= 0x9FFF or 0xF900 <= o <= 0xFAFF or o >= 0x20000


def leaves(ids: str) -> list[tuple[str, list[int]]]:
    """Each leaf of an IDS string with its path (child indices from the root)."""
    pos = 0

    def node(path: list[int]) -> list[tuple[str, list[int]]]:
        nonlocal pos
        ch = ids[pos]
        pos += 1
        if ch in OPERATORS:
            return [leaf for k in range(OPERATORS[ch]) for leaf in node(path + [k])]
        return [(ch, path)]

    return node([])


def load_info() -> dict[str, tuple[str, str]]:
    """Hán-Việt and a short English gloss per character, from info.txt.gz."""
    out = {}
    with gzip.open(INFO, "rt", encoding="utf-8") as src:
        for line in src:
            char, packed, meaning = line.rstrip("\n").split("\t", 2)
            hv = []
            for entry in packed.split(";"):
                for reading in entry.partition("=")[2].split(","):
                    if reading and reading not in hv:
                        hv.append(reading)
            # A first sense starting "(same as X)" is X's meaning: 丨 is "line", not 〡's "number one".
            senses = [m.strip() for m in meaning.split(";")]
            if len(senses) > 1 and senses[0].startswith("(") and ")" in senses[0]:
                senses = senses[1:]
            # "(same as 旒; corrupted form of 荒) a cup with pendants": the note spans a semicolon.
            meaning = re.sub(r"^\([^)]*\)\s*", "", ";".join(senses)).split(";")[0]
            out[char] = (", ".join(hv[:3]), ",".join(meaning.split(",")[:2]).strip())
    return out


def wiki_text(s: str) -> str:
    s = re.sub(r"\{\{#tag:ref.*?\}\}|<ref[^>]*/>|<ref.*?</ref>", "", s)
    s = re.sub(r"\[\[(?:[^|\]]*\|)?([^\]]*)\]\]", r"\1", s)
    s = re.sub(r"<br\s*/?>", "; ", s)
    s = re.sub(r"<[^>]+>", "", s).replace("'''", "").replace("''", "")
    return re.sub(r"\s+", " ", s).strip()


def load_radicals(cjk_radicals: Path, unicode_data: Path, khanghi: Path) -> dict[str, tuple[int, str, str, str]]:
    """Every radical form -> (number, Hán-Việt name, Vietnamese meaning, English name)."""
    names = {}
    for line in unicode_data.open(encoding="utf-8"):
        cp, name = line.split(";", 2)[:2]
        if name.startswith("KANGXI RADICAL "):
            names[int(cp, 16) - 0x2F00 + 1] = name.removeprefix("KANGXI RADICAL ").lower()
    vi: dict[int, tuple[str, str]] = {}
    forms: dict[str, int] = {}
    for block in khanghi.read_text(encoding="utf-8").split("\n|-"):
        if "<big>" not in block:
            continue
        cells = [wiki_text(l[1:]) for l in block.split("\n") if l.startswith("|") and not l.startswith(("|}", "|-"))]
        if not cells or not cells[0].isdigit():
            continue
        number = int(cells[0])
        for form in cells[1]:
            if is_han(form):
                forms.setdefault(form, number)
        if len(cells) >= 7:
            hv = re.split(r"[(;]", cells[2])[0].strip()
            # "Mặt trời, ngày (như nhật ký)": the example words are longer than the meaning.
            meaning = re.sub(r"\s*\(như [^)]*\)", "", cells[6]).strip()
            vi[number] = (hv[:1].lower() + hv[1:], meaning)
    for line in cjk_radicals.open(encoding="utf-8"):
        if line.startswith("#") or not line.strip():
            continue
        number, radical, unified = [f.strip() for f in line.split(";")]
        n = int(number.rstrip("'"))
        for cp in (radical, unified):
            if cp:
                # Unicode's numbers win over the wiki's variant rows (it files 门 under 168, not 169).
                forms[chr(int(cp, 16))] = n
    # The wiki files 耂 under 示 and 肀 under 网; 王 is a character of its own (vương), not only 玉's form.
    forms.update({"耂": 125, "肀": 129})
    forms.pop("王", None)
    out = {}
    for form, n in forms.items():
        hv, meaning = vi.get(n, ("", ""))
        out[form] = (n, hv, meaning, names.get(n, ""))
    return out


def load_cvdict(path: Path) -> tuple[dict[str, str], dict[str, str]]:
    """Vietnamese gloss per single character, and simplified -> traditional."""
    gloss: dict[str, str] = {}
    traditional: dict[str, str] = {}
    for line in path.open(encoding="utf-8"):
        m = re.match(r"(\S+) (\S+) \[([^\]]*)\] /(.*)/$", line.rstrip("\n"))
        if not m or len(m.group(1)) != 1:
            continue
        trad, simp, pinyin, senses = m.groups()
        if trad != simp:
            traditional.setdefault(simp, trad)
        if pinyin[:1].isupper():
            continue  # surnames and place names
        kept = [s for s in senses.split("/") if not s.startswith(("họ ", "biến thể", "LT:", "xem ", "dạng ", "cũng viết"))]
        # "đơn vị tiền tệ (đặc biệt là ...), ...; ...": the head of each sense is enough beside a component.
        kept = [h for h in (re.sub(r"\s*\([^)]*\)", "", s).split(";")[0].split(",")[0].strip() for s in kept) if h]
        for char in (trad, simp):
            if kept and char not in gloss:
                gloss[char] = ", ".join(kept[:2])
    return gloss, traditional


def load_origins(kaikki: Path, chars: set[str]) -> tuple[dict[str, str], dict[str, str]]:
    """Per character, the etymology text of the first record that has one, and the first English gloss."""
    out: dict[str, str] = {}
    glosses: dict[str, str] = {}
    with kaikki.open(encoding="utf-8") as src:
        for line in src:
            # Skip multi-character words without parsing them when "word" comes first in the record.
            record = None
            if line.startswith('{"word": "'):
                word = line[10:line.index('"', 10)]
            else:
                record = json.loads(line)
                word = record.get("word", "")
            if word not in chars or (word in out and word in glosses):
                continue
            record = record or json.loads(line)
            text = record.get("etymology_text") or ""
            if text and word not in out:
                out[word] = text
            gloss = next((g for sense in record.get("senses") or [] for g in sense.get("glosses") or []), "")
            if gloss and word not in glosses:
                glosses[word] = gloss
    return out, glosses


def tidy_origin(text: str) -> str:
    text = re.sub(r"https?://\S+", "", text)  # links rendered as text (晉's "(jìn)https://ctext.org/...")
    paragraphs: list[str] = []
    bullets = 0
    for line in (p.strip() for p in text.split("\n")):
        if not line or re.fullmatch(r"\* \S+ \(Chinese\)", line):
            continue  # the Wikipedia sister box (天's "* 天 (Chinese)")
        if re.match(r"\* (?:Mandarin|Cantonese|Hakka|Southern Min|Eastern Min|Wu|Middle Chinese|Old Chinese)\b", line):
            break  # a Pronunciation box nested in the section (帘, 蜋): nothing after it is the origin
        # "Two theories:" is followed by one "*" (or numbered "#") line per theory: fold them into that paragraph.
        if line.startswith(("*", "#")) and paragraphs and (paragraphs[-1].endswith(":") or bullets):
            bullets += 1
            paragraphs[-1] += f" ({bullets}) {line.lstrip('*# ')}"
            continue
        bullets = 0
        if paragraphs and paragraphs[-1].endswith(":"):
            paragraphs[-1] += " " + line  # the text the colon introduces
        else:
            paragraphs.append(line)
    if not paragraphs or paragraphs[0].startswith(NOT_GLYPH):
        return ""
    out = paragraphs[0]
    # A bare meaning formula ("女 (“woman”) + 子 (“child”).") needs the paragraph explaining it; a
    # sound-meaning formula is complete, and what follows it is about the spoken word.
    if out.startswith("Ideogrammic compound") and len(out) < 110 and len(paragraphs) > 1 and not paragraphs[1].startswith(NOT_GLYPH):
        out += " " + paragraphs[1]
    # Old Chinese reconstructions and the Chinese names of the six categories are noise here.
    out = re.sub(r"\s*\([^()]*(?:OC \*|會意|形聲|象形|指事|会意|形声)[^()]*\)", "", out)
    out = re.sub(r"\s+", " ", out).strip()
    if len(out) > MAX_ORIGIN:
        cut = out.rfind(". ", 0, MAX_ORIGIN)
        out = out[: cut + 1] if cut > 80 else out[:MAX_ORIGIN].rstrip() + "…"
    return out


def formula_parts(origin: str) -> list[str]:
    """Components named in a compound formula: "semantic 氵 (“water”) + phonetic 每" -> [氵, 每]."""
    head = re.split(r" – |\. ", origin, maxsplit=1)[0]
    if " + " not in head:
        return []
    formula = head.split(":", 1)[-1]
    found = [next((c for c in re.sub(r"\([^)]*\)", "", p) if is_han(c)), None) for p in formula.split(" + ")]
    return found if all(found) else []


def clean(text: str) -> str:
    return text.replace("\t", " ").replace("|", "/").replace("\n", " ").strip()


def load_extra_info(hanviet_csv: Path, unihan_dir: Path) -> dict[str, tuple[str, str]]:
    """Hán-Việt and English for any character, for components info.txt.gz does not list."""
    hv: dict[str, list[str]] = {}
    with hanviet_csv.open(encoding="utf-8") as src:
        for row in csv.DictReader(src):
            hv.setdefault(row["char"], [])
            hv[row["char"]] += [r for r in ast.literal_eval(row["hanviet"]) if r not in hv[row["char"]]]
    english: dict[str, str] = {}
    for line in (unihan_dir / "Unihan_Readings.txt").open(encoding="utf-8"):
        if "\tkDefinition\t" in line:
            cp, _, value = line.rstrip("\n").split("\t", 2)
            english[chr(int(cp[2:], 16))] = re.sub(r"^\([^)]*\)\s*", "", value).split(";")[0].strip()
    return {c: (", ".join(hv.get(c, [])[:3]), english.get(c, "")) for c in hv.keys() | english.keys()}


def main(
    dictionary: Path, kaikki: Path, cjk_radicals: Path, unicode_data: Path, khanghi: Path, cvdict: Path,
    hanviet_csv: Path, unihan_dir: Path, vi_path: Path | None = None,
) -> None:
    entries = [json.loads(raw) for raw in dictionary.open(encoding="utf-8")]
    info = load_extra_info(hanviet_csv, unihan_dir) | load_info()
    radicals = load_radicals(cjk_radicals, unicode_data, khanghi)
    vi_gloss, traditional = load_cvdict(cvdict)
    wanted = {e["character"] for e in entries} | {traditional[e["character"]] for e in entries if e["character"] in traditional}
    wanted |= {c for e in entries for c in e["decomposition"] if is_han(c)}
    raw_origins, wiki_glosses = load_origins(kaikki, wanted)
    origins = {c: tidy_origin(t) for c, t in raw_origins.items()}
    # Rare components (枼, 倠) have no Hán-Việt in any open list; their pinyin and gloss stand in.
    mmah = {e["character"]: e for e in entries}

    vi_cache: dict[str, str] = {}
    if vi_path:
        opener = gzip.open if vi_path.suffix == ".gz" else open
        with opener(vi_path, "rt", encoding="utf-8") as src:
            vi_cache = {row["en"]: row["vi"] for row in map(json.loads, src)}
    missing: dict[str, None] = {}

    def vi(text: str) -> str:
        if not text:
            return text
        if text in vi_cache:
            return vi_cache[text]
        missing[text] = None
        return text

    def describe(comp: str, origin: str) -> tuple[str, str]:
        # On the left (玩, 理, 球) 王 is the jade radical 玉; the origin's formula says so.
        full = "玉" if comp == "王" and "玉" in origin else RADICAL_FORMS.get(comp, comp)
        hv, english = info.get(comp, ("", ""))
        if not hv or not english:
            hv2, english2 = info.get(full, ("", ""))
            hv, english = hv or hv2, english or english2
        radical = radicals.get(full) if full == "玉" else radicals.get(comp) or radicals.get(full)
        if radical and radical[2]:
            number, radical_hv, radical_vi, _ = radical
            return radical_hv or hv, f"{radical_vi} · bộ {number}"
        english = english or (mmah.get(comp) or {}).get("definition", "").split(";")[0] or wiki_glosses.get(comp, "").split(";")[0]
        if not hv and (mmah.get(comp) or {}).get("pinyin"):
            hv = f"({mmah[comp]['pinyin'][0]})"
        return hv, vi_gloss.get(comp) or vi_gloss.get(full) or vi(english)

    lines = []
    with_origin = with_parts = 0
    for entry in entries:
        char = entry["character"]
        ety = entry.get("etymology") or {}
        origin = origins.get(char, "")
        if re.fullmatch(r"Simplified Chinese(?: character)?\.?", origin):
            origin = ""  # says nothing; 呙 then takes 咼's origin
        trad = traditional.get(char)
        if not origin and trad and origins.get(trad):
            origin = f"Simplified from {trad}. {origins[trad]}"
        elif origin.startswith("Simplified from ") and origins.get(origin[16:17]):
            # "Simplified from 謝 (訁 → 讠)" says what changed; the traditional form says why.
            origin = f"{origin.rstrip('.')}. {origins[origin[16:17]]}"
            trad = origin[16:17]
        found = []
        for comp, path in leaves(entry["decomposition"]) if len(entry["decomposition"]) > 1 else []:
            strokes = [i for i, m in enumerate(entry["matches"]) if m == path]
            if comp != "？" or strokes:
                found.append((comp, strokes))
        if len(found) < 2:
            # No split in Make Me a Hanzi: take the parts the origin's formula names, else the hint's.
            named = formula_parts(origin.removeprefix(f"Simplified from {trad}. ")) if origin else [
                c for c in dict.fromkeys(ety.get("hint", "")) if is_han(c)
            ]
            named = [c for c in named if c != char]
            found = [(c, []) for c in named] if len(named) >= 2 else []
        if re.match(r"(?:An? )?pictogram\b", re.sub(r"^Simplified from [^.]*\. ", "", origin), re.I):
            # A picture is not built from parts: 日 is the sun, not 口 + 一; 東 is a tied sack, not 木 + 日.
            found = []
        if not found and not origin and not ety.get("hint"):
            continue
        # Roles from Make Me a Hanzi and from the origin's formula ("semantic 水 + phonetic 每"); 氵 matches 水.
        semantic = {ety.get("semantic", "")} | set(re.findall(r"\bsemantic (\S)", origin))
        phonetic = {ety.get("phonetic", "")} | set(re.findall(r"\bphonetic (\S)", origin))

        def same(comp: str, named: set[str]) -> bool:
            keys = {comp, RADICAL_FORMS.get(comp, comp)}
            number = (radicals.get(comp) or (0,))[0]
            return bool(keys & named) or (number > 0 and any((radicals.get(n) or (0,))[0] == number for n in named if n))

        parts = []
        for comp, strokes in found:
            hv, meaning = describe(comp, origin)
            role = ("m" if same(comp, semantic) else "") + ("s" if same(comp, phonetic) else "")
            parts.append(f"{comp}|{clean(hv)}|{clean(meaning)}|{','.join(map(str, strokes))}|{role}")
        with_origin += bool(origin)
        with_parts += bool(parts)
        fields = [char, ety.get("type", ""), ety.get("semantic", ""), ety.get("phonetic", ""), "" if origin else vi(ety.get("hint", "")), vi(origin)]
        lines.append("\t".join([clean(f) for f in fields] + parts))
    OUT.write_bytes(gzip.compress(("\n".join(lines) + "\n").encode("utf-8"), compresslevel=9, mtime=0))
    print(f"{len(lines)} characters ({with_origin} with an origin, {with_parts} with parts) -> {OUT} ({OUT.stat().st_size // 1024} KB)")
    if vi_path:
        todo = Path(str(vi_path) + ".missing.jsonl")
        todo.write_text("".join(json.dumps({"en": t}, ensure_ascii=False) + "\n" for t in missing), encoding="utf-8")
        print(f"{len(missing)} texts without Vietnamese -> {todo}")


if __name__ == "__main__":
    if len(sys.argv) not in (9, 10):
        raise SystemExit(__doc__)
    main(*map(Path, sys.argv[1:]))

#!/usr/bin/env python3
"""Translate the English texts of parts.txt.gz into Vietnamese with agy (Antigravity CLI), into a cache.

Usage:
    python3 tools/import_hanzi_parts.py ... vi.jsonl          # writes vi.jsonl.missing.jsonl
    python3 tools/translate_hanzi_texts.py vi.jsonl [model]   # fills vi.jsonl, appending as batches finish
    python3 tools/import_hanzi_parts.py ... vi.jsonl          # builds parts.txt.gz in Vietnamese
    gzip -9n < vi.jsonl > tools/data/hanzi_vi.jsonl.gz

Each line of vi.jsonl is {"en": ..., "vi": ...}. A translation is kept only if it holds every Chinese
character of its source, so a quoted form is never lost or swapped, and keeps each part's sound/meaning role. Texts that fail stay missing; run again.
The English texts are Wiktionary (CC BY-SA), so the translations are CC BY-SA as well.
"""

import json
import os
import re
import subprocess
import sys
import threading
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

AGY = os.environ.get("AGY_HEADLESS", str(Path.home() / ".claude/skills/agy-headless/scripts/agy-headless.sh"))
BATCH_CHARS = 5000
WORKERS = 4

PROMPT = """Dịch các đoạn tiếng Anh sau sang tiếng Việt. Đây là phần giải thích nguồn gốc chữ Hán (từ Wiktionary)
và nghĩa của bộ phận chữ, cho người Việt học chữ Hán.

Quy tắc:
- Giữ NGUYÊN mọi chữ Hán, pinyin, ký hiệu (*, <, →, ／), tên học giả, năm, số trang. Không thêm, bớt hay đổi chữ Hán nào.
- Dịch nghĩa trong ngoặc kép: 日 (“sun”) -> 日 (“mặt trời”).
- Thuật ngữ: Phono-semantic compound = chữ hình thanh; Ideogrammic compound = chữ hội ý; Pictogram = chữ tượng hình;
  Ideogram / Simple ideogram = chữ chỉ sự; semantic (component) = phần nghĩa; phonetic (component) = phần âm;
  Simplified from X = giản thể của X; Variant of X = dị thể của X; oracle bone script = giáp cốt văn;
  bronze inscriptions = kim văn; seal script = triện thư; Shuowen (Jiezi) = Thuyết văn (giải tự);
  Old Chinese = tiếng Hán thượng cổ; phonetic loan / borrowed = giả tá; original form of X = chữ gốc của X.
- Văn phong ngắn gọn, tự nhiên. Không giải thích thêm.

Trả lời CHỈ bằng một đối tượng JSON, khóa là số thứ tự, giá trị là bản dịch, ví dụ {"1": "...", "2": "..."}.

Các đoạn:
"""


def han(text: str) -> Counter:
    return Counter(c for c in text if 0x2E80 <= ord(c) <= 0x2FDF or 0x3400 <= ord(c) <= 0x9FFF or 0xF900 <= ord(c) <= 0xFAFF or ord(c) >= 0x20000)


HAN = r"[\u2E80-\u2FDF\u3400-\u9FFF\uF900-\uFAFF\U00020000-\U0003FFFF]"


def roles_kept(en: str, vi: str) -> bool:
    """Each "semantic X" / "phonetic X" must come out as "phần nghĩa … X" / "phần âm … X" (在 once lost this)."""
    for role, char in re.findall(rf"(?<![-\w])(semantic|phonetic) (?:(?:abbreviated|reduced|component) )?({HAN})", en, re.I):
        want = "phần nghĩa" if role.lower() == "semantic" else "phần âm"
        other = "phần âm" if want == "phần nghĩa" else "phần nghĩa"
        windows = [vi.lower()[max(0, m.start() - 25):m.start()] for m in re.finditer(re.escape(char), vi)]
        if not any(want in w and w.rfind(want) > w.rfind(other) for w in windows):
            return False
    return True


def translate(batch: list[str], model: str) -> dict[str, str]:
    numbered = json.dumps({str(i + 1): t for i, t in enumerate(batch)}, ensure_ascii=False, indent=0)
    run = subprocess.run(
        [AGY, "ask", "--model", model, "--timeout", "10m", "--cwd", "/tmp", "--", PROMPT + numbered],
        capture_output=True, text=True, timeout=900,
    )
    if run.returncode == 75:
        raise SystemExit("agy quota exhausted")
    match = re.search(r"\{.*\}", run.stdout, re.S)
    if run.returncode or not match:
        print(f"batch of {len(batch)} failed (rc={run.returncode}): {run.stdout[-200:]!r}", file=sys.stderr)
        return {}
    try:
        answer = json.loads(match.group(0))
    except json.JSONDecodeError as e:
        print(f"batch of {len(batch)}: bad JSON ({e})", file=sys.stderr)
        return {}
    out = {}
    for i, en in enumerate(batch):
        vi = str(answer.get(str(i + 1), "")).strip()
        if vi and han(vi) == han(en) and roles_kept(en, vi):
            out[en] = vi
        else:
            print(f"rejected: {en[:60]!r} -> {vi[:60]!r}", file=sys.stderr)
    return out


def main(cache: Path, model: str) -> None:
    done = {json.loads(l)["en"] for l in cache.open(encoding="utf-8")} if cache.exists() else set()
    todo = [json.loads(l)["en"] for l in Path(str(cache) + ".missing.jsonl").open(encoding="utf-8")]
    todo = [t for t in todo if t not in done]
    batches, current, size = [], [], 0
    for text in todo:
        if current and size + len(text) > BATCH_CHARS:
            batches.append(current)
            current, size = [], 0
        current.append(text)
        size += len(text)
    if current:
        batches.append(current)
    print(f"{len(todo)} texts in {len(batches)} batches")
    lock = threading.Lock()
    count = 0

    def work(batch: list[str]) -> None:
        nonlocal count
        result = translate(batch, model)
        with lock, cache.open("a", encoding="utf-8") as out:
            for en, vi in result.items():
                out.write(json.dumps({"en": en, "vi": vi}, ensure_ascii=False) + "\n")
            count += 1
            print(f"batch {count}/{len(batches)}: {len(result)}/{len(batch)} kept", flush=True)

    with ThreadPoolExecutor(WORKERS) as pool:
        list(pool.map(work, batches))


if __name__ == "__main__":
    if len(sys.argv) not in (2, 3):
        raise SystemExit(__doc__)
    main(Path(sys.argv[1]), sys.argv[2] if len(sys.argv) == 3 else "gemini-4-carbon-medium")

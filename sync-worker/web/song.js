// The Song plugin's setup in the browser: search LRCLIB, clean the lyrics, convert them to
// simplified, and build the `.song.json` the tablet practises. A port of SongPractice.kt
// (LrclibClient, NeteaseClient, SongLyrics, HanziConvert, SongDocument); keep them in step.
// NetEase sends no CORS headers, so its fallback goes through this Worker (src/netease.ts).

/** A line's UTF-16 units, as Kotlin walks a String's Chars. */
const units = (s) => Array.from({ length: s.length }, (_, i) => s[i]);
/** SongLyrics.isHan per unit: a lone surrogate is never Han, as in Kotlin. */
const isHan = (unit) => /^\p{Script=Han}$/u.test(unit);
const hasHan = (line) => units(line).some(isHan);
export const hanCount = (lines) => lines.reduce((n, line) => n + units(line).filter(isHan).length, 0);

const TIMESTAMP = /\[\d{1,3}:\d{2}(?:[.:]\d{1,3})?]/g;
const ID_TAG = /^\[(?:ti|ar|al|au|by|re|ve|tool|length|offset|kana|#)\s*:[^\]]*]$/i;
const WHITESPACE = /[\s\p{Zs}]+/gu;
const CREDIT = /^(?:作?词|作?曲|编曲|制作人?|监制|出品(人|方)?|发行|企划|策划|统筹|录音(师|棚)?|混音(师)?|母带|和声|吉他|贝斯|鼓|弦乐|键盘|乐队|演奏|原唱|演唱|翻唱|版权|OP|SP|Lyrics?|Lyricist|Compos(er|ed)|Arrange[dr]?|Produce[dr]?|Vocals?|Guitar|Bass|Drums?|Keyboards?|Strings|Mix(ing|ed)?|Master(ing|ed)?|Recording|Engineer)$/i;
const SPEAKER = /^(男|女|合|男女|女男|合唱|齐|男声|女声)$/;

/** SongLyrics.clean: drops timestamps, ID tags, credits and lines without Han; strips duet labels. */
export function cleanLyrics(text) {
  const out = [];
  for (const raw of text.split(/\r\n|\n|\r/)) {
    let line = ID_TAG.test(raw.trim()) ? "" : raw.replace(TIMESTAMP, "").replace(WHITESPACE, " ").trim();
    const colon = line.search(/[:：]/);
    if (colon >= 0) {
      const head = line.slice(0, colon).trim();
      if (head.split(/[ /&、]/).some((part) => part && CREDIT.test(part))) continue;
      if (SPEAKER.test(head)) line = line.slice(colon + 1).trim();
    }
    if (line && hasHan(line)) out.push(line);
  }
  return out;
}

/** LrclibClient.parseSearch: one hit per title + artist + text, songs without Han lyrics dropped. */
export function parseLrclib(body) {
  const seen = new Set();
  const hits = [];
  for (const obj of Array.isArray(body) ? body : []) {
    if (!obj || typeof obj !== "object") continue;
    const text = [obj.plainLyrics, obj.syncedLyrics].find((t) => typeof t === "string" && t.trim());
    if (!text) continue;
    const lines = cleanLyrics(text);
    if (!lines.length) continue;
    const id = Number(obj.id) || 0;
    const hit = { id, title: obj.trackName ?? "", artist: obj.artistName ?? "", lines, source: `lrclib:${id}` };
    const key = JSON.stringify([hit.title, hit.artist, lines]);
    if (seen.has(key)) continue;
    seen.add(key);
    hits.push(hit);
  }
  return hits;
}

export async function searchLrclib(query) {
  const res = await fetch(`https://lrclib.net/api/search?q=${encodeURIComponent(query)}`, { credentials: "omit", referrerPolicy: "no-referrer" });
  if (!res.ok) throw new Error(`LRCLIB answered HTTP ${res.status}`);
  return parseLrclib(await res.json());
}

const INSTRUMENTAL = /^纯音乐[，,]?\s*请欣赏/;

/** NeteaseClient.jsonLine: credits come as JSON lines (`{"t":0,"c":[{"tx":"作词: "}]}`); their text. */
function jsonLine(line) {
  const trimmed = line.trim();
  if (!trimmed.startsWith("{")) return null;
  let obj;
  try {
    obj = JSON.parse(trimmed);
  } catch {
    return null;
  }
  if (!obj || typeof obj !== "object" || Array.isArray(obj)) return null;
  return Array.isArray(obj.c) ? obj.c.map((p) => (typeof p?.tx === "string" ? p.tx : "")).join("") : "";
}

/** NeteaseClient.parseLyric: `lrc.lyric` cleaned to Han lines, instrumental placeholders dropped. */
export function parseNeteaseLyric(lrc) {
  return cleanLyrics(lrc.split(/\r\n|\n|\r/).map((l) => jsonLine(l) ?? l).join("\n")).filter((l) => !INSTRUMENTAL.test(l));
}

/** NeteaseClient.search, through the Worker; one hit per title + artist + text. */
async function searchNetease(query) {
  const res = await fetch(`/v1/lyrics/netease?q=${encodeURIComponent(query)}`, { credentials: "same-origin" });
  if (!res.ok) throw new Error(`NetEase answered HTTP ${res.status}`);
  const seen = new Set();
  const hits = [];
  for (const h of (await res.json()).hits ?? []) {
    const lines = parseNeteaseLyric(String(h.lyric ?? ""));
    const key = JSON.stringify([h.title, h.artist, lines]);
    if (!lines.length || seen.has(key)) continue;
    seen.add(key);
    hits.push({ id: h.id, title: String(h.title ?? ""), artist: String(h.artist ?? ""), lines, source: `netease:${h.id}` });
  }
  return hits;
}

/**
 * The app's search: LRCLIB, then NetEase only when LRCLIB had nothing usable or failed. NetEase's
 * hits win when it has any; else an LRCLIB failure stands (abroad NetEase answers "no hits", and an
 * outage must not look like a missing song). [onFallback] runs when NetEase is asked.
 */
export async function searchSongs(query, onFallback = () => {}) {
  const q = query.trim();
  let lrclib = null, failure = null;
  try {
    lrclib = await searchLrclib(q);
    if (lrclib.length) return { hits: lrclib, netease: false };
  } catch (error) {
    failure = error;
  }
  onFallback();
  const netease = await searchNetease(q).catch(() => []);
  if (netease.length) return { hits: netease, netease: true };
  if (failure) throw failure;
  return { hits: [], netease: true };
}

// ---- HanziConvert --------------------------------------------------------------------------

const MAX_PHRASE = 12;

/** HanziConvert.parse over the whole table: `s`/`t` toward traditional/simplified, upper case also shared. */
export function parseConvert(text) {
  const toTrad = new Map(), toSimp = new Map(), shared = new Set();
  for (const line of text.split("\n")) {
    const parts = line.split("\t");
    if (parts.length !== 3 || parts[1].length !== parts[2].length || parts[1].length > MAX_PHRASE) continue;
    if (parts[0] === "s" || parts[0] === "S") toTrad.set(parts[1], parts[2]);
    else if (parts[0] === "t" || parts[0] === "T") toSimp.set(parts[1], parts[2]);
    else continue;
    if (parts[0] === "S" || parts[0] === "T") shared.add(parts[1][0]);
  }
  return { toTrad, toSimp, shared };
}

function convert(line, map) {
  let out = "";
  for (let i = 0; i < line.length;) {
    let n = Math.min(MAX_PHRASE, line.length - i);
    while (n > 0 && !map.has(line.slice(i, i + n))) n--; // longest phrase first: 头发 is 頭髮, not 頭發
    if (n === 0) out += line[i++];
    else {
      out += map.get(line.slice(i, i + n));
      i += n;
    }
  }
  return out;
}

/** HanziConvert.lines(orig, SIMPLIFIED): a new song always starts in simplified, as in the app. */
export function toSimplified(orig, { toTrad, toSimp, shared }) {
  let trad = 0, simp = 0;
  for (const line of orig) {
    for (const c of units(line)) {
      if (shared.has(c)) continue;
      if (toSimp.has(c) && !toTrad.has(c)) trad++;
      if (toTrad.has(c) && !toSimp.has(c)) simp++;
    }
  }
  if (trad > simp) return orig.map((line) => convert(line, toSimp));
  // Already simplified: only stray characters never valid in simplified change.
  return orig.map((line) => units(line).map((c) => (shared.has(c) ? c : toSimp.get(c) ?? c)).join(""));
}

let table = null;
async function convertTable() {
  table ??= (async () => {
    const res = await fetch("/art/hanzi/convert.txt.gz");
    if (!res.ok) throw new Error(`conversion table HTTP ${res.status}`);
    const bytes = new Uint8Array(await res.arrayBuffer());
    // The server may already have inflated it in transit.
    const plain = bytes[0] === 0x1f && bytes[1] === 0x8b ? new Blob([bytes]).stream().pipeThrough(new DecompressionStream("gzip")) : new Blob([bytes]).stream();
    return parseConvert(await new Response(plain).text());
  })().catch((error) => {
    table = null; // try again next time
    throw error;
  });
  return table;
}

/** SongDocument.toJson for a new song with no ink yet. */
export async function songDocument(hit, table = null) {
  const orig = hit.lines;
  const lines = toSimplified(orig, table ?? (await convertTable())); // scripts/add-song.ts passes the file
  const doc = { v: 1, title: hit.title, artist: hit.artist, source: hit.source, lines };
  if (lines.some((line, i) => line !== orig[i])) doc.orig = orig;
  doc.ink = [];
  return doc;
}

export const songLabel = (hit) => (hit.artist.trim() ? `${hit.title} · ${hit.artist}` : hit.title);

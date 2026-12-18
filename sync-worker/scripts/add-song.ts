// Finds a song and adds it to a day as a Song practice card, from this computer, through the sync
// Worker named in the repo's local.properties (diary.sync.url, diary.sync.token).
//
//   node scripts/add-song.ts search <query>
//   node scripts/add-song.ts add <query> <n> [--date YYYY-MM-DD] [--density D]
//   node scripts/add-song.ts paste <title> <lyrics-file> [--artist A] [--date ...] [--density D]
//
// search lists hits from LRCLIB, then NetEase when LRCLIB has none (as the app does; NetEase answers
// this computer, not a Worker abroad). add writes hit n of the same search. The card goes under the
// lowest ink or item on the page; the tablet practises it after it syncs.
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { gunzipSync } from "node:zlib";
import { neteaseSearch } from "../src/netease.ts";
// @ts-expect-error: plain JS modules served to browsers, no type declarations.
import { cleanLyrics, hanCount, parseConvert, parseNeteaseLyric, searchLrclib, songDocument, songLabel } from "../web/song.js";
// @ts-expect-error: as above.
import { decodeInkFile } from "../web/ink.js";

interface Hit { id: number; title: string; artist: string; lines: string[]; source: string }

const repo = fileURLToPath(new URL("../../", import.meta.url));
const props = Object.fromEntries(
  readFileSync(`${repo}local.properties`, "utf8").split("\n")
    .map((l) => /^\s*([\w.]+)\s*=\s*(.*)$/.exec(l))
    .filter((m) => m)
    .map((m) => [m![1], m![2].trim().replace(/\\:/g, ":")]),
);
const base = String(props["diary.sync.url"] ?? "").replace(/\/+$/, "");
const token = String(props["diary.sync.token"] ?? "");
if (!base || !token) throw new Error("local.properties needs diary.sync.url and diary.sync.token");

const auth = { Authorization: `Bearer ${token}` };
async function api(path: string, init: RequestInit = {}): Promise<Response> {
  const res = await fetch(base + path, { ...init, headers: { ...auth, ...(init.headers ?? {}) } });
  if (!res.ok && res.status !== 409) throw new Error(`${init.method ?? "GET"} ${path}: HTTP ${res.status} ${await res.text()}`);
  return res;
}

const args = process.argv.slice(2);
const flag = (name: string) => {
  const i = args.indexOf(`--${name}`);
  return i < 0 ? null : args.splice(i, 2)[1];
};
const date = flag("date") ?? new Date().toLocaleDateString("sv-SE"); // today here, YYYY-MM-DD
const densityArg = flag("density");
const artistArg = flag("artist") ?? "";
const [command, ...rest] = args;
if (!/^\d{4}-\d{2}-\d{2}$/.test(date)) throw new Error(`bad --date ${date}`);

async function search(query: string): Promise<{ hits: Hit[]; from: string }> {
  const lrclib: Hit[] = await searchLrclib(query.trim()).catch(() => []);
  if (lrclib.length) return { hits: lrclib, from: "LRCLIB" };
  const seen = new Set<string>();
  const hits: Hit[] = [];
  for (const h of await neteaseSearch(query)) {
    const lines: string[] = parseNeteaseLyric(h.lyric);
    const key = JSON.stringify([h.title, h.artist, lines]);
    if (!lines.length || seen.has(key)) continue;
    seen.add(key);
    hits.push({ id: h.id, title: h.title, artist: h.artist, lines, source: `netease:${h.id}` });
  }
  return { hits, from: "NetEase" };
}

const sha256 = async (data: Uint8Array | string) =>
  Buffer.from(await crypto.subtle.digest("SHA-256", typeof data === "string" ? new TextEncoder().encode(data) : data)).toString("hex");

async function addToDay(hit: Hit) {
  const changes = await (await api("/v1/changes?since=0")).json();
  const day = changes.days.find((d: { date: string }) => d.date === date) ?? null;
  const live = day && !day.deleted ? day : null;
  const items: Array<Record<string, number | string>> = live?.itemsJson ? JSON.parse(live.itemsJson) : [];
  if (items.some((it) => it.kind === "song" && it.label === songLabel(hit))) {
    throw new Error(`${date} already has "${songLabel(hit)}"`);
  }
  // Page units are the tablet's pixels; fixed-size cards tell its density (song 72dp, audio 58dp).
  let density = densityArg ? Number(densityArg) : NaN;
  if (!(density > 0)) {
    let audio = NaN;
    let song = NaN;
    for (const d of changes.days) {
      for (const it of d.itemsJson && !d.deleted ? JSON.parse(d.itemsJson) : []) {
        if (it.kind === "audio") audio = Number(it.height) / 58;
        // A title card is 72dp tall and 210-280dp wide; a card showing lyric rows is at least 96dp
        // (0.343 of 280dp or more). Under 0.34 of the width is a title card over 212dp wide, never rows.
        else if (it.kind === "song" && Number(it.height) < Number(it.width) * 0.34) song = Number(it.height) / 72;
      }
    }
    density = audio > 0 ? audio : song;
  }
  if (!(density > 0 && density < 10)) throw new Error("cannot tell the tablet's screen density: pass --density (e.g. 2.25)");
  let bottom = 0;
  for (const it of items) bottom = Math.max(bottom, Number(it.y) + Number(it.height));
  if (live?.inkR2Key) {
    const strokes = await decodeInkFile(await (await api(`/v1/days/${date}/ink`)).arrayBuffer());
    for (const s of strokes) for (const p of s.points) bottom = Math.max(bottom, p.y);
  }
  const table = parseConvert(gunzipSync(readFileSync(`${repo}assets/hanzi/convert.txt.gz`)).toString("utf8"));
  const doc = await songDocument(hit, table);
  const id = crypto.randomUUID();
  const filename = `${id}.song.json`;
  const json = JSON.stringify(doc);
  await api(`/v1/media/${date}/${filename}?updatedAt=${Date.now()}&sha256=${await sha256(json)}`, {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: json,
  });
  const dp = (v: number) => v * density;
  items.push({
    id, kind: "song", ref: filename, label: songLabel(hit), durationMs: hanCount(doc.lines),
    x: dp(16), y: bottom + dp(16), width: dp(280), height: dp(72), rotation: 0, score: 0,
  });
  const itemsJson = JSON.stringify(items);
  let saved = false;
  try {
    const res = await api(`/v1/days/${date}`, {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        updatedAt: Math.max(Date.now(), (day?.updatedAt ?? 0) + 1),
        inkR2Key: live?.inkR2Key ?? null, inkSha256: live?.inkSha256 ?? null, inkBytes: live?.inkBytes ?? 0,
        itemsJson, itemsSha256: await sha256(itemsJson), baseUpdatedAt: day?.updatedAt ?? null,
      }),
    });
    if (res.status === 409) throw new Error(`${date} changed on another device meanwhile; run it again`);
    saved = true;
  } finally {
    // No card points at the file unless the day write landed.
    if (!saved) await api(`/v1/media/${date}/${filename}?updatedAt=${Date.now()}`, { method: "DELETE" }).catch(() => null);
  }
  console.log(`Added "${songLabel(hit)}" (${hanCount(doc.lines)} characters, ${hit.source}) to ${date}.`);
}

if (command === "search" && rest.length) {
  const { hits, from } = await search(rest.join(" "));
  if (!hits.length) console.log("No song with Chinese lyrics found.");
  hits.forEach((h, i) => console.log(`${i + 1}. ${songLabel(h)} [${from}] ${h.lines.length} lines: ${h.lines.slice(0, 2).join(" / ")}`));
} else if (command === "add" && rest.length >= 2) {
  const n = Number(rest.pop());
  const { hits } = await search(rest.join(" "));
  const hit = hits[n - 1];
  if (!hit) throw new Error(`no hit ${n}; run search first`);
  await addToDay(hit);
} else if (command === "paste" && rest.length === 2) {
  const lines: string[] = cleanLyrics(readFileSync(rest[1], "utf8"));
  if (!lines.length) throw new Error("no line with Chinese characters in that file");
  await addToDay({ id: 0, title: rest[0], artist: artistArg, lines, source: "manual" });
} else {
  console.log("usage: node scripts/add-song.ts search <query> | add <query> <n> [--date D] [--density D] | paste <title> <file> [--artist A]");
  process.exit(2);
}

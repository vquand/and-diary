// The Song plugin's fallback source for the web companion: NetEase Cloud Music's keyless web
// endpoints, which send no CORS headers, so the browser asks its own Worker. A port of
// NeteaseClient (SongPractice.kt): only the typed query and the ids of its top hits are sent.
// The browser cleans the lyric text (web/song.js), as the app does after fetching it.

const BASE = "https://music.163.com/api";
const TOP_HITS = 6; // many uploads have no lyrics, so lyrics are fetched for this many top hits
const REQUEST_MS = 8_000;
const MAX_BODY_BYTES = 4 * 1024 * 1024;

export interface NeteaseHit {
  id: number;
  title: string;
  artist: string;
  lyric: string;
}

type Fetch = (url: string, init: RequestInit) => Promise<Response>;

async function getJson(fetchFn: Fetch, url: string): Promise<unknown> {
  const res = await fetchFn(url, {
    headers: { Referer: "https://music.163.com/", Accept: "application/json" },
    signal: AbortSignal.timeout(REQUEST_MS),
    redirect: "error", // never follow NetEase somewhere else
  });
  if (res.status !== 200 || !res.body) throw new Error(`NetEase HTTP ${res.status}`);
  // As LyricsHttp: stop reading past the cap instead of buffering whatever arrives.
  const reader = res.body.getReader();
  const decoder = new TextDecoder();
  let text = "";
  let size = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    size += value.byteLength;
    if (size > MAX_BODY_BYTES) {
      await reader.cancel();
      throw new Error("NetEase response too large");
    }
    text += decoder.decode(value, { stream: true });
  }
  return JSON.parse(text + decoder.decode());
}

const str = (v: unknown): string => (typeof v === "string" ? v : "");

/** NeteaseClient.parseSearch. Abroad `result` is an encrypted string: no hits. */
export function parseNeteaseSearch(body: unknown): Array<{ id: number; title: string; artist: string }> {
  const root = body as { code?: unknown; result?: { songs?: unknown } } | null;
  if (!root || root.code !== 200 || !Array.isArray(root.result?.songs)) return [];
  const out = [];
  for (const song of root.result.songs as Array<Record<string, unknown>>) {
    const id = Number(song?.id);
    if (!Number.isSafeInteger(id) || id <= 0) continue;
    const artists = Array.isArray(song.artists) ? (song.artists as Array<Record<string, unknown>>) : [];
    const artist = artists.map((a) => str(a?.name)).filter((n) => n.trim()).join(", ");
    out.push({ id, title: str(song.name), artist });
  }
  return out;
}

/** Top hits with their raw `lrc.lyric`; one song's failure never loses the others. */
export async function neteaseSearch(query: string, fetchFn: Fetch = (url, init) => fetch(url, init)): Promise<NeteaseHit[]> {
  const songs = parseNeteaseSearch(
    await getJson(fetchFn, `${BASE}/search/get?type=1&limit=${TOP_HITS}&s=${encodeURIComponent(query.trim())}`),
  ).slice(0, TOP_HITS);
  const lyrics = await Promise.all(
    songs.map((s) =>
      getJson(fetchFn, `${BASE}/song/lyric?lv=1&id=${s.id}`)
        .then((b) => str((b as { lrc?: { lyric?: unknown } } | null)?.lrc?.lyric))
        .catch(() => ""),
    ),
  );
  return songs.map((s, i) => ({ ...s, lyric: lyrics[i] })).filter((h) => h.lyric.trim());
}

import { neteaseSearch } from "./netease.ts";
import { timingSafeEqual as nodeTimingSafeEqual } from "node:crypto";
import { handleWebOwner, handleWebPublic, hasWebSession } from "./web.ts";

export interface DayRow {
  date: string;
  updated_at: number;
  synced_at: number;
  deleted: number;
  ink_r2_key: string | null;
  ink_sha256: string | null;
  ink_bytes: number;
  items_json: string | null;
  items_sha256: string | null;
  /** updated_at of the last write by the app; browser writes keep it. */
  app_updated_at: number | null;
}

export interface PinRow {
  date: string;
  pin_code: number | null;
  updated_at: number;
  synced_at: number;
  deleted: number;
}

export interface MediaRow {
  date: string;
  filename: string;
  r2_key: string;
  sha256: string;
  size_bytes: number;
  content_type: string;
  updated_at: number;
  synced_at: number;
  deleted: number;
}

export interface SettingsRow {
  id: number;
  payload: string;
  updated_at: number;
  synced_at: number;
}

export interface SqlDb {
  get<T>(sql: string, params?: readonly unknown[]): Promise<T | null>;
  all<T>(sql: string, params?: readonly unknown[]): Promise<T[]>;
  /** Resolves to the number of rows changed. */
  run(sql: string, params?: readonly unknown[]): Promise<number>;
}

export interface BlobObject {
  body: ReadableStream<Uint8Array> | Uint8Array;
  size: number;
  contentType?: string;
}

export interface BlobStore {
  get(key: string): Promise<BlobObject | null>;
  put(
    key: string,
    value: ReadableStream<Uint8Array> | Uint8Array,
    options?: { contentType?: string; sha256?: string },
  ): Promise<{ size: number }>;
  delete(key: string): Promise<void>;
}

export interface SyncRuntime {
  db: SqlDb;
  blobs: BlobStore;
  syncToken: string | undefined;
  now?: () => number;
  /** Outbound fetch for the NetEase lyrics fallback; tests replace it. */
  fetch?: (url: string, init: RequestInit) => Promise<Response>;
}

const ISO_DATE_RE = /^\d{4}-\d{2}-\d{2}$/;
const SAFE_FILENAME_RE = /^[A-Za-z0-9._-]{1,180}$/;
const SAFE_SHA256_RE = /^[0-9a-f]{64}$/;
const MAX_JSON_BODY_BYTES = 2 * 1024 * 1024;
const MAX_BLOB_BYTES = 100 * 1024 * 1024;

export function isValidIsoDate(value: string): boolean {
  if (!ISO_DATE_RE.test(value)) return false;
  const [y, m, d] = value.split("-").map(Number);
  const dt = new Date(Date.UTC(y, m - 1, d));
  return (
    dt.getUTCFullYear() === y &&
    dt.getUTCMonth() === m - 1 &&
    dt.getUTCDate() === d
  );
}

export function isValidFilename(value: string): boolean {
  if (!SAFE_FILENAME_RE.test(value)) return false;
  return value !== "." && value !== ".." && !value.includes("..");
}

export function isValidTimestamp(value: unknown): value is number {
  return typeof value === "number" && Number.isSafeInteger(value) && value >= 0;
}

export async function verifyBearerToken(
  authHeader: string | null,
  expectedToken: string,
): Promise<boolean> {
  if (!authHeader || !expectedToken) return false;
  const match = /^Bearer\s+(.+)$/i.exec(authHeader.trim());
  if (!match) return false;
  const provided = match[1].trim();
  if (!provided) return false;

  const encoder = new TextEncoder();
  const [providedHash, expectedHash] = await Promise.all([
    crypto.subtle.digest("SHA-256", encoder.encode(provided)),
    crypto.subtle.digest("SHA-256", encoder.encode(expectedToken)),
  ]);
  const subtleWithTiming = crypto.subtle as SubtleCrypto & {
    timingSafeEqual?: (a: ArrayBufferView | ArrayBuffer, b: ArrayBufferView | ArrayBuffer) => boolean;
  };
  if (typeof subtleWithTiming.timingSafeEqual === "function") {
    return subtleWithTiming.timingSafeEqual(providedHash, expectedHash);
  }
  return nodeTimingSafeEqual(new Uint8Array(providedHash), new Uint8Array(expectedHash));
}

function parseArray(text: string | null): unknown[] | null {
  if (text === null) return [];
  try {
    const value = JSON.parse(text);
    return Array.isArray(value) ? value : null;
  } catch {
    return null;
  }
}

type Item = Record<string, unknown> | null;
const isText = (it: Item) => it?.kind === "text";
const finite = (v: unknown) => typeof v === "number" && Number.isFinite(v);
// PaperItemKind storage names; the app cannot open a day with any other kind.
const ITEM_KINDS = new Set(["sticker", "photo", "video", "audio", "hanzi", "contour", "washi_tape", "song", "text"]);
// PaperItemKind.isMediaBacked: the app opens File(mediaDir, ref) for these, so ref must be a plain file name.
const MEDIA_KINDS = new Set(["photo", "video", "audio", "contour", "song"]);

/** Why the app could not read these items (PaperItemsStore.decodeItemsJson), or null. */
export function browserItemsProblem(itemsJson: string | null): string | null {
  const list = parseArray(itemsJson) as Item[] | null;
  if (!list) return "itemsJson must be a JSON array";
  for (const it of list) {
    const ok =
      it !== null && typeof it === "object" && ITEM_KINDS.has(it.kind as string) &&
      typeof it.id === "string" && it.id !== "" &&
      typeof it.ref === "string" && typeof it.label === "string" &&
      (!MEDIA_KINDS.has(it.kind as string) || isValidFilename(it.ref)) &&
      ["x", "y", "width", "height"].every((key) => finite(it[key])) &&
      ["rotation", "durationMs", "score"].every((key) => it[key] === undefined || finite(it[key]));
    if (!ok) return "Invalid item";
  }
  return null;
}

/** True when the items differ only in `text` items: the app can then merge them into its page. */
export function onlyTextChanged(before: string | null, after: string | null): boolean {
  const others = (json: string | null) => JSON.stringify(((parseArray(json) ?? []) as Item[]).filter((it) => !isText(it)));
  return others(before) === others(after);
}

// A malformed %-escape would throw and surface as a 500; map it to an invalid value instead.
function safeDecode(value: string): string {
  try {
    return decodeURIComponent(value);
  } catch {
    return "";
  }
}

// Highest synced_at across every table. Computed inside each write statement so
// synced_at is strictly increasing in commit order (D1 serializes statements).
const HIGH_WATER_SQL =
  "SELECT MAX(s) AS hw FROM (SELECT MAX(synced_at) AS s FROM days UNION ALL SELECT MAX(synced_at) FROM pins UNION ALL SELECT MAX(synced_at) FROM media UNION ALL SELECT MAX(synced_at) FROM settings)";
const NEXT_SYNCED_AT_SQL = `(SELECT MAX(?, COALESCE(hw, 0) + 1) FROM (${HIGH_WATER_SQL}))`;

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
    },
  });
}

async function readBoundedJson<T>(request: Request): Promise<T | null> {
  const lenHeader = request.headers.get("Content-Length");
  if (lenHeader) {
    const parsed = Number(lenHeader);
    if (!Number.isFinite(parsed) || parsed > MAX_JSON_BODY_BYTES) {
      return null;
    }
  }
  const text = await request.text();
  if (text.length > MAX_JSON_BODY_BYTES) return null;
  try {
    return JSON.parse(text) as T;
  } catch {
    return null;
  }
}

function formatDayDto(row: DayRow) {
  return {
    date: row.date,
    updatedAt: row.updated_at,
    syncedAt: row.synced_at,
    deleted: row.deleted !== 0,
    inkR2Key: row.ink_r2_key,
    inkSha256: row.ink_sha256,
    inkBytes: row.ink_bytes,
    itemsJson: row.items_json,
    itemsSha256: row.items_sha256,
    appUpdatedAt: row.app_updated_at,
  };
}

function formatPinDto(row: PinRow) {
  return {
    date: row.date,
    pinCode: row.pin_code,
    updatedAt: row.updated_at,
    syncedAt: row.synced_at,
    deleted: row.deleted !== 0,
  };
}

function formatMediaDto(row: MediaRow) {
  return {
    date: row.date,
    filename: row.filename,
    r2Key: row.r2_key,
    sha256: row.sha256,
    sizeBytes: row.size_bytes,
    contentType: row.content_type,
    updatedAt: row.updated_at,
    syncedAt: row.synced_at,
    deleted: row.deleted !== 0,
  };
}

function formatSettingsDto(row: SettingsRow) {
  return {
    payload: row.payload,
    updatedAt: row.updated_at,
    syncedAt: row.synced_at,
  };
}

export async function handleSyncRequest(
  request: Request,
  runtime: SyncRuntime,
): Promise<Response> {
  const token = runtime.syncToken?.trim() ?? "";
  if (!token) {
    return jsonResponse({ error: "SYNC_TOKEN secret is not configured" }, 503);
  }

  const url = new URL(request.url);
  const path = url.pathname;
  const method = request.method.toUpperCase();
  const now = () => (runtime.now ? runtime.now() : Date.now());

  if (path.startsWith("/web/")) {
    return handleWebPublic(request, runtime.db, now());
  }

  const authorized = await verifyBearerToken(
    request.headers.get("Authorization"),
    token,
  );
  // A paired browser may do what the app does with a day (ink, items, media, pins, deleting it),
  // but not change settings or manage pairing.
  const webAllowed = !path.startsWith("/v1/web/") && (method === "GET" || path !== "/v1/settings");
  const webReader = !authorized && webAllowed && (await hasWebSession(request, runtime.db, now()));
  if (!authorized && !webReader) {
    return jsonResponse({ error: "Unauthorized" }, 401);
  }

  if (path.startsWith("/v1/web/")) {
    return handleWebOwner(request, runtime.db, now());
  }

  // The Song plugin's fallback source, asked by the browser when LRCLIB has no usable hit.
  if (method === "GET" && path === "/v1/lyrics/netease") {
    const query = (url.searchParams.get("q") ?? "").trim();
    if (!query || query.length > 200) return jsonResponse({ error: "Invalid query" }, 400);
    try {
      return jsonResponse({ hits: await neteaseSearch(query, runtime.fetch) });
    } catch {
      return jsonResponse({ error: "NetEase could not be reached" }, 502);
    }
  }

  if (method === "GET" && path === "/v1/health") {
    return jsonResponse({ ok: true, serverTime: now() });
  }

  if (method === "GET" && path === "/v1/changes") {
    const rawSince = url.searchParams.get("since");
    const since = rawSince ? Number(rawSince) : 0;
    if (!Number.isSafeInteger(since) || since < 0) {
      return jsonResponse({ error: "Invalid since cursor" }, 400);
    }

    // Read the high-water mark first: anything committed later gets a larger
    // synced_at and lands in the next pull, so the cursor never skips a row.
    const hwRow = await runtime.db.get<{ hw: number | null }>(HIGH_WATER_SQL);
    const cursor = Math.max(since, hwRow?.hw ?? 0);

    const [days, pins, media, settings] = await Promise.all([
      runtime.db.all<DayRow>(
        "SELECT date, updated_at, synced_at, deleted, ink_r2_key, ink_sha256, ink_bytes, items_json, items_sha256, app_updated_at FROM days WHERE synced_at > ? AND synced_at <= ? ORDER BY synced_at ASC, date ASC",
        [since, cursor],
      ),
      runtime.db.all<PinRow>(
        "SELECT date, pin_code, updated_at, synced_at, deleted FROM pins WHERE synced_at > ? AND synced_at <= ? ORDER BY synced_at ASC, date ASC",
        [since, cursor],
      ),
      runtime.db.all<MediaRow>(
        "SELECT date, filename, r2_key, sha256, size_bytes, content_type, updated_at, synced_at, deleted FROM media WHERE synced_at > ? AND synced_at <= ? ORDER BY synced_at ASC, date ASC, filename ASC",
        [since, cursor],
      ),
      runtime.db.get<SettingsRow>(
        "SELECT id, payload, updated_at, synced_at FROM settings WHERE id = 1 AND synced_at > ? AND synced_at <= ?",
        [since, cursor],
      ),
    ]);

    return jsonResponse({
      cursor,
      days: days.map(formatDayDto),
      pins: pins.map(formatPinDto),
      media: media.map(formatMediaDto),
      settings: settings ? formatSettingsDto(settings) : null,
    });
  }

  const dayInkMatch = /^\/v1\/days\/([^/]+)\/ink$/.exec(path);
  if (dayInkMatch) {
    const date = safeDecode(dayInkMatch[1]);
    if (!isValidIsoDate(date)) {
      return jsonResponse({ error: "Invalid date" }, 400);
    }

    if (method === "GET") {
      const row = await runtime.db.get<DayRow>(
        "SELECT date, updated_at, synced_at, deleted, ink_r2_key, ink_sha256, ink_bytes, items_json, items_sha256, app_updated_at FROM days WHERE date = ?",
        [date],
      );
      if (!row || row.deleted !== 0 || !row.ink_r2_key) {
        return jsonResponse({ error: "Ink not found" }, 404);
      }
      const obj = await runtime.blobs.get(row.ink_r2_key);
      if (!obj) {
        return jsonResponse({ error: "Ink object missing" }, 404);
      }
      return new Response(obj.body, {
        status: 200,
        headers: {
          "Content-Type": "application/octet-stream",
          "Cache-Control": "no-store",
          ...(row.ink_sha256 ? { "X-Content-Sha256": row.ink_sha256 } : {}),
        },
      });
    }

    if (method === "PUT") {
      if (!request.body) {
        return jsonResponse({ error: "Missing body" }, 400);
      }
      const contentLength = Number(request.headers.get("Content-Length") ?? "0");
      if (contentLength > MAX_BLOB_BYTES) {
        return jsonResponse({ error: "Ink payload too large" }, 413);
      }
      const sha256 = (url.searchParams.get("sha256") ?? request.headers.get("X-Content-Sha256") ?? "").toLowerCase();
      if (!SAFE_SHA256_RE.test(sha256)) {
        return jsonResponse({ error: "Missing or invalid sha256" }, 400);
      }
      const r2Key = `ink/${date}/${sha256}.ink`;
      // R2 verifies the checksum and rejects the put on mismatch.
      const stored = await runtime.blobs.put(r2Key, request.body, {
        contentType: "application/octet-stream",
        sha256,
      });
      return jsonResponse({ r2Key, sha256, sizeBytes: stored.size });
    }

    return jsonResponse({ error: "Method not allowed" }, 405);
  }

  const dayMatch = /^\/v1\/days\/([^/]+)$/.exec(path);
  if (dayMatch) {
    const date = safeDecode(dayMatch[1]);
    if (!isValidIsoDate(date)) {
      return jsonResponse({ error: "Invalid date" }, 400);
    }

    if (method === "PUT") {
      const body = await readBoundedJson<{
        updatedAt?: unknown;
        deleted?: unknown;
        inkR2Key?: unknown;
        inkSha256?: unknown;
        inkBytes?: unknown;
        itemsJson?: unknown;
        itemsSha256?: unknown;
        baseUpdatedAt?: unknown;
      }>(request);
      if (!body || !isValidTimestamp(body.updatedAt)) {
        return jsonResponse({ error: "Invalid day payload" }, 400);
      }
      // The server updatedAt this device last synced, or null for a day it has never seen.
      const base = body.baseUpdatedAt ?? null;
      if (base !== null && !isValidTimestamp(base)) {
        return jsonResponse({ error: "Invalid baseUpdatedAt" }, 400);
      }

      const existing = await runtime.db.get<DayRow>(
        "SELECT date, updated_at, synced_at, deleted, ink_r2_key, ink_sha256, ink_bytes, items_json, items_sha256, app_updated_at FROM days WHERE date = ?",
        [date],
      );
      const deleted = body.deleted === true;
      const inkR2Key =
        !deleted && typeof body.inkR2Key === "string" && body.inkR2Key.startsWith(`ink/${date}/`)
          ? body.inkR2Key
          : null;
      const inkSha256 = !deleted && typeof body.inkSha256 === "string" ? body.inkSha256 : null;
      const inkBytes =
        !deleted && typeof body.inkBytes === "number" && Number.isSafeInteger(body.inkBytes) && body.inkBytes >= 0
          ? body.inkBytes
          : 0;
      const itemsJson =
        !deleted && typeof body.itemsJson === "string" && body.itemsJson.length > 0
          ? body.itemsJson
          : null;
      const itemsSha256 =
        !deleted && typeof body.itemsSha256 === "string" ? body.itemsSha256 : null;
      // Optimistic concurrency: the write only lands on the exact version the device started from,
      // so an offline edit of old content can never silently replace another device's newer edit.
      if (existing && existing.updated_at !== base) {
        if (inkR2Key && existing.ink_r2_key !== inkR2Key) await runtime.blobs.delete(inkR2Key);
        return jsonResponse({ conflict: true, day: formatDayDto(existing) }, 409);
      }
      // After the version check, so a browser save based on an older page gets 409 and reloads.
      const webProblem = webReader && !deleted ? browserItemsProblem(itemsJson) : null;
      if (webProblem) return jsonResponse({ error: webProblem }, 400);
      // A browser write that changes only text keeps the last app write's version, so the app can
      // merge that text into unsynced edits (WebTextMerge). Any other write counts as an app write.
      const live = existing && existing.deleted === 0 ? existing : null;
      const textOnly =
        webReader && !deleted && inkR2Key === (live?.ink_r2_key ?? null) &&
        onlyTextChanged(live?.items_json ?? null, itemsJson);

      const applied = await runtime.db.run(
        `INSERT INTO days (date, updated_at, synced_at, deleted, ink_r2_key, ink_sha256, ink_bytes, items_json, items_sha256, app_updated_at)
         VALUES (?, ?, ${NEXT_SYNCED_AT_SQL}, ?, ?, ?, ?, ?, ?, ?)
         ON CONFLICT(date) DO UPDATE SET
           updated_at = excluded.updated_at,
           synced_at = excluded.synced_at,
           deleted = excluded.deleted,
           ink_r2_key = excluded.ink_r2_key,
           ink_sha256 = excluded.ink_sha256,
           ink_bytes = excluded.ink_bytes,
           items_json = excluded.items_json,
           items_sha256 = excluded.items_sha256,
           app_updated_at = excluded.app_updated_at
         WHERE days.updated_at IS ?`,
        [
          date,
          body.updatedAt,
          now(),
          deleted ? 1 : 0,
          inkR2Key,
          inkSha256,
          inkBytes,
          itemsJson,
          itemsSha256,
          textOnly ? existing?.app_updated_at ?? null : body.updatedAt,
          base,
        ],
      );

      const saved = await runtime.db.get<DayRow>(
        "SELECT date, updated_at, synced_at, deleted, ink_r2_key, ink_sha256, ink_bytes, items_json, items_sha256, app_updated_at FROM days WHERE date = ?",
        [date],
      );
      if (!applied) {
        if (inkR2Key && saved?.ink_r2_key !== inkR2Key) await runtime.blobs.delete(inkR2Key);
        return jsonResponse({ conflict: true, day: saved ? formatDayDto(saved) : null }, 409);
      }

      if (existing?.ink_r2_key && existing.ink_r2_key !== inkR2Key) {
        await runtime.blobs.delete(existing.ink_r2_key);
      }

      // Deleting a day removes its photos, video, and audio too, not just the ink.
      if (deleted) {
        const mediaRows = await runtime.db.all<{ r2_key: string }>(
          "SELECT r2_key FROM media WHERE date = ? AND deleted = 0",
          [date],
        );
        for (const row of mediaRows) await runtime.blobs.delete(row.r2_key);
        await runtime.db.run(
          `UPDATE media SET deleted = 1, sha256 = '', size_bytes = 0, synced_at = ${NEXT_SYNCED_AT_SQL}
           WHERE date = ? AND deleted = 0`,
          [now(), date],
        );
      }

      return jsonResponse({ day: saved ? formatDayDto(saved) : null });
    }

    return jsonResponse({ error: "Method not allowed" }, 405);
  }

  const pinMatch = /^\/v1\/pins\/([^/]+)$/.exec(path);
  if (pinMatch) {
    const date = safeDecode(pinMatch[1]);
    if (!isValidIsoDate(date)) {
      return jsonResponse({ error: "Invalid date" }, 400);
    }

    if (method === "PUT") {
      const body = await readBoundedJson<{
        updatedAt?: unknown;
        deleted?: unknown;
        pinCode?: unknown;
      }>(request);
      if (!body || !isValidTimestamp(body.updatedAt)) {
        return jsonResponse({ error: "Invalid pin payload" }, 400);
      }
      const deleted = body.deleted === true || body.pinCode == null;
      let pinCode: number | null = null;
      if (!deleted) {
        if (
          typeof body.pinCode !== "number" ||
          !Number.isInteger(body.pinCode) ||
          body.pinCode < 1 ||
          body.pinCode > 13
        ) {
          return jsonResponse({ error: "Invalid pinCode (expected 1..13)" }, 400);
        }
        pinCode = body.pinCode;
      }

      const existing = await runtime.db.get<PinRow>(
        "SELECT date, pin_code, updated_at, synced_at, deleted FROM pins WHERE date = ?",
        [date],
      );
      if (existing && existing.updated_at > body.updatedAt) {
        return jsonResponse({ conflict: true, pin: formatPinDto(existing) }, 409);
      }

      const applied = await runtime.db.run(
        `INSERT INTO pins (date, pin_code, updated_at, synced_at, deleted)
         VALUES (?, ?, ?, ${NEXT_SYNCED_AT_SQL}, ?)
         ON CONFLICT(date) DO UPDATE SET
           pin_code = excluded.pin_code,
           updated_at = excluded.updated_at,
           synced_at = excluded.synced_at,
           deleted = excluded.deleted
         WHERE excluded.updated_at >= pins.updated_at`,
        [date, pinCode, body.updatedAt, now(), deleted ? 1 : 0],
      );
      const saved = await runtime.db.get<PinRow>(
        "SELECT date, pin_code, updated_at, synced_at, deleted FROM pins WHERE date = ?",
        [date],
      );
      const dto = saved ? formatPinDto(saved) : null;
      return applied ? jsonResponse({ pin: dto }) : jsonResponse({ conflict: true, pin: dto }, 409);
    }

    return jsonResponse({ error: "Method not allowed" }, 405);
  }

  const mediaMatch = /^\/v1\/media\/([^/]+)\/([^/]+)$/.exec(path);
  if (mediaMatch) {
    const date = safeDecode(mediaMatch[1]);
    const filename = safeDecode(mediaMatch[2]);
    if (!isValidIsoDate(date) || !isValidFilename(filename)) {
      return jsonResponse({ error: "Invalid media path" }, 400);
    }

    if (method === "GET") {
      const row = await runtime.db.get<MediaRow>(
        "SELECT date, filename, r2_key, sha256, size_bytes, content_type, updated_at, synced_at, deleted FROM media WHERE date = ? AND filename = ?",
        [date, filename],
      );
      if (!row || row.deleted !== 0) {
        return jsonResponse({ error: "Media not found" }, 404);
      }
      const obj = await runtime.blobs.get(row.r2_key);
      if (!obj) {
        return jsonResponse({ error: "Media object missing" }, 404);
      }
      return new Response(obj.body, {
        status: 200,
        headers: {
          "Content-Type": row.content_type || obj.contentType || "application/octet-stream",
          "Cache-Control": "no-store",
          "X-Content-Sha256": row.sha256,
          // Uploads are user content on the session's origin: never let an HTML or SVG upload run script.
          "X-Content-Type-Options": "nosniff",
          "Content-Security-Policy": "sandbox",
        },
      });
    }

    if (method === "PUT") {
      if (!request.body) {
        return jsonResponse({ error: "Missing media body" }, 400);
      }
      const updatedAtRaw = url.searchParams.get("updatedAt");
      const updatedAt = updatedAtRaw ? Number(updatedAtRaw) : now();
      if (!isValidTimestamp(updatedAt)) {
        return jsonResponse({ error: "Invalid updatedAt" }, 400);
      }
      const sha256 = (url.searchParams.get("sha256") ?? request.headers.get("X-Content-Sha256") ?? "").toLowerCase();
      if (!SAFE_SHA256_RE.test(sha256)) {
        return jsonResponse({ error: "Missing or invalid sha256" }, 400);
      }

      const existing = await runtime.db.get<MediaRow>(
        "SELECT date, filename, r2_key, sha256, size_bytes, content_type, updated_at, synced_at, deleted FROM media WHERE date = ? AND filename = ?",
        [date, filename],
      );
      if (existing && existing.updated_at > updatedAt) {
        return jsonResponse({ conflict: true, media: formatMediaDto(existing) }, 409);
      }

      const contentType = request.headers.get("Content-Type") || "application/octet-stream";
      // Content-addressed, so a losing concurrent upload never replaces the object the winning row points to.
      // R2 verifies the checksum and rejects the put on mismatch.
      const r2Key = `media/${date}/${sha256}/${filename}`;
      const stored = await runtime.blobs.put(r2Key, request.body, { contentType, sha256 });
      const applied = await runtime.db.run(
        `INSERT INTO media (date, filename, r2_key, sha256, size_bytes, content_type, updated_at, synced_at, deleted)
         VALUES (?, ?, ?, ?, ?, ?, ?, ${NEXT_SYNCED_AT_SQL}, 0)
         ON CONFLICT(date, filename) DO UPDATE SET
           r2_key = excluded.r2_key,
           sha256 = excluded.sha256,
           size_bytes = excluded.size_bytes,
           content_type = excluded.content_type,
           updated_at = excluded.updated_at,
           synced_at = excluded.synced_at,
           deleted = 0
         WHERE excluded.updated_at >= media.updated_at`,
        [date, filename, r2Key, sha256, stored.size, contentType, updatedAt, now()],
      );

      const saved = await runtime.db.get<MediaRow>(
        "SELECT date, filename, r2_key, sha256, size_bytes, content_type, updated_at, synced_at, deleted FROM media WHERE date = ? AND filename = ?",
        [date, filename],
      );
      const dto = saved ? formatMediaDto(saved) : null;
      if (!applied) {
        if (saved?.r2_key !== r2Key) await runtime.blobs.delete(r2Key);
        return jsonResponse({ conflict: true, media: dto }, 409);
      }
      if (existing?.r2_key && existing.r2_key !== r2Key) {
        await runtime.blobs.delete(existing.r2_key);
      }
      return jsonResponse({ media: dto });
    }

    if (method === "DELETE") {
      const updatedAtRaw = url.searchParams.get("updatedAt");
      const updatedAt = updatedAtRaw ? Number(updatedAtRaw) : now();
      if (!isValidTimestamp(updatedAt)) {
        return jsonResponse({ error: "Invalid updatedAt" }, 400);
      }
      const existing = await runtime.db.get<MediaRow>(
        "SELECT date, filename, r2_key, sha256, size_bytes, content_type, updated_at, synced_at, deleted FROM media WHERE date = ? AND filename = ?",
        [date, filename],
      );
      if (existing && existing.updated_at > updatedAt) {
        return jsonResponse({ conflict: true, media: formatMediaDto(existing) }, 409);
      }
      const r2Key = existing?.r2_key ?? "";
      const applied = await runtime.db.run(
        `INSERT INTO media (date, filename, r2_key, sha256, size_bytes, content_type, updated_at, synced_at, deleted)
         VALUES (?, ?, ?, '', 0, 'application/octet-stream', ?, ${NEXT_SYNCED_AT_SQL}, 1)
         ON CONFLICT(date, filename) DO UPDATE SET
           updated_at = excluded.updated_at,
           synced_at = excluded.synced_at,
           deleted = 1
         WHERE excluded.updated_at >= media.updated_at`,
        [date, filename, r2Key, updatedAt, now()],
      );
      if (!applied) {
        const current = await runtime.db.get<MediaRow>(
          "SELECT date, filename, r2_key, sha256, size_bytes, content_type, updated_at, synced_at, deleted FROM media WHERE date = ? AND filename = ?",
          [date, filename],
        );
        return jsonResponse({ conflict: true, media: current ? formatMediaDto(current) : null }, 409);
      }
      if (r2Key) await runtime.blobs.delete(r2Key);
      const saved = await runtime.db.get<{ synced_at: number }>(
        "SELECT synced_at FROM media WHERE date = ? AND filename = ?",
        [date, filename],
      );
      return jsonResponse({ deleted: true, syncedAt: saved?.synced_at ?? null });
    }

    return jsonResponse({ error: "Method not allowed" }, 405);
  }

  if (path === "/v1/settings") {
    if (method === "PUT") {
      const body = await readBoundedJson<{
        updatedAt?: unknown;
        payload?: unknown;
      }>(request);
      if (
        !body ||
        !isValidTimestamp(body.updatedAt) ||
        typeof body.payload !== "string" ||
        body.payload.length > 16_384
      ) {
        return jsonResponse({ error: "Invalid settings payload" }, 400);
      }

      const existing = await runtime.db.get<SettingsRow>(
        "SELECT id, payload, updated_at, synced_at FROM settings WHERE id = 1",
      );
      if (existing && existing.updated_at > body.updatedAt) {
        return jsonResponse(
          { conflict: true, settings: formatSettingsDto(existing) },
          409,
        );
      }

      const applied = await runtime.db.run(
        `INSERT INTO settings (id, payload, updated_at, synced_at)
         VALUES (1, ?, ?, ${NEXT_SYNCED_AT_SQL})
         ON CONFLICT(id) DO UPDATE SET
           payload = excluded.payload,
           updated_at = excluded.updated_at,
           synced_at = excluded.synced_at
         WHERE excluded.updated_at >= settings.updated_at`,
        [body.payload, body.updatedAt, now()],
      );

      const saved = await runtime.db.get<SettingsRow>(
        "SELECT id, payload, updated_at, synced_at FROM settings WHERE id = 1",
      );
      const dto = saved ? formatSettingsDto(saved) : null;
      return applied ? jsonResponse({ settings: dto }) : jsonResponse({ conflict: true, settings: dto }, 409);
    }

    return jsonResponse({ error: "Method not allowed" }, 405);
  }

  return jsonResponse({ error: "Not found" }, 404);
}

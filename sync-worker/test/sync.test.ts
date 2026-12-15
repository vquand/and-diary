import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { DatabaseSync } from "node:sqlite";
import { describe, it } from "node:test";
import { fileURLToPath } from "node:url";
import { createHash } from "node:crypto";
import { handleSyncRequest, type BlobStore, type SqlDb } from "../src/sync.ts";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const MIGRATION_SQL = ["0001_init.sql", "0002_web.sql", "0003_app_updated_at.sql"]
  .map((name) => fs.readFileSync(path.join(__dirname, "../migrations", name), "utf8"))
  .join("\n");

const sha256Hex = (bytes: Uint8Array) => createHash("sha256").update(bytes).digest("hex");

function createSqliteTestHarness() {
  const rawDb = new DatabaseSync(":memory:");
  rawDb.exec(MIGRATION_SQL);

  const db: SqlDb = {
    async get<T>(sql: string, params: readonly unknown[] = []): Promise<T | null> {
      const row = rawDb.prepare(sql).get(...(params as never[]));
      return (row as T | undefined) ?? null;
    },
    async all<T>(sql: string, params: readonly unknown[] = []): Promise<T[]> {
      return rawDb.prepare(sql).all(...(params as never[])) as T[];
    },
    async run(sql: string, params: readonly unknown[] = []): Promise<number> {
      return Number(rawDb.prepare(sql).run(...(params as never[])).changes);
    },
  };

  const map = new Map<string, { bytes: Uint8Array; contentType?: string }>();
  const blobs: BlobStore = {
    async get(key) {
      const hit = map.get(key);
      if (!hit) return null;
      return {
        body: hit.bytes,
        size: hit.bytes.byteLength,
        contentType: hit.contentType,
      };
    },
    async put(key, value, options) {
      let bytes: Uint8Array;
      if (value instanceof Uint8Array) {
        bytes = value;
      } else {
        const buf = await new Response(value).arrayBuffer();
        bytes = new Uint8Array(buf);
      }
      // Mirror R2: a put with a mismatched sha256 option throws and stores nothing.
      if (options?.sha256 && options.sha256 !== sha256Hex(bytes)) {
        throw new Error("put: The SHA-256 checksum you specified did not match what we received.");
      }
      map.set(key, { bytes, contentType: options?.contentType });
      return { size: bytes.byteLength };
    },
    async delete(key) {
      map.delete(key);
    },
  };

  let clock = 1_700_000_000_000;
  const token = "test-secret-token-value";
  const call = (req: Request) =>
    handleSyncRequest(req, {
      db,
      blobs,
      syncToken: token,
      now: () => ++clock,
    });

  const rewindClock = (to: number) => {
    clock = to;
  };

  return { rawDb, db, map, token, call, rewindClock };
}

function authHeaders(token: string, extra: Record<string, string> = {}) {
  return {
    Authorization: `Bearer ${token}`,
    ...extra,
  };
}

describe("Diary Cloudflare SQLite sync worker", () => {
  it("rejects missing or invalid bearer tokens and fails closed if unconfigured", async () => {
    const { call, token } = createSqliteTestHarness();

    const noAuth = await call(new Request("https://sync.example/v1/health"));
    assert.equal(noAuth.status, 401);

    const badAuth = await call(
      new Request("https://sync.example/v1/health", {
        headers: authHeaders("wrong-token"),
      }),
    );
    assert.equal(badAuth.status, 401);

    const ok = await call(
      new Request("https://sync.example/v1/health", {
        headers: authHeaders(token),
      }),
    );
    assert.equal(ok.status, 200);

    const unconfigured = await handleSyncRequest(
      new Request("https://sync.example/v1/health", {
        headers: authHeaders(token),
      }),
      {
        db: {
          async get() { return null; },
          async all() { return []; },
          async run() { return 0; },
        },
        blobs: {
          async get() { return null; },
          async put() { return { size: 0 }; },
          async delete() {},
        },
        syncToken: "",
      },
    );
    assert.equal(unconfigured.status, 503);
  });

  it("syncs days, ink blobs, media, pins, settings, and enforces last-write-wins", async () => {
    const { call, map, token } = createSqliteTestHarness();
    const inkBytes = new Uint8Array([0x41, 0x44, 0x49, 0x31, 0, 0, 0, 0]);
    const inkSha = sha256Hex(inkBytes);

    // 1. Upload .ink blob to R2
    const putInk = await call(
      new Request(`https://sync.example/v1/days/2026-11-30/ink?sha256=${inkSha}`, {
        method: "PUT",
        headers: authHeaders(token, { "Content-Type": "application/octet-stream" }),
        body: inkBytes,
      }),
    );
    assert.equal(putInk.status, 200);
    const inkMeta = (await putInk.json()) as { r2Key: string; sizeBytes: number };
    assert.equal(inkMeta.r2Key, `ink/2026-11-30/${inkSha}.ink`);
    assert.equal(inkMeta.sizeBytes, inkBytes.byteLength);

    // 2. Commit day record to D1
    const putDay = await call(
      new Request("https://sync.example/v1/days/2026-11-30", {
        method: "PUT",
        headers: authHeaders(token, { "Content-Type": "application/json" }),
        body: JSON.stringify({
          updatedAt: 2000,
          deleted: false,
          inkR2Key: inkMeta.r2Key,
          inkSha256: inkSha,
          inkBytes: inkBytes.byteLength,
          itemsJson: '[{"id":"1","kind":"sticker","ref":"star"}]',
          itemsSha256: "b".repeat(64),
        }),
      }),
    );
    assert.equal(putDay.status, 200);

    // 3. Older write gets rejected with 409 conflict
    const staleDay = await call(
      new Request("https://sync.example/v1/days/2026-11-30", {
        method: "PUT",
        headers: authHeaders(token, { "Content-Type": "application/json" }),
        body: JSON.stringify({
          updatedAt: 1500,
          deleted: false,
          itemsJson: "[]",
        }),
      }),
    );
    assert.equal(staleDay.status, 409);

    // 4. Upload media, pin, and settings
    const mediaSha = sha256Hex(new Uint8Array([1, 2, 3, 4]));
    const putMedia = await call(
      new Request(`https://sync.example/v1/media/2026-11-30/photo.webp?updatedAt=2100&sha256=${mediaSha}`, {
        method: "PUT",
        headers: authHeaders(token, { "Content-Type": "image/webp" }),
        body: new Uint8Array([1, 2, 3, 4]),
      }),
    );
    assert.equal(putMedia.status, 200);

    const putPin = await call(
      new Request("https://sync.example/v1/pins/2026-11-30", {
        method: "PUT",
        headers: authHeaders(token, { "Content-Type": "application/json" }),
        body: JSON.stringify({ updatedAt: 2200, deleted: false, pinCode: 6 }),
      }),
    );
    assert.equal(putPin.status, 200);

    const putSettings = await call(
      new Request("https://sync.example/v1/settings", {
        method: "PUT",
        headers: authHeaders(token, { "Content-Type": "application/json" }),
        body: JSON.stringify({
          updatedAt: 2300,
          payload: "theme=dark\ntoolbar=icon_only\n",
        }),
      }),
    );
    assert.equal(putSettings.status, 200);

    // 5. Incremental delta pull from cursor 0 returns all changes
    const changes1 = await call(
      new Request("https://sync.example/v1/changes?since=0", {
        headers: authHeaders(token),
      }),
    );
    assert.equal(changes1.status, 200);
    const c1 = (await changes1.json()) as {
      cursor: number;
      days: Array<{ date: string; inkR2Key: string }>;
      pins: Array<{ date: string; pinCode: number }>;
      media: Array<{ filename: string }>;
      settings: { payload: string } | null;
    };
    assert.equal(c1.days.length, 1);
    assert.equal(c1.pins.length, 1);
    assert.equal(c1.pins[0].pinCode, 6);
    assert.equal(c1.media.length, 1);
    assert.equal(c1.settings?.payload, "theme=dark\ntoolbar=icon_only\n");

    // 6. Download ink & media back
    const getInk = await call(
      new Request("https://sync.example/v1/days/2026-11-30/ink", {
        headers: authHeaders(token),
      }),
    );
    assert.equal(getInk.status, 200);
    assert.equal(getInk.headers.get("X-Content-Sha256"), inkSha);
    assert.deepEqual(new Uint8Array(await getInk.arrayBuffer()), inkBytes);

    const getMedia = await call(
      new Request("https://sync.example/v1/media/2026-11-30/photo.webp", {
        headers: authHeaders(token),
      }),
    );
    assert.equal(getMedia.status, 200);
    assert.equal(getMedia.headers.get("X-Content-Sha256"), mediaSha);
    assert.equal(getMedia.headers.get("X-Content-Type-Options"), "nosniff");
    assert.equal(getMedia.headers.get("Content-Security-Policy"), "sandbox");
    assert.deepEqual(new Uint8Array(await getMedia.arrayBuffer()), new Uint8Array([1, 2, 3, 4]));

    // 7. Delete day cleans up R2 ink blob and records tombstone after cursor
    const delDay = await call(
      new Request("https://sync.example/v1/days/2026-11-30", {
        method: "PUT",
        headers: authHeaders(token, { "Content-Type": "application/json" }),
        body: JSON.stringify({ updatedAt: 3000, deleted: true, baseUpdatedAt: 2000 }),
      }),
    );
    assert.equal(delDay.status, 200);
    assert.equal(map.has(inkMeta.r2Key), false);
    assert.equal([...map.keys()].some((k) => k.startsWith("media/2026-11-30/")), false);

    const changes2 = await call(
      new Request(`https://sync.example/v1/changes?since=${c1.cursor}`, {
        headers: authHeaders(token),
      }),
    );
    assert.equal(changes2.status, 200);
    const c2 = (await changes2.json()) as {
      days: Array<{ date: string; deleted: boolean }>;
      pins: unknown[];
      settings: unknown;
    };
    assert.equal(c2.days.length, 1);
    assert.equal(c2.days[0].deleted, true);
    assert.deepEqual(
      (c2 as unknown as { media: Array<{ deleted: boolean }> }).media.map((m) => m.deleted),
      [true],
    );
    assert.equal(c2.pins.length, 0);
    assert.equal(c2.settings, null);
  });

  it("rejects invalid dates and path traversal filenames", async () => {
    const { call, token } = createSqliteTestHarness();

    const badDate = await call(
      new Request("https://sync.example/v1/days/2025-02-29", {
        method: "PUT",
        headers: authHeaders(token, { "Content-Type": "application/json" }),
        body: JSON.stringify({ updatedAt: 100, deleted: true }),
      }),
    );
    assert.equal(badDate.status, 400);

    const badFile = await call(
      new Request("https://sync.example/v1/media/2026-11-30/..%2Fsecret.txt", {
        method: "GET",
        headers: authHeaders(token),
      }),
    );
    assert.equal(badFile.status, 400);
  });

  it("rejects uploads whose bytes do not match the declared sha256 and keeps the old blob", async () => {
    const { call, map, token } = createSqliteTestHarness();
    const good = new Uint8Array([1, 2, 3]);
    const goodSha = sha256Hex(good);
    const put = (body: Uint8Array, sha: string) =>
      call(
        new Request(`https://sync.example/v1/media/2026-11-30/a.webp?updatedAt=10&sha256=${sha}`, {
          method: "PUT",
          headers: authHeaders(token, { "Content-Type": "image/webp" }),
          body,
        }),
      );
    assert.equal((await put(good, goodSha)).status, 200);
    await assert.rejects(put(new Uint8Array([9, 9]), goodSha));
    assert.deepEqual(map.get(`media/2026-11-30/${goodSha}/a.webp`)?.bytes, good);

    const noSha = await call(
      new Request("https://sync.example/v1/days/2026-11-30/ink", {
        method: "PUT",
        headers: authHeaders(token),
        body: good,
      }),
    );
    assert.equal(noSha.status, 400);
  });

  it("hands out strictly increasing synced_at across tables and never skips past the cursor", async () => {
    const { call, token, rewindClock } = createSqliteTestHarness();
    const putPin = (date: string, updatedAt: number) =>
      call(
        new Request(`https://sync.example/v1/pins/${date}`, {
          method: "PUT",
          headers: authHeaders(token, { "Content-Type": "application/json" }),
          body: JSON.stringify({ updatedAt, pinCode: 2 }),
        }),
      );
    const changes = async (since: number) =>
      (await (
        await call(new Request(`https://sync.example/v1/changes?since=${since}`, { headers: authHeaders(token) }))
      ).json()) as { cursor: number; pins: Array<{ date: string; syncedAt: number }> };

    await putPin("2026-01-01", 1);
    const first = await changes(0);
    // A write whose wall clock is older than the cursor must still sort after it.
    rewindClock(0);
    const backInTime = await call(
      new Request("https://sync.example/v1/settings", {
        method: "PUT",
        headers: authHeaders(token, { "Content-Type": "application/json" }),
        body: JSON.stringify({ updatedAt: 1, payload: "theme=auto\n" }),
      }),
    );
    const { settings } = (await backInTime.json()) as { settings: { syncedAt: number } };
    assert.ok(settings.syncedAt > first.cursor);
    await putPin("2026-01-02", 1);
    const second = await changes(first.cursor);
    assert.deepEqual(second.pins.map((p) => p.date), ["2026-01-02"]);
    assert.ok(second.pins[0].syncedAt > settings.syncedAt);
  });

  it("proxies the NetEase lyrics search only for a signed-in caller, with the global fetch", async () => {
    const { call, token } = createSqliteTestHarness();
    const url = (q: string) => `https://sync.example/v1/lyrics/netease?q=${encodeURIComponent(q)}`;
    assert.equal((await call(new Request(url("不渡")))).status, 401);
    assert.equal((await call(new Request(url("  "), { headers: authHeaders(token) }))).status, 400);
    assert.equal((await call(new Request(url("字".repeat(201)), { headers: authHeaders(token) }))).status, 400);
    const asked: string[] = [];
    const real = globalThis.fetch;
    globalThis.fetch = async (input: string | URL | Request) => {
      const u = String(input);
      asked.push(u);
      if (u.includes("/search/get")) return Response.json({ code: 200, result: { songs: [{ id: 1, name: "不渡", artists: [{ name: "大川" }] }] } });
      return Response.json({ lrc: { lyric: "[00:01.00]不渡" } });
    };
    try {
      const res = await call(new Request(url("不渡"), { headers: authHeaders(token) }));
      assert.equal(res.status, 200);
      assert.deepEqual(((await res.json()) as { hits: unknown }).hits, [{ id: 1, title: "不渡", artist: "大川", lyric: "[00:01.00]不渡" }]);
      assert.ok(asked.every((u) => u.startsWith("https://music.163.com/api/")));
    } finally {
      globalThis.fetch = real;
    }
  });

  it("returns 400 for malformed percent-escapes", async () => {
    const { call, token } = createSqliteTestHarness();
    const res = await call(
      new Request("https://sync.example/v1/days/%zz", { headers: authHeaders(token) }),
    );
    assert.equal(res.status, 400);
  });

  it("rejects a day write based on a version that is no longer current", async () => {
    const { call, token, rawDb, db } = createSqliteTestHarness();
    const putDay = (updatedAt: number, itemsJson: string, baseUpdatedAt: number | null) =>
      call(
        new Request("https://sync.example/v1/days/2026-11-30", {
          method: "PUT",
          headers: authHeaders(token, { "Content-Type": "application/json" }),
          body: JSON.stringify({ updatedAt, itemsJson, baseUpdatedAt }),
        }),
      );
    const row = () =>
      rawDb.prepare("SELECT updated_at, items_json FROM days WHERE date = '2026-11-30'").get() as {
        updated_at: number;
        items_json: string;
      };
    assert.equal((await putDay(100, '["t0"]', null)).status, 200);

    // Device A edits on top of t0 and wins.
    assert.equal((await putDay(200, '["a"]', 100)).status, 200);
    // Device B edited t0 offline with a LATER clock: still a conflict, because B started from t0.
    assert.equal((await putDay(300, '["b"]', 100)).status, 409);
    // A device that never saw the day cannot overwrite it either.
    assert.equal((await putDay(400, '["c"]', null)).status, 409);
    assert.deepEqual([row().updated_at, row().items_json], [200, '["a"]']);

    // A concurrent write landing between the pre-check and the write is caught by the SQL guard.
    const realGet = db.get;
    db.get = async <T,>(sql: string, params?: readonly unknown[]) => {
      const found = await realGet.call(db, sql, params);
      db.get = realGet;
      rawDb.prepare("UPDATE days SET updated_at = 250, items_json = '[\"race\"]' WHERE date = '2026-11-30'").run();
      return found as T | null;
    };
    assert.equal((await putDay(500, '["late"]', 200)).status, 409);
    assert.deepEqual([row().updated_at, row().items_json], [250, '["race"]']);
  });

  it("pairs a browser through the app and lets it edit days, media, and pins", async () => {
    const { call, token, rewindClock, map } = createSqliteTestHarness();
    const post = (p: string, body: unknown, headers: Record<string, string> = {}) =>
      call(new Request(`https://sync.example${p}`, {
        method: "POST",
        headers: { "Content-Type": "application/json", ...headers },
        body: JSON.stringify(body),
      }));

    const start = await (await post("/web/pair", {})).json() as { code: string; pollSecret: string };
    assert.match(start.code, /^[0-9a-f]{32}$/);

    const pending = await post("/web/pair/poll", start);
    assert.equal(pending.status, 202);
    assert.equal((await post("/web/pair/poll", { ...start, pollSecret: "0".repeat(64) })).status, 410);

    // Approval needs the sync token; a cookie or nothing is refused.
    assert.equal((await post("/v1/web/approve", { code: start.code })).status, 401);
    const approve = await post("/v1/web/approve", { code: start.code, density: 2 }, authHeaders(token));
    assert.equal(approve.status, 200);

    const done = await post("/web/pair/poll", start);
    assert.equal(done.status, 200);
    assert.equal(((await done.json()) as { density: number }).density, 2);
    const cookie = done.headers.get("Set-Cookie")!.split(";")[0];
    // The approval is spent: a second poll gets nothing.
    assert.equal((await post("/web/pair/poll", start)).status, 410);

    const read = (p: string, init: RequestInit = {}) =>
      call(new Request(`https://sync.example${p}`, { ...init, headers: { Cookie: cookie } }));
    assert.equal((await read("/v1/changes?since=0")).status, 200);
    assert.equal((await read("/v1/settings", { method: "PUT", body: "{}" })).status, 401);
    assert.equal((await read("/v1/web/sessions", { method: "DELETE" })).status, 401);

    // A browser edits a day like the app does. A text-only change keeps the app's version for the
    // tablet's merge; anything else counts as an app write.
    const inkBytes = new Uint8Array([0x41, 0x44, 0x49, 0x31, 9]);
    const inkSha = sha256Hex(inkBytes);
    const { r2Key } = await (await call(new Request(`https://sync.example/v1/days/2026-12-01/ink?sha256=${inkSha}`, {
      method: "PUT", headers: authHeaders(token), body: inkBytes,
    }))).json() as { r2Key: string };
    const sticker = '[{"id":"s","kind":"sticker","ref":"star","label":"","x":1.5,"y":2,"width":3,"height":4}]';
    const appPut = await call(new Request("https://sync.example/v1/days/2026-12-01", {
      method: "PUT",
      headers: authHeaders(token, { "Content-Type": "application/json" }),
      body: JSON.stringify({ updatedAt: 10, inkR2Key: r2Key, inkSha256: inkSha, inkBytes: 5, itemsJson: sticker, baseUpdatedAt: null }),
    }));
    assert.equal(appPut.status, 200);
    const webPut = (body: unknown) => call(new Request("https://sync.example/v1/days/2026-12-01", {
      method: "PUT",
      headers: { Cookie: cookie, "Content-Type": "application/json" },
      body: JSON.stringify(body),
    }));
    type Day = { deleted: boolean; inkR2Key: string; itemsJson: string; appUpdatedAt: number };
    const dayOf = async (res: Response) => ((await res.json()) as { day: Day }).day;
    const textItem = { id: "t", kind: "text", ref: "lora|24|ff984631", label: "hello", x: 10, y: 64, width: 300, height: 64, rotation: 0 };
    const ink = { inkR2Key: r2Key, inkSha256: inkSha, inkBytes: 5 };
    // Same sticker, re-serialised by the browser, plus a text item.
    const text = JSON.stringify([...JSON.parse(sticker), textItem]);
    assert.equal((await webPut({ updatedAt: 20, ...ink, itemsJson: "{oops", baseUpdatedAt: 10 })).status, 400);
    assert.equal((await webPut({ updatedAt: 20, ...ink, itemsJson: JSON.stringify([{ ...textItem, x: "1" }]), baseUpdatedAt: 10 })).status, 400);
    // A media item's ref is a file name in the day's media folder, never a path out of it.
    const escape = { ...textItem, kind: "photo", ref: "../settings.txt" };
    assert.equal((await webPut({ updatedAt: 20, ...ink, itemsJson: JSON.stringify([escape]), baseUpdatedAt: 10 })).status, 400);
    // "." would name the media folder itself.
    assert.equal((await webPut({ updatedAt: 20, ...ink, itemsJson: JSON.stringify([{ ...escape, ref: "." }]), baseUpdatedAt: 10 })).status, 400);
    assert.equal((await webPut({ updatedAt: 20, ...ink, itemsJson: JSON.stringify([{ ...textItem, kind: "poster" }]), baseUpdatedAt: 10 })).status, 400);
    const typed = await webPut({ updatedAt: 20, ...ink, itemsJson: text, baseUpdatedAt: 10 });
    assert.equal(typed.status, 200);
    const day = await dayOf(typed);
    assert.deepEqual([day.deleted, day.inkR2Key, day.itemsJson, day.appUpdatedAt], [false, r2Key, text, 10]);
    assert.equal((await webPut({ updatedAt: 30, ...ink, itemsJson: sticker, baseUpdatedAt: 10 })).status, 409);
    // Dropping the sticker is the browser's own edit: an app write from then on.
    const unstuck = await dayOf(await webPut({ updatedAt: 25, ...ink, itemsJson: JSON.stringify([textItem]), baseUpdatedAt: 20 }));
    assert.equal(unstuck.appUpdatedAt, 25);
    // New ink with the same items is not text-only either, and the replaced ink blob is deleted.
    const inkBytes2 = new Uint8Array([0x41, 0x44, 0x49, 0x31, 7]);
    const inkSha2 = sha256Hex(inkBytes2);
    const { r2Key: r2Key2 } = await (await read(`/v1/days/2026-12-01/ink?sha256=${inkSha2}`, { method: "PUT", body: inkBytes2 })).json() as { r2Key: string };
    const inked = await dayOf(await webPut({
      updatedAt: 27, inkR2Key: r2Key2, inkSha256: inkSha2, inkBytes: 5, itemsJson: JSON.stringify([textItem]), baseUpdatedAt: 25,
    }));
    assert.deepEqual([inked.inkR2Key, inked.appUpdatedAt], [r2Key2, 27]);
    assert.equal(map.has(r2Key), false, "the old ink blob is gone");
    // The browser uploads ink and media, sets pins, and deletes the day.
    assert.equal((await read(`/v1/days/2026-12-01/ink?sha256=${inkSha}`, { method: "PUT", body: inkBytes })).status, 200);
    assert.equal((await read(`/v1/media/2026-12-01/a.webp?updatedAt=30&sha256=${inkSha}`, { method: "PUT", body: inkBytes })).status, 200);
    assert.equal((await read("/v1/pins/2026-12-01", { method: "PUT", body: JSON.stringify({ updatedAt: 30, pinCode: 2 }) })).status, 200);
    const gone = await dayOf(await webPut({ updatedAt: 40, deleted: true, baseUpdatedAt: 27 }));
    assert.equal(gone.deleted, true);

    // The app can sign every browser out.
    const revoke = await call(new Request("https://sync.example/v1/web/sessions", {
      method: "DELETE",
      headers: authHeaders(token),
    }));
    assert.equal(revoke.status, 200);
    assert.equal((await read("/v1/changes?since=0")).status, 401);

    // A code approved after it expired is refused.
    const late = await (await post("/web/pair", {})).json() as { code: string };
    rewindClock(1_700_000_000_000 + 10 * 60 * 1000);
    assert.equal((await post("/v1/web/approve", { code: late.code }, authHeaders(token))).status, 404);
  });
});

// Web companion sign-in: the browser asks for a pairing code and shows it as a QR code. The
// Android app scans it and approves the code with the sync token. The browser, which alone
// knows the poll secret, then trades the approved code for a session cookie that may do what the app
// does with days, media, and pins, but not change settings or sign-ins (see webAllowed in sync.ts).
import type { SqlDb } from "./sync.ts";

export const SESSION_COOKIE = "diary_web";
export const PAIRING_TTL_MS = 5 * 60 * 1000;
export const SESSION_TTL_MS = 30 * 24 * 60 * 60 * 1000;
const MAX_PENDING_PAIRINGS = 20;
const HEX64_RE = /^[0-9a-f]{64}$/;
const CODE_RE = /^[0-9a-f]{32}$/;

function randomHex(bytes: number): string {
  const buf = crypto.getRandomValues(new Uint8Array(bytes));
  return Array.from(buf, (b) => b.toString(16).padStart(2, "0")).join("");
}

async function sha256Hex(text: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return Array.from(new Uint8Array(digest), (b) => b.toString(16).padStart(2, "0")).join("");
}

function json(body: unknown, status = 200, extra: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json; charset=utf-8", "Cache-Control": "no-store", ...extra },
  });
}

async function readJson(request: Request): Promise<Record<string, unknown> | null> {
  const text = await request.text();
  if (text.length > 4096) return null;
  try {
    const parsed = JSON.parse(text);
    return parsed && typeof parsed === "object" ? parsed : null;
  } catch {
    return null;
  }
}

function sessionToken(request: Request): string | null {
  const cookie = request.headers.get("Cookie") ?? "";
  for (const part of cookie.split(";")) {
    const [name, value] = part.trim().split("=");
    if (name === SESSION_COOKIE && value && HEX64_RE.test(value)) return value;
  }
  return null;
}

function sessionCookie(token: string, maxAgeSeconds: number): string {
  return `${SESSION_COOKIE}=${token}; Path=/; HttpOnly; Secure; SameSite=Strict; Max-Age=${maxAgeSeconds}`;
}

export async function hasWebSession(request: Request, db: SqlDb, now: number): Promise<boolean> {
  const token = sessionToken(request);
  if (!token) return false;
  const row = await db.get<{ expires_at: number }>(
    "SELECT expires_at FROM web_sessions WHERE token_hash = ?",
    [await sha256Hex(token)],
  );
  return !!row && row.expires_at > now;
}

/** Public routes under /web/: start a pairing, poll it, sign out. */
export async function handleWebPublic(request: Request, db: SqlDb, now: number): Promise<Response> {
  const path = new URL(request.url).pathname;
  if (request.method !== "POST") return json({ error: "Method not allowed" }, 405);

  if (path === "/web/pair") {
    await db.run("DELETE FROM web_pairings WHERE created_at < ?", [now - PAIRING_TTL_MS]);
    await db.run("DELETE FROM web_sessions WHERE expires_at < ?", [now]);
    // Anyone can reach this route, so bound how many rows it can create.
    const pending = await db.get<{ n: number }>("SELECT COUNT(*) AS n FROM web_pairings");
    if ((pending?.n ?? 0) >= MAX_PENDING_PAIRINGS) return json({ error: "Too many pending pairings" }, 429);
    const code = randomHex(16);
    const pollSecret = randomHex(32);
    await db.run(
      "INSERT INTO web_pairings (code, poll_secret_hash, created_at) VALUES (?, ?, ?)",
      [code, await sha256Hex(pollSecret), now],
    );
    return json({ code, pollSecret, expiresAt: now + PAIRING_TTL_MS });
  }

  if (path === "/web/pair/poll") {
    const body = await readJson(request);
    const code = typeof body?.code === "string" ? body.code : "";
    const secret = typeof body?.pollSecret === "string" ? body.pollSecret : "";
    if (!CODE_RE.test(code) || !HEX64_RE.test(secret)) return json({ error: "Invalid pairing" }, 400);
    const row = await db.get<{ poll_secret_hash: string; created_at: number; approved: number; density: number | null }>(
      "SELECT poll_secret_hash, created_at, approved, density FROM web_pairings WHERE code = ?",
      [code],
    );
    if (!row || row.poll_secret_hash !== (await sha256Hex(secret)) || row.created_at < now - PAIRING_TTL_MS) {
      return json({ error: "Pairing expired" }, 410);
    }
    if (!row.approved) return json({ approved: false }, 202);
    // One approval yields one session: the row goes before the cookie is issued.
    const deleted = await db.run("DELETE FROM web_pairings WHERE code = ? AND approved = 1", [code]);
    if (!deleted) return json({ error: "Pairing expired" }, 410);
    const token = randomHex(32);
    await db.run(
      "INSERT INTO web_sessions (token_hash, created_at, expires_at) VALUES (?, ?, ?)",
      [await sha256Hex(token), now, now + SESSION_TTL_MS],
    );
    return json({ approved: true, density: row.density }, 200, {
      "Set-Cookie": sessionCookie(token, SESSION_TTL_MS / 1000),
    });
  }

  if (path === "/web/logout") {
    const token = sessionToken(request);
    if (token) await db.run("DELETE FROM web_sessions WHERE token_hash = ?", [await sha256Hex(token)]);
    return json({ ok: true }, 200, { "Set-Cookie": sessionCookie("", 0) });
  }

  return json({ error: "Not found" }, 404);
}

/** Bearer-only routes under /v1/web/: the app approves a code or signs out every browser. */
export async function handleWebOwner(request: Request, db: SqlDb, now: number): Promise<Response> {
  const path = new URL(request.url).pathname;
  const method = request.method.toUpperCase();

  if (method === "POST" && path === "/v1/web/approve") {
    const body = await readJson(request);
    const code = typeof body?.code === "string" ? body.code : "";
    const density = typeof body?.density === "number" && body.density > 0 && body.density < 10 ? body.density : null;
    if (!CODE_RE.test(code)) return json({ error: "Invalid code" }, 400);
    const changed = await db.run(
      "UPDATE web_pairings SET approved = 1, density = ? WHERE code = ? AND approved = 0 AND created_at >= ?",
      [density, code, now - PAIRING_TTL_MS],
    );
    return changed ? json({ ok: true }) : json({ error: "Pairing expired" }, 404);
  }

  if (method === "DELETE" && path === "/v1/web/sessions") {
    await db.run("DELETE FROM web_pairings");
    const removed = await db.run("DELETE FROM web_sessions");
    return json({ removed });
  }

  return json({ error: "Not found" }, 404);
}

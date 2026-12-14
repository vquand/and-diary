// Read-only web view of the diary. Signs in by pairing with the Android app (see src/web.ts),
// then reads the same /v1 sync API the app uses, with a session cookie instead of the token.
import { qrSvg } from "./qr.js";
import { decodeInkFile } from "./ink.js";

const main = document.getElementById("main");
const titleEl = document.getElementById("title");
const logoutBtn = document.getElementById("logout");
const PIN_FILES = [null, "star", "heart", "flower", "sun", "important", "cat", "dog", "slime", "dragon", "sunrise", "rain", "mist", "cloud"];
const PAPER_RULE = "#e0d7c6";

let days = null; // Map date -> day DTO
let pins = new Map(); // date -> pin code
let pairRun = 0;
let catalogs = null;

const el = (tag, cls, text) => {
  const node = document.createElement(tag);
  if (cls) node.className = cls;
  if (text != null) node.textContent = text;
  return node;
};

function show(...nodes) {
  main.replaceChildren(...nodes);
}

class AuthError extends Error {}

async function get(path) {
  const res = await fetch(path, { credentials: "same-origin" });
  if (res.status === 401) throw new AuthError();
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  return res;
}

async function post(path, body) {
  return fetch(path, {
    method: "POST",
    credentials: "same-origin",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body ?? {}),
  });
}

// ---- Pairing -------------------------------------------------------------------------------

async function pair() {
  const run = ++pairRun;
  days = null;
  logoutBtn.hidden = true;
  titleEl.textContent = "";
  const res = await post("/web/pair");
  if (!res.ok) {
    show(el("p", "muted", res.status === 429 ? "Too many sign-in attempts. Try again in a few minutes." : `Could not start sign-in (HTTP ${res.status}).`));
    return;
  }
  const { code, pollSecret, expiresAt } = await res.json();
  const box = el("div", "pair");
  const qr = el("div");
  qr.innerHTML = qrSvg(`diary-pair:${code}`);
  qr.firstElementChild.setAttribute("role", "img");
  qr.firstElementChild.setAttribute("aria-label", "Sign-in QR code");
  box.append(
    el("h1", null, "Open your diary"),
    el("p", null, "On your tablet, open Diary → Settings → Cloud sync → Sign in a browser, and scan this code."),
    qr,
    el("p", "muted", "Check that the app shows the same code:"),
    el("p", "check", code.slice(0, 6).toUpperCase()),
  );
  show(box);

  while (run === pairRun) {
    await new Promise((r) => setTimeout(r, 2000));
    if (run !== pairRun) return;
    if (Date.now() > expiresAt) return pair();
    const poll = await post("/web/pair/poll", { code, pollSecret }).catch(() => null);
    if (!poll || poll.status === 202) continue;
    if (poll.status === 200) {
      const { density } = await poll.json();
      if (density) localStorage.setItem("density", String(density));
      return route();
    }
    return pair();
  }
}

// ---- Calendar ------------------------------------------------------------------------------

async function load() {
  const changes = await (await get("/v1/changes?since=0")).json();
  days = new Map();
  for (const d of changes.days) if (!d.deleted && (d.inkR2Key || d.itemsJson)) days.set(d.date, d);
  pins = new Map();
  for (const p of changes.pins) if (!p.deleted && p.pinCode) pins.set(p.date, p.pinCode);
}

function pinImg(code) {
  const name = PIN_FILES[code];
  if (!name) return null;
  const img = el("img");
  img.src = `/art/stickers/${name}.webp`;
  img.alt = name;
  return img;
}

function showCalendar() {
  titleEl.textContent = "";
  const months = new Set([...days.keys(), ...pins.keys()].map((d) => d.slice(0, 7)));
  if (!months.size) {
    show(el("p", "muted", "No synced days yet. Sync from the app, then reload."));
    return;
  }
  const wrap = el("div", "months");
  for (const ym of [...months].sort().reverse()) {
    const [y, m] = ym.split("-").map(Number);
    const box = el("section", "month");
    box.append(el("h2", null, new Date(y, m - 1, 1).toLocaleDateString(undefined, { month: "long", year: "numeric" })));
    const grid = el("div", "grid");
    for (const dow of ["Mo", "Tu", "We", "Th", "Fr", "Sa", "Su"]) grid.append(el("span", "dow", dow));
    const lead = (new Date(y, m - 1, 1).getDay() + 6) % 7; // Monday first
    for (let i = 0; i < lead; i++) grid.append(el("span"));
    const count = new Date(y, m, 0).getDate();
    for (let d = 1; d <= count; d++) {
      const date = `${ym}-${String(d).padStart(2, "0")}`;
      const cell = days.has(date) ? el("a", "day", String(d)) : el("span", "day", String(d));
      if (days.has(date)) cell.href = `#${date}`;
      const pin = pins.has(date) && pinImg(pins.get(date));
      if (pin) cell.append(pin);
      grid.append(cell);
    }
    box.append(grid);
    wrap.append(box);
  }
  show(wrap);
}

// ---- Day page ------------------------------------------------------------------------------

async function loadCatalogs() {
  if (catalogs) return catalogs;
  const [stickers, washi] = await Promise.all(
    ["/art/stickers/catalog.json", "/art/washi/catalog.json"].map((p) => fetch(p).then((r) => (r.ok ? r.json() : {})).catch(() => ({}))),
  );
  catalogs = {
    stickers: new Map((stickers.stickers ?? []).map((s) => [s.id, s])),
    washi: new Map((washi.tapes ?? []).map((t) => [t.id, t])),
  };
  return catalogs;
}

const mediaUrl = (date, ref) => `/v1/media/${date}/${encodeURIComponent(ref)}`;

function itemNode(item, date, cat, k, density) {
  const node = el("div", "item");
  const s = node.style;
  s.left = `${item.x * k}px`;
  s.top = `${item.y * k}px`;
  s.width = `${item.width * k}px`;
  s.height = `${item.height * k}px`;
  s.fontSize = `${14 * density * k}px`;
  if (item.rotation) s.transform = `rotate(${item.rotation}deg)`;
  const card = (title, sub) => {
    node.classList.add("card");
    node.append(el("strong", null, title));
    if (sub) node.append(el("small", null, sub));
  };
  const duration = (ms) => (ms > 0 ? `${Math.floor(ms / 60000)}:${String(Math.floor(ms / 1000) % 60).padStart(2, "0")}` : "");

  switch (item.kind) {
    case "sticker": {
      const spec = cat.stickers.get(item.ref);
      if (spec?.sheet) {
        s.backgroundImage = `url("/art/stickers/${spec.sheet}")`;
        s.backgroundSize = `${spec.cols * 100}% ${spec.rows * 100}%`;
        s.backgroundPosition = `${(spec.col / Math.max(1, spec.cols - 1)) * 100}% ${(spec.row / Math.max(1, spec.rows - 1)) * 100}%`;
      } else if (spec?.file) {
        const img = el("img");
        img.src = `/art/stickers/${spec.file}`;
        img.alt = spec.label ?? "";
        node.append(img);
      }
      break;
    }
    case "photo": {
      const img = el("img");
      img.src = mediaUrl(date, item.ref);
      img.alt = item.label || "Photo";
      img.loading = "lazy";
      node.append(img);
      break;
    }
    case "video": {
      const video = el("video");
      video.src = mediaUrl(date, item.ref);
      video.controls = true;
      video.preload = "metadata";
      node.append(video);
      break;
    }
    case "audio": {
      card(item.label || "Audio", duration(item.durationMs));
      const audio = el("audio");
      audio.src = mediaUrl(date, item.ref);
      audio.controls = true;
      audio.preload = "none";
      node.append(audio);
      break;
    }
    case "washi_tape": {
      const tape = cat.washi.get(item.ref);
      if (tape) {
        s.backgroundImage = `url("/art/washi/${tape.file}")`;
        s.backgroundRepeat = "repeat-x";
        s.backgroundSize = "auto 100%";
        s.opacity = tape.hasTransparency ? "1" : String(238 / 255);
      }
      break;
    }
    case "hanzi":
      card(item.label || "Hanzi", item.score > 0 ? `${item.score}%` : "");
      break;
    case "song":
      card(`♪ ${item.label || "Song"}`, `${item.durationMs} 字${item.score > 0 ? ` · ${item.score}%` : ""}`);
      break;
    case "contour":
      card(item.label || "Contour");
      break;
    default:
      card(item.label || item.kind);
  }
  return node;
}

function drawStrokes(ctx, strokes) {
  ctx.lineCap = "round";
  ctx.lineJoin = "round";
  for (const { color, size, points } of strokes) {
    ctx.strokeStyle = color;
    ctx.fillStyle = color;
    // shortcut: approximates the app's pressure pen and brushes with pressure-scaled round segments.
    const width = (p) => size * (p < 0 ? 1 : 0.35 + 0.65 * p);
    if (points.length === 1) {
      ctx.beginPath();
      ctx.arc(points[0].x, points[0].y, width(points[0].p) / 2, 0, Math.PI * 2);
      ctx.fill();
      continue;
    }
    for (let i = 1; i < points.length; i++) {
      const a = points[i - 1];
      const b = points[i];
      ctx.lineWidth = width((a.p + b.p) / 2);
      ctx.beginPath();
      ctx.moveTo(a.x, a.y);
      ctx.lineTo(b.x, b.y);
      ctx.stroke();
    }
  }
}

async function showDay(date) {
  const day = days.get(date);
  titleEl.textContent = new Date(`${date}T00:00`).toLocaleDateString(undefined, { weekday: "long", year: "numeric", month: "long", day: "numeric" });
  if (!day) {
    show(el("p", "muted", "Nothing written on this day."));
    return;
  }
  show(el("p", "muted", "Loading…"));
  const density = Number(localStorage.getItem("density")) || 2;
  let items = [];
  try {
    items = day.itemsJson ? JSON.parse(day.itemsJson) : [];
  } catch {
    items = [];
  }
  const [strokes, cat] = await Promise.all([
    day.inkR2Key ? get(`/v1/days/${date}/ink`).then((r) => r.arrayBuffer()).then(decodeInkFile) : [],
    loadCatalogs(),
  ]);
  if (location.hash.slice(1) !== date) return; // navigated away while loading

  // Page coordinates are the tablet's pixels; fit them to this window, never above 1 dp = 1 CSS px.
  let maxX = 0;
  let maxY = 0;
  for (const it of items) {
    maxX = Math.max(maxX, it.x + it.width);
    maxY = Math.max(maxY, it.y + it.height);
  }
  for (const st of strokes) {
    for (const p of st.points) {
      maxX = Math.max(maxX, p.x + st.size);
      maxY = Math.max(maxY, p.y + st.size);
    }
  }
  const pageW = Math.max(maxX + 32 * density, 600 * density);
  const pageH = maxY + 96 * density;
  const k = Math.min(1 / density, (main.clientWidth - 32) / pageW);

  const sheet = el("div", "sheet");
  sheet.style.width = `${pageW * k}px`;
  sheet.style.height = `${pageH * k}px`;
  for (const it of items) sheet.append(itemNode(it, date, cat, k, density));

  // Ruled lines sit under the items and ink over them, as on the tablet.
  const layer = (draw) => {
    const canvas = el("canvas");
    const dpr = window.devicePixelRatio || 1;
    canvas.width = Math.ceil(pageW * k * dpr);
    canvas.height = Math.ceil(pageH * k * dpr);
    canvas.style.width = `${pageW * k}px`;
    canvas.style.height = `${pageH * k}px`;
    const ctx = canvas.getContext("2d");
    ctx.scale(k * dpr, k * dpr);
    draw(ctx);
    return canvas;
  };
  sheet.prepend(layer((ctx) => {
    ctx.strokeStyle = PAPER_RULE;
    ctx.lineWidth = density;
    for (let y = 32 * density; y < pageH; y += 32 * density) {
      ctx.beginPath();
      ctx.moveTo(0, y);
      ctx.lineTo(pageW, y);
      ctx.stroke();
    }
  }));
  sheet.append(layer((ctx) => drawStrokes(ctx, strokes)));

  const wrap = el("div", "sheet-wrap");
  wrap.append(sheet);
  show(wrap);
}

// ---- Routing -------------------------------------------------------------------------------

async function route() {
  pairRun++;
  try {
    if (!days) await load();
    logoutBtn.hidden = false;
    const date = location.hash.slice(1);
    if (/^\d{4}-\d{2}-\d{2}$/.test(date)) await showDay(date);
    else showCalendar();
  } catch (error) {
    if (error instanceof AuthError) return pair();
    show(el("p", "muted", `Could not load the diary: ${error.message}`));
  }
}

logoutBtn.addEventListener("click", async () => {
  await post("/web/logout").catch(() => null);
  localStorage.removeItem("density");
  pair();
});
window.addEventListener("hashchange", route);
route();

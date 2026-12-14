// Web view of the diary: reads every synced day and lets you type text onto a page. Signs in by pairing with the Android app (see src/web.ts),
// then reads the same /v1 sync API the app uses, with a session cookie instead of the token.
import { qrSvg } from "./qr.js";
import { decodeInkFile } from "./ink.js";

const main = document.getElementById("main");
const titleEl = document.getElementById("title");
const logoutBtn = document.getElementById("logout");
const PIN_FILES = [null, "star", "heart", "flower", "sun", "important", "cat", "dog", "slime", "dragon", "sunrise", "rain", "mist", "cloud"];
const PAPER_RULE = "#e0d7c6";

let days = null; // Map date -> day DTO, deleted rows included (their updatedAt is the write base)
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
  days = new Map(changes.days.map((d) => [d.date, d]));
  pins = new Map();
  for (const p of changes.pins) if (!p.deleted && p.pinCode) pins.set(p.date, p.pinCode);
}

const hasEntry = (date) => {
  const d = days.get(date);
  return !!d && !d.deleted && !!(d.inkR2Key || d.itemsJson);
};

const isoDate = (d) => `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`;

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
  const today = isoDate(new Date());
  const entries = [...days.keys()].filter(hasEntry);
  // Today's month is always there, so there is somewhere to start typing.
  const months = new Set([today, ...entries, ...pins.keys()].map((d) => d.slice(0, 7)));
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
      const cell = el("a", "day", String(d));
      cell.href = `#${date}`;
      if (hasEntry(date)) cell.classList.add("has");
      if (date === today) cell.classList.add("today");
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
  node.dataset.kind = item.kind;
  node.dataset.id = item.id;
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
    case "text":
      node.classList.add("text");
      node.textContent = item.label;
      applyTextStyle(node, parseStyle(item.ref), density, k);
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

// Typed text. The style lives in the item's `ref` as `font|sizeDp|AARRGGBB`; the app's TextStyle
// reads the same format and PaperItemRenderer.drawTextItem uses the same metrics.
const RULE_DP = 32;
const FONTS = [["", "System"], ["patrick_hand", "Patrick Hand"], ["dancing_script", "Dancing Script"], ["lora", "Lora"], ["mali", "Mali"]];
const SIZES = [16, 20, 24, 32, 40];
const DEFAULT_COLOR = "302e29";
// The app's ink swatches (BrushBank.INK_SWATCHES).
const SWATCHES = ["272320", "283948", "984631", "245850", "36496e", "986315", "765499", "6e4b3a"];

function parseStyle(ref) {
  const [font = "", size = "", color = ""] = String(ref || "").split("|");
  const n = Number(size);
  return {
    font: FONTS.some(([id]) => id === font) ? font : "",
    size: n >= 8 && n <= 96 ? n : 20,
    color: /^[0-9a-f]{8}$/i.test(color) ? color.slice(2).toLowerCase() : DEFAULT_COLOR,
  };
}

const styleRef = (st) => `${st.font}|${st.size}|ff${st.color}`;
const lineDp = (size) => RULE_DP * Math.max(1, Math.ceil((size * 1.3) / RULE_DP));
const fontFamily = (font) => (font ? `"Diary ${font}", system-ui, sans-serif` : "system-ui, sans-serif");

function applyTextStyle(node, st, density, k) {
  Object.assign(node.style, {
    fontFamily: fontFamily(st.font),
    fontSize: `${st.size * density * k}px`,
    lineHeight: `${lineDp(st.size) * density * k}px`,
    color: `#${st.color}`,
  });
}

function lastStyle() {
  return parseStyle(localStorage.getItem("textStyle"));
}

function parseItems(day) {
  if (!day || day.deleted || !day.itemsJson) return [];
  try {
    const items = JSON.parse(day.itemsJson);
    return Array.isArray(items) ? items : [];
  } catch {
    return [];
  }
}

async function sha256Hex(text) {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return Array.from(new Uint8Array(digest), (b) => b.toString(16).padStart(2, "0")).join("");
}

/**
 * Writes the day's items as `mutate` changes them. The server keeps the ink and only accepts a
 * write based on the version it holds, so on a conflict this re-applies `mutate` to the newer copy.
 */
async function saveItems(date, mutate) {
  for (let attempt = 0; attempt < 3; attempt++) {
    const row = days.get(date) ?? null;
    const items = mutate(parseItems(row));
    const itemsJson = items.length ? JSON.stringify(items) : null;
    const res = await fetch(`/v1/days/${date}`, {
      method: "PUT",
      credentials: "same-origin",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        updatedAt: Math.max(Date.now(), (row?.updatedAt ?? 0) + 1),
        itemsJson,
        itemsSha256: itemsJson ? await sha256Hex(itemsJson) : null,
        baseUpdatedAt: row ? row.updatedAt : null,
      }),
    });
    if (res.status === 401) throw new AuthError();
    const body = await res.json().catch(() => ({}));
    if (body.day) days.set(date, body.day);
    if (res.ok) return;
    if (res.status !== 409) throw new Error(body.error || `HTTP ${res.status}`);
  }
  throw new Error("The page kept changing on another device. Try again.");
}

async function showDay(date) {
  titleEl.textContent = new Date(`${date}T00:00`).toLocaleDateString(undefined, { weekday: "long", year: "numeric", month: "long", day: "numeric" });
  show(el("p", "muted", "Loading…"));
  const density = Number(localStorage.getItem("density")) || 2;
  const day = days.get(date);
  const [strokes, cat] = await Promise.all([
    day && !day.deleted && day.inkR2Key ? get(`/v1/days/${date}/ink`).then((r) => r.arrayBuffer()).then(decodeInkFile) : [],
    loadCatalogs(),
  ]);
  if (location.hash.slice(1) !== date) return; // navigated away while loading
  renderDay(date, strokes, cat, density);
}

function renderDay(date, strokes, cat, density) {
  const items = parseItems(days.get(date));
  const rerender = () => renderDay(date, strokes, cat, density);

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
  const avail = main.clientWidth - 32;
  const pageW = Math.max(maxX + 32 * density, 600 * density, avail * density);
  const k = Math.min(1 / density, avail / pageW);
  // Leave room below the content to type.
  const pageH = Math.max(maxY + 96 * density, (window.innerHeight - 140) / k);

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

  const status = el("p", "muted", "Click the page to type, or click your text to change it. Ctrl+Enter or clicking away saves; Esc cancels.");
  let editing = false;

  const openEditor = (item, x, y) => {
    editing = true;
    const st = item ? parseStyle(item.ref) : lastStyle();
    const box = el("div", "editor-box");
    const ta = el("textarea", "editor");
    ta.setAttribute("aria-label", "Text on the page");
    ta.value = item?.label ?? "";
    if (!item) x = Math.max(0, Math.min(x, pageW - 176 * density)); // room for the minimum width
    const width = item ? item.width * k : Math.max(160 * density * k, Math.min(480 * density * k, pageW * k - x * k - 16 * density * k));
    box.style.left = `${x * k}px`;
    box.style.top = `${y * k}px`;
    ta.style.width = `${width}px`;
    const grow = () => {
      const line = lineDp(st.size) * density * k;
      ta.style.height = "0";
      ta.style.height = `${Math.max(1, Math.ceil((ta.scrollHeight - 1) / line)) * line}px`;
    };
    const restyle = () => {
      applyTextStyle(ta, st, density, k);
      grow();
      if (st.font) document.fonts.load(`16px ${fontFamily(st.font)}`).then(grow, () => {});
      if (!item) localStorage.setItem("textStyle", styleRef(st));
    };

    // Style bar above the text: font, size, colour.
    const bar = el("div", "style-bar");
    const fontSel = el("select");
    fontSel.setAttribute("aria-label", "Font");
    for (const [id, name] of FONTS) {
      const opt = el("option", null, name);
      opt.value = id;
      opt.style.fontFamily = fontFamily(id);
      fontSel.append(opt);
    }
    fontSel.value = st.font;
    const sizeSel = el("select");
    sizeSel.setAttribute("aria-label", "Size");
    for (const n of new Set([...SIZES, st.size])) {
      const opt = el("option", null, String(n));
      opt.value = String(n);
      sizeSel.append(opt);
    }
    sizeSel.value = String(st.size);
    const custom = el("input");
    custom.type = "color";
    custom.setAttribute("aria-label", "Custom colour");
    custom.value = `#${st.color}`;
    const swatches = SWATCHES.map((hex) => {
      const b = el("button", "swatch");
      b.type = "button";
      b.style.background = `#${hex}`;
      b.setAttribute("aria-label", `Colour #${hex}`);
      // Keep focus (and the caret) in the text while picking a colour.
      b.addEventListener("mousedown", (e) => e.preventDefault());
      b.addEventListener("click", () => {
        st.color = hex;
        custom.value = `#${hex}`;
        restyle();
      });
      return b;
    });
    fontSel.addEventListener("change", () => { st.font = fontSel.value; restyle(); ta.focus(); });
    sizeSel.addEventListener("change", () => { st.size = Number(sizeSel.value); restyle(); ta.focus(); });
    custom.addEventListener("input", () => { st.color = custom.value.slice(1).toLowerCase(); restyle(); });
    bar.append(fontSel, sizeSel, ...swatches, custom);
    if (y * k < 48) bar.classList.add("below"); // no room above the first line

    if (item) sheet.querySelector(`[data-id="${CSS.escape(item.id)}"]`)?.remove();
    box.append(bar, ta);
    sheet.append(box);
    restyle();
    ta.focus();

    let done = false;
    const finish = async (save) => {
      if (done) return;
      done = true;
      const text = ta.value.replace(/\s+$/, "");
      const ref = styleRef(st);
      if (!save || (text === (item?.label ?? "") && (!item || ref === styleRef(parseStyle(item.ref))))) return rerender();
      const size = { width: Math.round(width / k), height: Math.round(ta.offsetHeight / k) };
      ta.disabled = true;
      status.textContent = "Saving…";
      try {
        await saveItems(date, (list) => {
          const at = item ? list.findIndex((it) => it.id === item.id) : -1;
          if (at >= 0 && !text) list.splice(at, 1);
          else if (at >= 0) list[at] = { ...list[at], ref, label: text, ...size };
          else if (text) {
            list.push({ id: item?.id ?? crypto.randomUUID(), kind: "text", ref, label: text, durationMs: 0, x: Math.round(x), y: Math.round(y), ...size, rotation: 0, score: 0 });
          }
          return list;
        });
        if (location.hash.slice(1) === date) rerender();
      } catch (error) {
        if (location.hash.slice(1) !== date) return; // navigated away; the day reloads when reopened
        if (error instanceof AuthError) return pair();
        done = false;
        ta.disabled = false;
        ta.focus();
        status.textContent = `Not saved: ${error.message}`;
      }
    };
    ta.addEventListener("input", grow);
    // Leaving the text and its style bar saves; moving between them does not. Focus going nowhere
    // (the colour picker's dialog, another window) is not leaving; a press outside the box is.
    box.addEventListener("focusout", (e) => {
      if (e.relatedTarget && !box.contains(e.relatedTarget)) finish(true);
    });
    const outside = (e) => {
      if (done) return document.removeEventListener("pointerdown", outside, true);
      if (!box.contains(e.target)) finish(true);
    };
    document.addEventListener("pointerdown", outside, true);
    box.addEventListener("keydown", (e) => {
      if (e.key === "Escape") finish(false);
      else if (e.key === "Enter" && (e.ctrlKey || e.metaKey)) finish(true);
    });
  };

  sheet.addEventListener("click", (e) => {
    if (editing) return;
    const hit = e.target.closest(".item");
    if (hit?.dataset.kind === "text") {
      const item = items.find((it) => it.id === hit.dataset.id);
      if (item) openEditor(item, item.x, item.y);
      return;
    }
    if (hit) return; // stickers, photos, media keep their own clicks
    const box = sheet.getBoundingClientRect();
    const x = (e.clientX - box.left) / k;
    const y = Math.floor((e.clientY - box.top) / k / (RULE_DP * density)) * RULE_DP * density; // snap to a ruled line
    openEditor(null, x, y);
  });

  const wrap = el("div", "sheet-wrap");
  wrap.append(sheet);
  show(status, wrap);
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

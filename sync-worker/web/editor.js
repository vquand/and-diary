// The day page in the browser: the app's tools (pen, brushes, eraser, lasso select, text, washi
// tape, stickers, photos, video, audio, undo) on the same .ink and .items the tablet writes.
// Page coordinates are the tablet's pixels (dp × density); the sheet shows them at scale k.
import { argbCss, encodeInkFile, strokeTail, unitLengthOf } from "./ink.js";
import { AuthError, ConflictError, createSaver } from "./saver.js";
import { cleanLyrics, hanCount, searchSongs, songDocument, songLabel } from "./song.js";

export const el = (tag, cls, text) => {
  const node = document.createElement(tag);
  if (cls) node.className = cls;
  if (text != null) node.textContent = text;
  return node;
};

export { AuthError, ConflictError };

const PAPER_RULE = "#e0d7c6";
const RULE_DP = 32;
const HISTORY = 50; // the app keeps 50 undo snapshots too
const MAX_UPLOAD = 100 * 1024 * 1024; // the Cloudflare body limit the app also keeps media under

// The app's ink swatches (BrushBank.INK_SWATCHES).
export const SWATCHES = ["272320", "283948", "984631", "245850", "36496e", "986315", "765499", "6e4b3a"];

// DiaryBrushes / BrushBank: storage kind, default colour, sizes in dp.
const PEN = { kind: 0, color: "283948", size: 2.5, presets: [1.5, 2.5, 5], min: 1, max: 10 };
const SOFT = { kind: 1, color: "272320", size: 12, presets: [7, 12, 20], min: 4, max: 28 };
const BANK = [
  { id: "pencil", label: "Pencil", kind: 16, color: "272320", size: 2.5, min: 1, max: 8 },
  { id: "chinese-ink-brush", label: "Ink brush", kind: 17, color: "272320", size: 9, min: 3, max: 24 },
  { id: "calligraphy-quill", label: "Quill", kind: 18, color: "36496e", size: 11, min: 4, max: 26 },
  { id: "airbrush", label: "Airbrush", kind: 19, color: "272320", size: 22, min: 8, max: 48, opacity: 0.3 },
  { id: "charcoal", label: "Charcoal", kind: 20, color: "272320", size: 13, min: 6, max: 30, opacity: 0.75 },
];
const ERASER = { size: 14, presets: [8, 14, 24], min: 6, max: 32 };
const WASHI = { width: 34, presets: [24, 34, 48] };
const OPACITY = Object.fromEntries(BANK.filter((b) => b.opacity).map((b) => [b.kind, b.opacity]));
// PaperItemKind.isMediaBacked: their ref is a file in the day's media folder.
const MEDIA_KINDS = new Set(["photo", "video", "audio", "contour", "song"]);
// PaperItemKind.isFixedSize: these move and rotate but keep their size.
const FIXED_SIZE = new Set(["audio", "song", "text"]);
// SongCardSize.kt: a song card's size is its height, in dp: title only, a header and one ruled row per lyric line.
const SONG_CARD = { title: 72, titleMax: 84, header: 64, row: 32, compactRows: 4 };

// ---- Typed text: `ref` is `font|sizeDp|AARRGGBB`, read by the app's TextStyle ----------------

export const FONTS = [["", "System"], ["patrick_hand", "Patrick Hand"], ["dancing_script", "Dancing Script"], ["lora", "Lora"], ["mali", "Mali"]];
const TEXT_SIZES = [16, 20, 24, 32, 40];

export function parseStyle(ref) {
  const [font = "", size = "", color = ""] = String(ref || "").split("|");
  const n = Number(size);
  return {
    font: FONTS.some(([id]) => id === font) ? font : "",
    size: n >= 8 && n <= 96 ? n : 20,
    color: /^[0-9a-f]{8}$/i.test(color) ? color.slice(2).toLowerCase() : "302e29",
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

// ---- Tool settings, kept in this browser ----------------------------------------------------

function loadPrefs() {
  let saved = {};
  try {
    saved = JSON.parse(localStorage.getItem("webTools") || "{}");
  } catch {}
  return {
    tool: "pen",
    bankId: "pencil",
    washiId: null,
    washiWidth: WASHI.width,
    color: {}, // tool or bank id -> rrggbb
    size: {}, // tool or bank id -> dp
    ...saved,
  };
}

// ---- Drawing --------------------------------------------------------------------------------

/** Draws a stroke: round segments whose width follows pressure (the app's brushes are richer). */
function drawStroke(ctx, s) {
  const pts = s.points;
  ctx.globalAlpha = OPACITY[s.kind] ?? 1;
  ctx.strokeStyle = ctx.fillStyle = s.color ?? argbCss(s.argb);
  ctx.lineCap = ctx.lineJoin = "round";
  const width = (p) => s.size * (p < 0 ? 1 : 0.35 + 0.65 * p);
  if (pts.length === 1) {
    ctx.beginPath();
    ctx.arc(pts[0].x, pts[0].y, width(pts[0].p) / 2, 0, Math.PI * 2);
    ctx.fill();
  }
  for (let i = 1; i < pts.length; i++) {
    ctx.lineWidth = width((pts[i - 1].p + pts[i].p) / 2);
    ctx.beginPath();
    ctx.moveTo(pts[i - 1].x, pts[i - 1].y);
    ctx.lineTo(pts[i].x, pts[i].y);
    ctx.stroke();
  }
  ctx.globalAlpha = 1;
}

/** "title", "compact" (4 rows, scrolled inside) or "complete" (every row), from the card's height. */
function songMode(height, density) {
  if (height < SONG_CARD.titleMax * density) return "title";
  return height <= (SONG_CARD.header + SONG_CARD.row * SONG_CARD.compactRows + 1) * density ? "compact" : "complete";
}

/** SongCardSize.nextHeight: title, 4 rows, every row, title; 4 rows or fewer skip the 4-row step. */
function songNextHeight(height, lineCount, density) {
  const rows = Math.max(1, lineCount);
  const many = rows > SONG_CARD.compactRows;
  const next = { title: many ? "compact" : "complete", compact: many ? "complete" : "title", complete: "title" }[songMode(height, density)];
  const dpRows = { title: 0, compact: SONG_CARD.compactRows, complete: rows }[next];
  return (next === "title" ? SONG_CARD.title : SONG_CARD.header + SONG_CARD.row * dpRows) * density;
}

const songLines = new Map(); // ref -> Promise<string[]>; each save writes a new ref
const songScroll = new Map(); // item id -> scroll in page px, not saved
function songLinesOf(date, ref) {
  if (!songLines.has(ref)) {
    const p = fetch(mediaUrl(date, ref), { credentials: "same-origin" })
      .then((r) => (r.ok ? r.json() : { lines: [] }))
      .then((doc) => (Array.isArray(doc.lines) ? doc.lines.map(String) : []))
      .catch(() => []);
    p.then((lines) => lines.length || songLines.delete(ref)); // retry a file that has not arrived yet
    songLines.set(ref, p);
  }
  return songLines.get(ref);
}
const songMaxScroll = (item, lines, density) =>
  Math.max(0, lines.length * SONG_CARD.row * density - (item.height - SONG_CARD.header * density));

let measureCtx = null;
/** One lyric line per ruled row, its font shrunk to fit the card's width. */
function fillSongRows(rows, lines, item, k, density) {
  measureCtx ??= document.createElement("canvas").getContext("2d");
  const base = 20 * density * k;
  const avail = Math.max(24, (item.width - 28 * density) * k);
  measureCtx.font = `${base}px system-ui, sans-serif`;
  rows.replaceChildren(...lines.map((line) => {
    const row = el("div", "song-row", line);
    const w = measureCtx.measureText(line).width;
    Object.assign(row.style, {
      height: `${SONG_CARD.row * density * k}px`,
      lineHeight: `${SONG_CARD.row * density * k}px`,
      fontSize: `${w > avail ? (base * avail) / w : base}px`,
      paddingLeft: `${14 * density * k}px`,
    });
    return row;
  }));
  rows.scrollTop = Math.min(songScroll.get(item.id) ?? 0, songMaxScroll(item, lines, density)) * k;
}

const mediaUrl = (date, ref) => `/v1/media/${date}/${encodeURIComponent(ref)}`;
const duration = (ms) => (ms > 0 ? `${Math.floor(ms / 60000)}:${String(Math.floor(ms / 1000) % 60).padStart(2, "0")}` : "");

function stickerArt(node, spec) {
  if (spec?.sheet) {
    Object.assign(node.style, {
      backgroundImage: `url("/art/stickers/${spec.sheet}")`,
      backgroundSize: `${spec.cols * 100}% ${spec.rows * 100}%`,
      backgroundPosition: `${(spec.col / Math.max(1, spec.cols - 1)) * 100}% ${(spec.row / Math.max(1, spec.rows - 1)) * 100}%`,
    });
  } else if (spec?.file) {
    const img = el("img");
    img.src = `/art/stickers/${spec.file}`;
    img.alt = spec.label ?? "";
    node.append(img);
  }
}

function itemNode(item, date, cat, k, density) {
  const node = el("div", "item");
  node.dataset.kind = item.kind;
  node.dataset.id = item.id;
  const card = (title, sub) => {
    node.classList.add("card");
    node.append(el("strong", null, title));
    if (sub) node.append(el("small", null, sub));
  };
  node.style.fontSize = `${14 * density * k}px`;
  switch (item.kind) {
    case "sticker":
      stickerArt(node, cat.stickers.get(item.ref));
      break;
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
      video.preload = "metadata";
      node.append(video, el("span", "play", "▶"));
      break;
    }
    case "audio":
      card(`♫ ${item.label || "Audio"}`, duration(item.durationMs));
      break;
    case "washi_tape": {
      const tape = cat.washi.get(item.ref);
      if (tape) {
        Object.assign(node.style, {
          backgroundImage: `url("/art/washi/${tape.file}")`,
          backgroundRepeat: "repeat-x",
          backgroundSize: "auto 100%",
          opacity: tape.hasTransparency ? "1" : String(238 / 255),
        });
      }
      break;
    }
    case "hanzi":
      card(item.label || "Hanzi", item.score > 0 ? `${item.score}%` : "");
      break;
    case "song": {
      const title = `♪ ${item.label || "Song"}`;
      const sub = `${item.durationMs} 字${item.score > 0 ? ` · ${item.score}%` : ""}`;
      if (songMode(item.height, density) === "title") {
        card(title, sub);
        break;
      }
      node.classList.add("card", "song");
      const head = el("div", "song-head");
      head.style.height = `${SONG_CARD.header * density * k}px`;
      head.append(el("strong", null, title), el("small", null, sub));
      const rows = el("div", "song-rows");
      node.append(head, rows);
      songLinesOf(date, item.ref).then((lines) => fillSongRows(rows, lines, item, k, density));
      break;
    }
    case "text":
      node.classList.add("text");
      node.textContent = item.label;
      applyTextStyle(node, parseStyle(item.ref), density, k);
      break;
    default:
      card(item.label || item.kind);
  }
  placeNode(node, item, k);
  return node;
}

function placeNode(node, it, k) {
  Object.assign(node.style, {
    left: `${it.x * k}px`,
    top: `${it.y * k}px`,
    width: `${it.width * k}px`,
    height: `${it.height * k}px`,
    transform: it.rotation ? `rotate(${it.rotation}deg)` : "",
  });
}

// ---- Geometry -------------------------------------------------------------------------------

function pointInPolygon(x, y, poly) {
  let inside = false;
  for (let i = 0, j = poly.length - 1; i < poly.length; j = i++) {
    const [xi, yi] = poly[i];
    const [xj, yj] = poly[j];
    if (yi > y !== yj > y && x < ((xj - xi) * (y - yi)) / (yj - yi) + xi) inside = !inside;
  }
  return inside;
}

function segmentsCross([ax, ay], [bx, by], [cx, cy], [dx, dy]) {
  const d = (bx - ax) * (dy - cy) - (by - ay) * (dx - cx);
  if (d === 0) return false;
  const t = ((cx - ax) * (dy - cy) - (cy - ay) * (dx - cx)) / d;
  const u = ((cx - ax) * (by - ay) - (cy - ay) * (bx - ax)) / d;
  return t >= 0 && t <= 1 && u >= 0 && u <= 1;
}

function distToSegment(px, py, ax, ay, bx, by) {
  const dx = bx - ax;
  const dy = by - ay;
  const len = dx * dx + dy * dy;
  const t = len ? Math.max(0, Math.min(1, ((px - ax) * dx + (py - ay) * dy) / len)) : 0;
  return Math.hypot(px - ax - t * dx, py - ay - t * dy);
}

/** Corners of an item, rotated about its centre. */
function itemCorners(it) {
  const cx = it.x + it.width / 2;
  const cy = it.y + it.height / 2;
  const r = ((it.rotation || 0) * Math.PI) / 180;
  const c = Math.cos(r);
  const s = Math.sin(r);
  return [[-1, -1], [1, -1], [1, 1], [-1, 1]].map(([sx, sy]) => {
    const x = (sx * it.width) / 2;
    const y = (sy * it.height) / 2;
    return [cx + x * c - y * s, cy + x * s + y * c];
  });
}

const wrapAngle = (r) => ((r % (2 * Math.PI)) + 2 * Math.PI) % (2 * Math.PI);
const normDeg = (d) => ((((d + 180) % 360) + 360) % 360) - 180;

/** WashiTapeGeometry.placementFromDrag: the start stays put, angles snap within 4° of the axes. */
function washiPlacement(x0, y0, x1, y1, thickness) {
  const length = Math.hypot(x1 - x0, y1 - y0);
  let deg = length > 0.5 ? (Math.atan2(y1 - y0, x1 - x0) * 180) / Math.PI : 0;
  for (const target of [-180, -90, 0, 90, 180]) if (Math.abs(normDeg(deg) - target) <= 4) deg = target;
  deg = normDeg(deg);
  const rad = (deg * Math.PI) / 180;
  const mx = x0 + (Math.cos(rad) * length) / 2;
  const my = y0 + (Math.sin(rad) * length) / 2;
  const upright = Math.abs(deg) > 90 ? normDeg(deg + 180) : deg;
  return { x: mx - length / 2, y: my - thickness / 2, width: length, height: thickness, rotation: upright };
}

async function sha256Hex(data) {
  const bytes = typeof data === "string" ? new TextEncoder().encode(data) : data;
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(digest), (b) => b.toString(16).padStart(2, "0")).join("");
}

// ---- The editor -----------------------------------------------------------------------------

/**
 * Opens a day for editing in [host]. [day] is the server row (or null), [strokes] its decoded
 * ink. [onSaved] gets each new server row; [onConflict] runs when another device changed the page.
 */
export function openDayEditor({ host, date, day, strokes, cat, density, plugins, onSaved, onConflict, onAuth }) {
  const prefs = loadPrefs();
  if (prefs.tool === "washi" && !plugins.washi) prefs.tool = "pen"; // the plugin was turned off on the tablet
  const savePrefs = () => localStorage.setItem("webTools", JSON.stringify(prefs));
  const dp = (v) => v * density;
  const savedUnit = Number(localStorage.getItem("unitCm"));
  const unitCm = strokes.map((s) => unitLengthOf(s.tail)).find((u) => u > 0)
    ?? (Number.isFinite(savedUnit) && savedUnit > 0 && savedUnit < 1 ? savedUnit : 2.54 / (160 * density));
  localStorage.setItem("unitCm", String(unitCm));

  let base = day; // the server row the next save is based on
  let state = { strokes, items: parseItems(day) };
  // The strokes and ink fields the server has now: states are never changed in place, so a
  // different strokes array means the ink must be uploaded again.
  let uploaded = {
    strokes: state.strokes,
    ink: { inkR2Key: day?.inkR2Key ?? null, inkSha256: day?.inkSha256 ?? null, inkBytes: day?.inkBytes ?? 0 },
  };
  const undo = [];
  const redo = [];
  let sel = null; // { strokes: Set<index>, items: Set<id> }
  let k = 1;
  let pageW = 0;
  let pageH = 0;

  // Layout: toolbar, then the sheet with its layers.
  const toolbar = el("div", "toolbar");
  const options = el("div", "tool-options");
  const status = el("span", "muted save-status");
  const sheet = el("div", "sheet");
  const rules = el("canvas");
  const itemsLayer = el("div", "items");
  const inkCanvas = el("canvas");
  const overlay = el("canvas");
  const surface = el("div", "surface");
  sheet.append(rules, itemsLayer, inkCanvas, overlay, surface);
  const wrap = el("div", "sheet-wrap");
  wrap.append(sheet);
  const bar = el("div", "toolbar-wrap");
  bar.append(toolbar, options);
  host.replaceChildren(bar, wrap);

  // ---- Layout and drawing ----

  function contentBottom() {
    let maxX = 0;
    let maxY = 0;
    for (const it of state.items) for (const [x, y] of itemCorners(it)) { // rotation included, like InkSheet.contentExtent
      maxX = Math.max(maxX, x);
      maxY = Math.max(maxY, y);
    }
    for (const s of state.strokes) for (const p of s.points) {
      maxX = Math.max(maxX, p.x + s.size);
      maxY = Math.max(maxY, p.y + s.size);
    }
    return [maxX, maxY];
  }

  function layout() {
    const [maxX, maxY] = contentBottom();
    const avail = Math.max(320, host.clientWidth - 32);
    pageW = Math.max(maxX + dp(32), dp(600), avail * density);
    k = Math.min(1 / density, avail / pageW);
    // The sheet grows as you write, like the app's: content plus one window of paper.
    pageH = Math.max(pageH, maxY + window.innerHeight / k, (window.innerHeight - 140) / k);
    sheet.style.width = `${pageW * k}px`;
    sheet.style.height = `${pageH * k}px`;
    const dpr = window.devicePixelRatio || 1;
    for (const c of [rules, inkCanvas, overlay]) {
      c.width = Math.ceil(pageW * k * dpr);
      c.height = Math.ceil(pageH * k * dpr);
      c.style.width = `${pageW * k}px`;
      c.style.height = `${pageH * k}px`;
      c.getContext("2d").setTransform(k * dpr, 0, 0, k * dpr, 0, 0);
    }
    const ctx = rules.getContext("2d");
    ctx.strokeStyle = PAPER_RULE;
    ctx.lineWidth = density;
    for (let y = dp(RULE_DP); y < pageH; y += dp(RULE_DP)) {
      ctx.beginPath();
      ctx.moveTo(0, y);
      ctx.lineTo(pageW, y);
      ctx.stroke();
    }
    renderItems();
    renderInk();
    renderOverlay();
  }

  function renderItems() {
    itemsLayer.replaceChildren(...state.items.map((it) => itemNode(it, date, cat, k, density)));
  }

  function renderInk(hidden = null) {
    const ctx = inkCanvas.getContext("2d");
    ctx.save();
    ctx.setTransform(1, 0, 0, 1, 0, 0);
    ctx.clearRect(0, 0, inkCanvas.width, inkCanvas.height);
    ctx.restore();
    state.strokes.forEach((s, i) => {
      if (!hidden?.has(i)) drawStroke(ctx, s);
    });
  }

  // ---- History and saving ----

  function commit(next) {
    if (disposed || saver.stopped) return; // e.g. a sticker picked in a dialog after leaving the page
    undo.push(state);
    if (undo.length > HISTORY) undo.shift();
    redo.length = 0;
    state = next;
    afterChange();
  }

  function step(from, to) {
    if (!from.length) return;
    to.push(state);
    state = from.pop();
    sel = null;
    afterChange();
  }

  function afterChange() {
    const [maxX, maxY] = contentBottom();
    if (maxY + window.innerHeight / k / 2 > pageH || maxX + dp(32) > pageW) layout();
    else {
      renderItems();
      renderInk();
      renderOverlay();
    }
    updateToolbar();
    scheduleSave();
  }

  let disposed = false;
  const saver = createSaver({
    write: writePage,
    onStatus: (text) => { status.textContent = text; },
    onAuth: () => onAuth(),
    onConflict: (row) => onConflict(row),
  });
  const scheduleSave = () => saver.changed();

  /** Sends the page as it is now: its ink when the strokes changed, then the day row. */
  async function writePage() {
    const snapshot = state;
    const empty = !snapshot.strokes.length && !snapshot.items.length;
    if (empty && (!base || base.deleted)) return; // nothing on the server, nothing here
    let ink = uploaded.ink;
    if (!empty && snapshot.strokes !== uploaded.strokes) {
      if (snapshot.strokes.length) {
        const bytes = await encodeInkFile(snapshot.strokes);
        const sha = await sha256Hex(bytes);
        const res = await fetch(`/v1/days/${date}/ink?sha256=${sha}`, { method: "PUT", credentials: "same-origin", body: bytes });
        await check(res);
        ink = { inkR2Key: (await res.json()).r2Key, inkSha256: sha, inkBytes: bytes.length };
      } else {
        ink = { inkR2Key: null, inkSha256: null, inkBytes: 0 };
      }
    }
    const itemsJson = snapshot.items.length ? JSON.stringify(snapshot.items) : null;
    const updatedAt = Math.max(Date.now(), (base?.updatedAt ?? 0) + 1);
    const res = await fetch(`/v1/days/${date}`, {
      method: "PUT",
      credentials: "same-origin",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(empty
        ? { updatedAt, deleted: true, baseUpdatedAt: base?.updatedAt ?? null }
        : {
          updatedAt,
          ...ink,
          itemsJson,
          itemsSha256: itemsJson ? await sha256Hex(itemsJson) : null,
          baseUpdatedAt: base?.updatedAt ?? null,
        }),
    });
    const body = await res.json().catch(() => ({}));
    if (res.status === 409) throw new ConflictError(body.day);
    await check(res, body);
    base = body.day;
    uploaded = { strokes: snapshot.strokes, ink: empty ? { inkR2Key: null, inkSha256: null, inkBytes: 0 } : ink };
    onSaved(base);
  }

  async function check(res, body) {
    if (res.status === 401) throw new AuthError();
    if (!res.ok) throw new Error((body ?? (await res.json().catch(() => ({})))).error || `HTTP ${res.status}`);
  }

  // ---- Toolbar ----

  const toolButtons = {};
  const button = (label, title, onClick, cls = "") => {
    const b = el("button", `tool ${cls}`, label);
    b.type = "button";
    b.title = title;
    b.addEventListener("click", onClick);
    return b;
  };
  const sep = () => el("span", "sep");
  for (const [id, label, title] of [
    ["pen", "Pen", "Pen (P)"],
    ["brush", "Brush", "Soft brush (B)"],
    ["bank", "Brushes", "Pencil, ink brush, quill, airbrush, charcoal (K)"],
    ["eraser", "Eraser", "Eraser: removes whole strokes (E)"],
    ["select", "Select", "Lasso select: drag around, or click corners (S)"],
    ["text", "Text", "Type on the page (T)"],
    ["washi", "Washi", "Washi tape: drag to lay a strip (W)"],
  ]) {
    if (id === "washi" && !plugins.washi) continue; // a plugin, shown as the tablet's Settings has it
    toolButtons[id] = button(label, title, () => setTool(id));
    toolbar.append(toolButtons[id]);
  }
  toolbar.append(sep());
  const fileInput = el("input");
  fileInput.type = "file";
  fileInput.hidden = true;
  let fileKind = "photo";
  toolbar.append(
    button("Sticker", "Add a sticker", () => openStickers()),
    button("Photo", "Add a photo", () => pick("photo", "image/*")),
    button("Video", "Add a video", () => pick("video", "video/*")),
    button("Audio", "Add an audio clip", () => pick("audio", "audio/*")),
    ...(plugins.song ? [button("Song", "Find a Chinese song to write on the tablet", () => openSongSearch())] : []),
    fileInput,
    sep(),
  );
  const undoBtn = button("Undo", "Undo (Ctrl+Z)", () => step(undo, redo));
  const redoBtn = button("Redo", "Redo (Ctrl+Shift+Z)", () => step(redo, undo));
  const deleteDayBtn = button("Delete diary", "Clear this day's ink, items and media", () => {
    if (!state.strokes.length && !state.items.length) return;
    if (!confirm("Delete this diary? Its ink, items and media are removed from every device. This cannot be undone.")) return;
    sel = null;
    commit({ strokes: [], items: [] });
    // The Worker deletes the day's media with it, so an undo could only bring back broken photos.
    undo.length = 0;
    redo.length = 0;
    updateToolbar();
  }, "danger");
  toolbar.append(undoBtn, redoBtn, deleteDayBtn, status);

  function updateToolbar() {
    for (const [id, b] of Object.entries(toolButtons)) b.classList.toggle("active", id === prefs.tool);
    undoBtn.disabled = !undo.length;
    redoBtn.disabled = !redo.length;
    surface.dataset.tool = prefs.tool;
  }

  function setTool(tool) {
    finishText?.(true);
    if (tool !== "select") sel = null;
    cancelLasso();
    prefs.tool = tool;
    savePrefs();
    updateToolbar();
    renderOptions();
    renderOverlay();
  }

  const bankSpec = () => BANK.find((b) => b.id === prefs.bankId) ?? BANK[0];
  const inkSpec = () => (prefs.tool === "pen" ? { ...PEN, key: "pen" } : prefs.tool === "brush" ? { ...SOFT, key: "brush" } : { ...bankSpec(), key: bankSpec().id });
  const colorOf = (spec) => prefs.color[spec.key] ?? spec.color;
  const sizeOf = (spec) => Math.min(spec.max, Math.max(spec.min, prefs.size[spec.key] ?? spec.size));

  function renderOptions() {
    options.replaceChildren();
    const tool = prefs.tool;
    if (tool === "pen" || tool === "brush" || tool === "bank") {
      const spec = inkSpec();
      if (tool === "bank") {
        for (const b of BANK) {
          const chip = button(b.label, b.label, () => {
            prefs.bankId = b.id;
            savePrefs();
            renderOptions();
          }, b.id === spec.id ? "chip active" : "chip");
          options.append(chip);
        }
        options.append(sep());
      }
      for (const hex of SWATCHES) {
        const sw = button("", `Colour #${hex}`, () => {
          prefs.color[spec.key] = hex;
          savePrefs();
          renderOptions();
        }, `swatch${colorOf(spec) === hex ? " active" : ""}`);
        sw.style.background = `#${hex}`;
        options.append(sw);
      }
      const custom = el("input");
      custom.type = "color";
      custom.title = "Custom colour";
      custom.value = `#${colorOf(spec)}`;
      custom.addEventListener("input", () => {
        prefs.color[spec.key] = custom.value.slice(1).toLowerCase();
        savePrefs();
        options.querySelector(".swatch.active")?.classList.remove("active");
      });
      options.append(custom, sep());
      const presets = spec.presets ?? [spec.min + (spec.size - spec.min) / 2, spec.size, Math.min(spec.max, spec.size * 1.8)];
      sizeChips(presets.map((v) => Math.round(v * 2) / 2), sizeOf(spec), (v) => {
        prefs.size[spec.key] = v;
        savePrefs();
        renderOptions();
      });
    } else if (tool === "eraser") {
      sizeChips(ERASER.presets, prefs.size.eraser ?? ERASER.size, (v) => {
        prefs.size.eraser = v;
        savePrefs();
        renderOptions();
      });
    } else if (tool === "washi") {
      for (const tape of cat.washi.values()) {
        const chip = button("", tape.label, () => {
          prefs.washiId = tape.id;
          savePrefs();
          renderOptions();
        }, `tape${(prefs.washiId ?? firstTape()) === tape.id ? " active" : ""}`);
        chip.style.backgroundImage = `url("/art/washi/${tape.file}")`;
        options.append(chip);
      }
      options.append(sep());
      sizeChips(WASHI.presets, prefs.washiWidth, (v) => {
        prefs.washiWidth = v;
        savePrefs();
        renderOptions();
      });
    } else if (tool === "select") {
      options.append(el("span", "muted", "Drag around ink and items, or click corners and click the first one again. Drag the box to move, the corner to resize, the knob to rotate."));
    } else if (tool === "text") {
      options.append(el("span", "muted", "Click the page to type, or click your text to change it. Ctrl+Enter or clicking away saves; Esc cancels."));
    }
  }

  function sizeChips(values, current, onPick) {
    for (const v of values) {
      const chip = button(`${v}`, `${v} dp`, () => onPick(v), `chip${v === current ? " active" : ""}`);
      options.append(chip);
    }
  }

  const firstTape = () => cat.washi.keys().next().value;

  // ---- Pointer input ----

  const toPage = (e) => {
    const r = sheet.getBoundingClientRect();
    return [(e.clientX - r.left) / k, (e.clientY - r.top) / k];
  };
  // A wheel over a 4-row song card scrolls its lyrics, not the page.
  surface.addEventListener("wheel", (e) => {
    if (e.ctrlKey) return; // a trackpad pinch zooms the browser
    const [x, y] = toPage(e);
    const it = itemAt(x, y);
    if (it?.kind !== "song" || songMode(it.height, density) !== "compact") return;
    const rows = itemsLayer.querySelector(`[data-id="${CSS.escape(it.id)}"] .song-rows`);
    if (!rows || rows.scrollHeight <= rows.clientHeight + 1) return; // all rows fit: the page scrolls
    const dy = e.deltaMode === 1 ? e.deltaY * 16 : e.deltaY;
    const atEnd = dy < 0 ? rows.scrollTop <= 0 : rows.scrollTop + rows.clientHeight >= rows.scrollHeight - 1;
    if (!dy || atEnd) return; // past the first or last row the page scrolls on
    e.preventDefault();
    rows.scrollTop += dy;
    songScroll.set(it.id, rows.scrollTop / k);
  }, { passive: false });
  let gesture = null;
  let gestureId = null; // the pointer that owns the gesture; others (a palm, a second finger) are ignored

  surface.addEventListener("pointerdown", (e) => {
    if (e.button === 2) return; // right-click: see contextmenu
    if (e.button !== 0 || gesture || editingText) return;
    const [x, y] = toPage(e);
    const tool = prefs.tool;
    if (tool === "pen" || tool === "brush" || tool === "bank") gesture = startInk(e, x, y);
    else if (tool === "eraser") gesture = startEraser(x, y);
    else if (tool === "select") gesture = startSelect(e, x, y);
    else if (tool === "washi") gesture = startWashi(x, y);
    else if (tool === "text") {
      e.preventDefault(); // the mousedown that follows would take focus from the new text box
      textClick(x, y);
      return;
    }
    if (gesture) {
      gestureId = e.pointerId;
      surface.setPointerCapture(e.pointerId);
    }
  });
  surface.addEventListener("pointermove", (e) => {
    if (gesture) {
      if (e.pointerId !== gestureId) return;
      const events = e.getCoalescedEvents?.();
      for (const ev of events?.length ? events : [e]) gesture.move(ev, ...toPage(ev));
    } else if (lasso?.clicks) {
      lasso.hover = toPage(e);
      renderOverlay();
    }
  });
  const end = (e) => {
    if (!gesture || e.pointerId !== gestureId) return;
    const g = gesture;
    gesture = null;
    g.end(e, ...toPage(e));
  };
  surface.addEventListener("pointerup", end);
  surface.addEventListener("pointercancel", (e) => {
    if (e.pointerId !== gestureId) return;
    const g = gesture;
    gesture = null;
    g?.cancel?.();
    renderOverlay();
  });
  surface.addEventListener("contextmenu", (e) => {
    if (lasso) {
      e.preventDefault();
      cancelLasso();
    }
  });

  // Ink: points in page px, seconds since the stroke began, pen pressure and tilt when the
  // pointer has them (a mouse reports none: pressure 0.5 while pressed, no tilt).
  function sample(e, x, y, t0) {
    const pen = e.pointerType === "pen";
    let tilt = -1;
    let o = -1;
    if (pen && (e.tiltX || e.tiltY)) {
      const tx = Math.tan((e.tiltX * Math.PI) / 180);
      const ty = Math.tan((e.tiltY * Math.PI) / 180);
      tilt = Math.min(Math.PI / 2, Math.atan(Math.hypot(tx, ty)));
      o = wrapAngle(Math.atan2(ty, tx));
    } else if (pen) {
      tilt = 0;
      o = 0;
    }
    return { x, y, t: (e.timeStamp - t0) / 1000, p: e.pressure > 0 ? Math.min(1, e.pressure) : 0.5, tilt, o };
  }

  function startInk(e, x, y) {
    const spec = inkSpec();
    const t0 = e.timeStamp;
    const stroke = {
      kind: spec.kind,
      argb: (0xff000000 | parseInt(colorOf(spec), 16)) >>> 0,
      size: dp(sizeOf(spec)),
      epsilon: 0.2,
      payload: null,
      tail: strokeTail(unitCm),
      points: [sample(e, x, y, t0)],
    };
    stroke.color = argbCss(stroke.argb);
    const live = () => {
      clearOverlay();
      drawStroke(overlay.getContext("2d"), stroke);
    };
    live();
    return {
      move(ev, px, py) {
        const last = stroke.points[stroke.points.length - 1];
        if (Math.hypot(px - last.x, py - last.y) < 0.5) return;
        stroke.points.push(sample(ev, px, py, t0));
        live();
      },
      end() {
        clearOverlay();
        // A pen tool that saw no pen keeps no tilt, so every point agrees.
        if (stroke.points.some((p) => p.tilt < 0)) for (const p of stroke.points) p.tilt = p.o = -1;
        commit({ ...state, strokes: [...state.strokes, stroke] });
      },
      cancel: clearOverlay,
    };
  }

  function startEraser(x, y) {
    const radius = dp(prefs.size.eraser ?? ERASER.size);
    let kept = state.strokes;
    let last = [x, y];
    const erase = (px, py) => {
      const [lx, ly] = last;
      last = [px, py];
      const next = kept.filter((s) => !s.points.some((p, i) => {
        const q = s.points[i - 1] ?? p;
        // Distance between the eraser's segment and the stroke's: near either end, or crossing.
        const reach = radius + s.size / 2;
        return distToSegment(p.x, p.y, lx, ly, px, py) < reach || distToSegment(px, py, q.x, q.y, p.x, p.y) < reach ||
          segmentsCross([lx, ly], [px, py], [q.x, q.y], [p.x, p.y]);
      }));
      if (next.length !== kept.length) {
        kept = next;
        const ctx = inkCanvas.getContext("2d");
        ctx.save();
        ctx.setTransform(1, 0, 0, 1, 0, 0);
        ctx.clearRect(0, 0, inkCanvas.width, inkCanvas.height);
        ctx.restore();
        for (const s of kept) drawStroke(ctx, s);
      }
      clearOverlay();
      const o = overlay.getContext("2d");
      o.strokeStyle = "#984631";
      o.lineWidth = 1 / k;
      o.beginPath();
      o.arc(px, py, radius, 0, Math.PI * 2);
      o.stroke();
    };
    erase(x, y);
    return {
      move: (ev, px, py) => erase(px, py),
      end() {
        clearOverlay();
        if (kept !== state.strokes) commit({ ...state, strokes: kept });
      },
      cancel: () => renderInk(),
    };
  }

  function startWashi(x, y) {
    const tapeId = prefs.washiId && cat.washi.has(prefs.washiId) ? prefs.washiId : firstTape();
    const tape = cat.washi.get(tapeId);
    if (!tape) return null;
    const thickness = dp(prefs.washiWidth);
    let place = null;
    const node = el("div", "item");
    Object.assign(node.style, {
      backgroundImage: `url("/art/washi/${tape.file}")`,
      backgroundRepeat: "repeat-x",
      backgroundSize: "auto 100%",
    });
    itemsLayer.append(node);
    return {
      move(ev, px, py) {
        place = washiPlacement(x, y, px, py, thickness);
        placeNode(node, place, k);
      },
      end() {
        node.remove();
        if (!place || place.width < dp(8)) return;
        const item = { id: crypto.randomUUID(), kind: "washi_tape", ref: tapeId, label: tape.label, durationMs: 0, ...place, score: 0 };
        commit({ ...state, items: [...state.items, item] });
      },
      cancel: () => node.remove(),
    };
  }

  // ---- Select ----

  let lasso = null; // { points: [[x, y]], clicks: bool, hover, lastClick }

  function cancelLasso() {
    if (!lasso) return;
    lasso = null;
    renderOverlay();
  }

  function selectionBox() {
    if (!sel) return null;
    let x0 = Infinity;
    let y0 = Infinity;
    let x1 = -Infinity;
    let y1 = -Infinity;
    const add = (x, y, pad = 0) => {
      x0 = Math.min(x0, x - pad);
      y0 = Math.min(y0, y - pad);
      x1 = Math.max(x1, x + pad);
      y1 = Math.max(y1, y + pad);
    };
    for (const i of sel.strokes) for (const p of state.strokes[i].points) add(p.x, p.y, state.strokes[i].size / 2);
    for (const it of state.items) if (sel.items.has(it.id)) for (const [x, y] of itemCorners(it)) add(x, y);
    return x0 <= x1 ? { x: x0, y: y0, w: x1 - x0, h: y1 - y0 } : null;
  }

  // Handles, in page px around the selection box.
  const handleR = () => 10 / k;
  function handleAt(box, x, y) {
    if (!box) return null;
    const r = handleR();
    const near = (hx, hy) => Math.hypot(x - hx, y - hy) <= r * 1.4;
    if (near(box.x + box.w, box.y + box.h) && canScale()) return "scale";
    if (near(box.x + box.w / 2, box.y - 28 / k)) return "rotate";
    if (near(box.x + box.w, box.y)) return "delete";
    if (songSelected() && near(box.x, box.y + dp(36))) return "size";
    if (playable() && near(box.x, box.y)) return "play";
    if (x >= box.x && x <= box.x + box.w && y >= box.y && y <= box.y + box.h) return "move";
    return null;
  }
  const selectedItems = () => state.items.filter((it) => sel?.items.has(it.id));
  const canScale = () => sel && (sel.strokes.size || selectedItems().some((it) => !FIXED_SIZE.has(it.kind)));
  const songSelected = () => {
    const items = selectedItems();
    return sel && !sel.strokes.size && items.length === 1 && items[0].kind === "song" ? items[0] : null;
  };
  /** The left-edge handle: title, 4 lyric rows, every row. The card snaps to the rules so each row sits on one. */
  let sizing = false; // a size step waiting on its lyrics fetch: a second click must not queue another
  async function cycleSongSize(song) {
    if (sizing) return;
    sizing = true;
    const lines = await songLinesOf(date, song.ref).finally(() => (sizing = false));
    const it = state.items.find((i) => i.id === song.id);
    // Its file has not arrived yet, the card is gone or no longer selected, or a drag began meanwhile.
    if (!lines.length || !it || songSelected()?.id !== it.id || gesture) return;
    songScroll.delete(it.id);
    const rule = dp(RULE_DP);
    // Rows of a rotated card cannot sit on the rules, so it keeps its place.
    const y = it.rotation ? it.y : Math.max(0, Math.round(it.y / rule) * rule);
    const changed = { ...it, y, height: songNextHeight(it.height, lines.length, density) };
    // A rotated card grows about its new centre: shift it back if a corner would leave the left or top of the sheet.
    const corners = itemCorners(changed);
    changed.x += Math.max(0, -Math.min(...corners.map(([cx]) => cx)));
    changed.y += Math.max(0, -Math.min(...corners.map(([, cy]) => cy)));
    commit({ strokes: state.strokes, items: state.items.map((i) => (i.id === it.id ? changed : i)) });
  }
  const playable = () => {
    const items = selectedItems();
    return sel && !sel.strokes.size && items.length === 1 && (items[0].kind === "audio" || items[0].kind === "video") ? items[0] : null;
  };

  function itemAt(x, y) {
    for (let i = state.items.length - 1; i >= 0; i--) {
      if (pointInPolygon(x, y, itemCorners(state.items[i]))) return state.items[i];
    }
    return null;
  }

  function startSelect(e, x, y) {
    const box = selectionBox();
    if (!lasso) {
      const handle = handleAt(box, x, y);
      if (handle === "delete") {
        deleteSelection();
        return null;
      }
      if (handle === "play") {
        play(playable());
        return null;
      }
      if (handle === "size") {
        cycleSongSize(songSelected());
        return null;
      }
      if (handle) return startTransform(handle, box, x, y);
      const hit = itemAt(x, y);
      if (hit) {
        sel = { strokes: new Set(), items: new Set([hit.id]) };
        renderOverlay();
        return startTransform("move", selectionBox(), x, y);
      }
    }
    // A click on blank paper only drops the selection; a drag from there still draws a lasso.
    const hadSelection = !lasso && sel !== null;
    sel = lasso ? sel : null;
    // A drag draws a freehand lasso; clicks add corners of a polygon.
    const down = [x, y];
    let dragged = false;
    const freehand = [[x, y]];
    return {
      move(ev, px, py) {
        if (!dragged && Math.hypot(px - down[0], py - down[1]) * k < 4) return;
        if (lasso?.clicks) return;
        dragged = true;
        freehand.push([px, py]);
        lasso = { points: freehand, clicks: false };
        renderOverlay();
      },
      end(ev) {
        if (dragged && !lasso?.clicks) {
          lasso = null;
          finishLasso(freehand);
          return;
        }
        const now = ev.timeStamp;
        if (!lasso && hadSelection) {
          renderOverlay();
          return;
        }
        if (!lasso) {
          lasso = { points: [down], clicks: true, hover: down, lastClick: now };
        } else {
          // LassoGeometry.closesMousePolygon: the first corner again, or a double-click on the last.
          const near = ([px, py]) => Math.hypot(down[0] - px, down[1] - py) * k <= 10;
          const closes = lasso.points.length >= 3 &&
            (near(lasso.points[0]) || (now - lasso.lastClick <= 400 && near(lasso.points.at(-1))));
          if (closes) {
            const poly = lasso.points;
            lasso = null;
            finishLasso(poly);
            return;
          }
          lasso.points.push(down);
          lasso.lastClick = now;
        }
        renderOverlay();
      },
      cancel() {
        if (!lasso?.clicks) lasso = null; // a cancelled drag drops its freehand lasso; a polygon stays
      },
    };
  }

  function finishLasso(poly) {
    if (poly.length < 3) {
      renderOverlay();
      return;
    }
    const strokesHit = new Set();
    state.strokes.forEach((s, i) => {
      const pts = s.points;
      if (pts.some((p) => pointInPolygon(p.x, p.y, poly))) strokesHit.add(i);
      else {
        // A fast stroke can straddle a narrow lasso without a sample inside it.
        for (let a = 1; a < pts.length && !strokesHit.has(i); a++) {
          for (let b = 0; b < poly.length; b++) {
            if (segmentsCross([pts[a - 1].x, pts[a - 1].y], [pts[a].x, pts[a].y], poly[b], poly[(b + 1) % poly.length])) {
              strokesHit.add(i);
              break;
            }
          }
        }
      }
    });
    const itemsHit = new Set(state.items.filter((it) => {
      const corners = itemCorners(it);
      const cx = it.x + it.width / 2;
      const cy = it.y + it.height / 2;
      return pointInPolygon(cx, cy, poly) || corners.some(([x, y]) => pointInPolygon(x, y, poly)) || poly.some(([x, y]) => pointInPolygon(x, y, corners)) ||
        // A lasso that cuts across a long strip without enclosing a corner or the centre.
        poly.some((a, i) => corners.some((c, j) => segmentsCross(a, poly[(i + 1) % poly.length], c, corners[(j + 1) % 4])));
    }).map((it) => it.id));
    sel = strokesHit.size || itemsHit.size ? { strokes: strokesHit, items: itemsHit } : null;
    renderOverlay();
  }

  function deleteSelection() {
    if (!sel) return;
    const next = {
      strokes: sel.strokes.size ? state.strokes.filter((_, i) => !sel.strokes.has(i)) : state.strokes,
      items: state.items.filter((it) => !sel.items.has(it.id)),
    };
    sel = null;
    commit(next);
  }

  /** Drag the selection: move it, scale it from its top-left corner, or rotate it about its centre. */
  function startTransform(mode, box, x, y) {
    const cx = box.x + box.w / 2;
    const cy = box.y + box.h / 2;
    let t = { dx: 0, dy: 0, s: 1, rot: 0 };
    const map = (px, py) => {
      // scale about the box's top-left, rotate about its centre, then move
      let ux = box.x + (px - box.x) * t.s;
      let uy = box.y + (py - box.y) * t.s;
      const c = Math.cos(t.rot);
      const s = Math.sin(t.rot);
      const ox = ux - cx;
      const oy = uy - cy;
      ux = cx + ox * c - oy * s;
      uy = cy + ox * s + oy * c;
      return [ux + t.dx, uy + t.dy];
    };
    renderInk(sel.strokes);
    const nodes = [...itemsLayer.children].filter((n) => sel.items.has(n.dataset.id));
    const transformedItem = (it) => {
      const scale = FIXED_SIZE.has(it.kind) ? 1 : t.s;
      const [ncx, ncy] = map(it.x + it.width / 2, it.y + it.height / 2);
      const w = it.width * scale;
      const h = it.height * scale;
      return { ...it, x: ncx - w / 2, y: ncy - h / 2, width: w, height: h, rotation: normDeg((it.rotation || 0) + (t.rot * 180) / Math.PI) };
    };
    const transformedStroke = (s) => ({
      ...s,
      payload: null,
      size: Math.min(dp(200), Math.max(1, s.size * t.s)),
      points: s.points.map((p) => {
        const [nx, ny] = map(p.x, p.y);
        return { ...p, x: nx, y: ny, o: p.o >= 0 ? wrapAngle(p.o + t.rot) : p.o };
      }),
    });
    const preview = () => {
      for (const n of nodes) placeNode(n, transformedItem(state.items.find((it) => it.id === n.dataset.id)), k);
      renderOverlay(() => {
        const ctx = overlay.getContext("2d");
        for (const i of sel.strokes) drawStroke(ctx, transformedStroke(state.strokes[i]));
      }, t);
    };
    const a0 = Math.atan2(y - cy, x - cx);
    return {
      move(ev, px, py) {
        if (mode === "move") t = { ...t, dx: px - x, dy: py - y };
        else if (mode === "scale") {
          // Aspect ratio locked: the pointer's projection onto the box's diagonal.
          const s = ((px - box.x) * box.w + (py - box.y) * box.h) / (box.w * box.w + box.h * box.h);
          t = { ...t, s: Math.max(0.1, Math.min(10, s)) };
        } else {
          let rot = Math.atan2(py - cy, px - cx) - a0;
          const deg = (rot * 180) / Math.PI;
          const snap = Math.round(deg / 45) * 45; // the app snaps to 45° within 6°
          if (Math.abs(deg - snap) <= 6) rot = (snap * Math.PI) / 180;
          t = { ...t, rot };
        }
        preview();
      },
      end() {
        if (!t.dx && !t.dy && t.s === 1 && !t.rot) {
          renderInk();
          renderOverlay();
          return;
        }
        const strokes = sel.strokes.size ? state.strokes.map((s, i) => (sel.strokes.has(i) ? transformedStroke(s) : s)) : state.strokes;
        const items = state.items.map((it) => (sel.items.has(it.id) ? transformedItem(it) : it));
        commit({ strokes, items });
      },
      cancel() {
        renderItems();
        renderInk();
      },
    };
  }

  // Dialogs sit on document.body, outside the page: leaving the page must close them.
  const dialogs = new Set();
  function showDialog(dialog) {
    dialogs.add(dialog);
    dialog.addEventListener("close", () => {
      dialogs.delete(dialog);
      dialog.remove();
    });
    document.body.append(dialog);
    dialog.showModal();
  }

  function play(item) {
    const dialog = el("dialog", "media-dialog");
    const media = el(item.kind === "video" ? "video" : "audio");
    media.src = mediaUrl(date, item.ref);
    media.controls = true;
    media.autoplay = true;
    const close = button("Close", "Close", () => dialog.close());
    dialog.append(el("p", null, item.label || ""), media, close);
    dialog.addEventListener("close", () => {
      media.pause();
      media.removeAttribute("src");
      media.load(); // stops loading too
    });
    showDialog(dialog);
  }

  // ---- Overlay: live stroke, lasso, selection ----

  function clearOverlay() {
    const ctx = overlay.getContext("2d");
    ctx.save();
    ctx.setTransform(1, 0, 0, 1, 0, 0);
    ctx.clearRect(0, 0, overlay.width, overlay.height);
    ctx.restore();
  }

  function renderOverlay(drawExtra, t) {
    clearOverlay();
    const ctx = overlay.getContext("2d");
    drawExtra?.();
    const accent = "#984631";
    ctx.lineWidth = 1.5 / k;
    ctx.strokeStyle = accent;
    if (lasso) {
      ctx.setLineDash([6 / k, 4 / k]);
      ctx.beginPath();
      lasso.points.forEach(([x, y], i) => (i ? ctx.lineTo(x, y) : ctx.moveTo(x, y)));
      if (lasso.clicks && lasso.hover) ctx.lineTo(...lasso.hover);
      ctx.stroke();
      ctx.setLineDash([]);
      if (lasso.clicks) {
        ctx.fillStyle = accent;
        for (const [x, y] of lasso.points) ctx.fillRect(x - 3 / k, y - 3 / k, 6 / k, 6 / k);
      }
    }
    const box = selectionBox();
    if (!box) return;
    ctx.save();
    if (t) {
      const cx = box.x + box.w / 2;
      const cy = box.y + box.h / 2;
      ctx.translate(t.dx + cx, t.dy + cy);
      ctx.rotate(t.rot);
      ctx.translate(-cx, -cy);
      ctx.translate(box.x, box.y);
      ctx.scale(t.s, t.s);
      ctx.translate(-box.x, -box.y);
      ctx.lineWidth = 1.5 / k / t.s;
    }
    ctx.setLineDash([6 / k, 4 / k]);
    ctx.strokeRect(box.x, box.y, box.w, box.h);
    ctx.setLineDash([]);
    if (!t) {
      const r = handleR();
      const dot = (x, y, label, fill = "#fff") => {
        ctx.fillStyle = fill;
        ctx.beginPath();
        ctx.arc(x, y, r, 0, Math.PI * 2);
        ctx.fill();
        ctx.stroke();
        ctx.fillStyle = accent;
        ctx.font = `${12 / k}px system-ui`;
        ctx.textAlign = "center";
        ctx.textBaseline = "middle";
        ctx.fillText(label, x, y);
      };
      ctx.beginPath();
      ctx.moveTo(box.x + box.w / 2, box.y);
      ctx.lineTo(box.x + box.w / 2, box.y - 28 / k + r);
      ctx.stroke();
      dot(box.x + box.w / 2, box.y - 28 / k, "⟳");
      dot(box.x + box.w, box.y, "×");
      if (canScale()) dot(box.x + box.w, box.y + box.h, "⤡");
      if (playable()) dot(box.x, box.y, "▶");
      if (songSelected()) dot(box.x, box.y + dp(36), "↕");
    }
    ctx.restore();
  }

  // ---- Text ----

  let editingText = false;
  function textClick(x, y) {
    const hit = itemAt(x, y);
    if (hit?.kind === "text") return openText(hit, hit.x, hit.y);
    openText(null, x, Math.floor(y / dp(RULE_DP)) * dp(RULE_DP)); // snap to a ruled line
  }

  let finishText = null; // closes the open text box, keeping its text or not
  function openText(item, x, y) {
    editingText = true;
    let st = item ? parseStyle(item.ref) : parseStyle(localStorage.getItem("textStyle"));
    const box = el("div", "editor-box");
    const ta = el("textarea", "editor");
    ta.setAttribute("aria-label", "Text on the page");
    ta.value = item?.label ?? "";
    if (!item) x = Math.max(0, Math.min(x, pageW - dp(176))); // room for the minimum width
    const width = item ? item.width * k : Math.max(dp(160) * k, Math.min(dp(480) * k, pageW * k - x * k - dp(16) * k));
    box.style.left = `${x * k}px`;
    box.style.top = `${y * k}px`;
    ta.style.width = `${width}px`;
    const grow = () => {
      const line = dp(lineDp(st.size)) * k;
      ta.style.height = "0";
      ta.style.height = `${Math.max(1, Math.ceil((ta.scrollHeight - 1) / line)) * line}px`;
    };
    const restyle = () => {
      applyTextStyle(ta, st, density, k);
      grow();
      if (st.font) document.fonts.load(`16px ${fontFamily(st.font)}`).then(grow, () => {});
      if (!item) localStorage.setItem("textStyle", styleRef(st));
    };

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
    for (const n of new Set([...TEXT_SIZES, st.size])) {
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
      b.addEventListener("mousedown", (e) => e.preventDefault()); // keep the caret in the text
      b.addEventListener("click", () => {
        st = { ...st, color: hex };
        custom.value = `#${hex}`;
        restyle();
      });
      return b;
    });
    fontSel.addEventListener("change", () => { st = { ...st, font: fontSel.value }; restyle(); ta.focus(); });
    sizeSel.addEventListener("change", () => { st = { ...st, size: Number(sizeSel.value) }; restyle(); ta.focus(); });
    custom.addEventListener("input", () => { st = { ...st, color: custom.value.slice(1).toLowerCase() }; restyle(); });
    bar.append(fontSel, sizeSel, ...swatches, custom);
    if (y * k < 48) bar.classList.add("below");

    const node = item && itemsLayer.querySelector(`[data-id="${CSS.escape(item.id)}"]`);
    if (node) node.style.visibility = "hidden";
    box.append(bar, ta);
    sheet.append(box);
    restyle();
    ta.focus();

    let done = false;
    finishText = (keep) => finish(keep);
    const finish = (keep) => {
      if (done) return;
      done = true;
      finishText = null;
      document.removeEventListener("pointerdown", outside, true);
      // Measured before the box goes, while it still has a size.
      const size = { width: ta.offsetWidth / k, height: Math.max(dp(lineDp(st.size)), ta.offsetHeight / k) };
      box.remove();
      editingText = false;
      const text = ta.value.replace(/\s+$/, "");
      const ref = styleRef(st);
      if (!keep || (text === (item?.label ?? "") && (!item || ref === item.ref))) {
        if (node) node.style.visibility = "";
        return;
      }
      let items = state.items;
      if (item && !text) items = items.filter((it) => it.id !== item.id);
      else if (item) items = items.map((it) => (it.id === item.id ? { ...it, ref, label: text, ...size } : it));
      else if (text) items = [...items, { id: crypto.randomUUID(), kind: "text", ref, label: text, durationMs: 0, x, y, ...size, rotation: 0, score: 0 }];
      commit({ ...state, items });
    };
    // Focus going nowhere (the colour picker, another window) is not leaving; a press outside is.
    const outside = (e) => {
      if (!box.contains(e.target)) finish(true);
    };
    document.addEventListener("pointerdown", outside, true);
    box.addEventListener("focusout", (e) => {
      if (e.relatedTarget && !box.contains(e.relatedTarget)) finish(true);
    });
    ta.addEventListener("input", grow);
    box.addEventListener("keydown", (e) => {
      if (e.key === "Escape") finish(false);
      else if (e.key === "Enter" && (e.ctrlKey || e.metaKey)) finish(true);
    });
  }

  // ---- Adding stickers and media ----

  function viewCenter() {
    const r = sheet.getBoundingClientRect();
    const vx = (Math.max(r.left, 0) + Math.min(r.right, window.innerWidth)) / 2;
    const vy = (Math.max(r.top, 0) + Math.min(r.bottom, window.innerHeight)) / 2;
    return [(vx - r.left) / k, (vy - r.top) / k];
  }

  function addItem(item) {
    const [cx, cy] = viewCenter();
    const placed = {
      ...item,
      x: Math.max(dp(8), Math.min(cx - item.width / 2, pageW - item.width - dp(8))),
      y: Math.max(dp(8), cy - item.height / 2),
    };
    setTool("select");
    commit({ ...state, items: [...state.items, placed] });
    sel = { strokes: new Set(), items: new Set([placed.id]) };
    renderOverlay();
  }

  function openStickers() {
    const dialog = el("dialog", "sticker-dialog");
    const search = el("input");
    search.type = "search";
    search.placeholder = "Search stickers";
    const grid = el("div", "sticker-grid");
    const fill = () => {
      const q = search.value.trim().toLowerCase();
      grid.replaceChildren();
      for (const spec of cat.stickers.values()) {
        const text = [spec.label, spec.description, ...(spec.tags ?? [])].join(" ").toLowerCase();
        if (q && !text.includes(q)) continue;
        const b = el("button", "sticker-pick");
        b.type = "button";
        b.title = spec.label;
        stickerArt(b, spec);
        b.addEventListener("click", () => {
          dialog.close();
          const size = dp(76);
          addItem({ id: crypto.randomUUID(), kind: "sticker", ref: spec.id, label: spec.label, durationMs: 0, width: size, height: size, rotation: 0, score: 0 });
        });
        grid.append(b);
      }
    };
    search.addEventListener("input", fill);
    const close = button("Close", "Close", () => dialog.close());
    dialog.append(search, grid, close);
    fill();
    showDialog(dialog);
  }

  function pick(kind, accept) {
    fileKind = kind;
    fileInput.accept = accept;
    fileInput.value = "";
    fileInput.click();
  }

  fileInput.addEventListener("change", async () => {
    const file = fileInput.files?.[0];
    if (!file) return;
    status.textContent = `Adding ${file.name}…`;
    try {
      const item = await importMedia(file, fileKind);
      if (disposed || saver.stopped) return dropUpload(item.ref); // left the page while it uploaded
      addItem(item);
    } catch (error) {
      if (disposed || saver.stopped) return;
      if (error instanceof AuthError) {
        saver.halt();
        return onAuth();
      }
      status.textContent = `Could not add ${file.name}: ${error.message}`;
    }
  });

  /** PaperItemsStore.importMedia: photos become WebP; sizes follow the app's. */
  async function importMedia(file, kind) {
    const id = crypto.randomUUID();
    const label = file.name.replace(/\.[^.]*$/, "") || kind[0].toUpperCase() + kind.slice(1);
    const maxWidth = pageW - dp(32);
    let blob = file;
    let ext = (file.name.match(/\.([a-z0-9]{1,5})$/i)?.[1] ?? (kind === "video" ? "mp4" : "m4a")).toLowerCase();
    let width;
    let height;
    let durationMs = 0;
    if (kind === "photo") {
      const bitmap = await createImageBitmap(file); // applies the photo's EXIF orientation
      const scale = Math.min(1, 2048 / Math.max(bitmap.width, bitmap.height));
      const canvas = el("canvas");
      canvas.width = Math.round(bitmap.width * scale);
      canvas.height = Math.round(bitmap.height * scale);
      canvas.getContext("2d").drawImage(bitmap, 0, 0, canvas.width, canvas.height);
      blob = await new Promise((resolve) => canvas.toBlob(resolve, "image/webp", 0.88));
      if (blob?.type !== "image/webp") throw new Error("this browser cannot save WebP images");
      ext = "webp";
      width = Math.max(dp(96), Math.min(maxWidth, dp(220)));
      height = Math.min(dp(340), Math.max(dp(64), width * (bitmap.height / bitmap.width)));
    } else {
      const media = el(kind === "video" ? "video" : "audio");
      media.preload = "metadata";
      const url = URL.createObjectURL(file);
      media.src = url;
      await new Promise((resolve) => {
        media.onloadedmetadata = resolve;
        media.onerror = resolve;
      });
      URL.revokeObjectURL(url);
      durationMs = Number.isFinite(media.duration) ? Math.round(media.duration * 1000) : 0;
      if (kind === "video") {
        const aspect = media.videoWidth > 0 ? media.videoHeight / media.videoWidth : 9 / 16;
        width = Math.max(dp(120), Math.min(maxWidth, dp(230)));
        height = Math.min(dp(320), Math.max(dp(96), width * aspect));
      } else {
        width = Math.max(dp(160), Math.min(maxWidth, dp(236)));
        height = dp(58);
      }
    }
    const filename = await upload(`${id}.${ext}`, blob);
    return { id, kind, ref: filename, label, durationMs, width, height, rotation: 0, score: 0 };
  }

  /** Puts one file in the day's media folder; resolves to its name. */
  async function upload(filename, blob) {
    if (blob.size > MAX_UPLOAD) throw new Error("it is over 100 MB, the most a Worker accepts");
    const bytes = new Uint8Array(await blob.arrayBuffer());
    const sha = await sha256Hex(bytes);
    const res = await fetch(`/v1/media/${date}/${encodeURIComponent(filename)}?updatedAt=${Date.now()}&sha256=${sha}`, {
      method: "PUT",
      credentials: "same-origin",
      headers: { "Content-Type": blob.type || "application/octet-stream" },
      body: bytes,
    });
    await check(res);
    uploads.add(filename);
    status.textContent = "";
    return filename;
  }

  // ---- Song plugin: pick the lyrics here, write them on the tablet ----

  function openSongSearch() {
    const dialog = el("dialog", "song-dialog");
    const form = el("form", "song-search");
    const input = el("input");
    input.type = "search";
    input.placeholder = "Song title or artist";
    input.required = true;
    const go = el("button", null, "Search");
    form.append(input, go);
    const note = el("p", "muted", "Only what you type is sent: to lrclib.net, then to NetEase Cloud Music if it has nothing.");
    const results = el("div", "song-results");
    let seq = 0;
    form.addEventListener("submit", async (e) => {
      e.preventDefault();
      const query = input.value.trim();
      if (!query) return; // as the app: spaces alone search nothing
      const mine = ++seq;
      note.textContent = "Searching…";
      results.replaceChildren();
      let found;
      try {
        found = await searchSongs(query, () => {
          if (mine === seq) note.textContent = "Nothing on LRCLIB. Searching NetEase…";
        });
      } catch {
        if (mine === seq) note.textContent = "Could not reach lrclib.net. Try again.";
        return;
      }
      if (mine !== seq || !dialog.open) return;
      const { hits } = found;
      note.textContent = !hits.length ? "No song with Chinese lyrics found."
        : `${hits.length} songs with Chinese lyrics${found.netease ? " from NetEase" : ""}`;
      for (const hit of hits) {
        const row = el("button", "song-hit");
        row.type = "button";
        row.append(el("strong", null, songLabel(hit)), el("small", null, hit.lines.slice(0, 2).join("  /  ")));
        row.addEventListener("click", () => {
          dialog.close();
          addSong(hit);
        });
        results.append(row);
      }
    });
    // A song neither source has (NetEase does not answer a Worker abroad): its lyrics from anywhere.
    const paste = el("details", "song-paste");
    paste.append(el("summary", null, "Paste lyrics instead"));
    const pasteForm = el("form");
    const field = (tag, placeholder) => {
      const f = el(tag);
      f.placeholder = placeholder;
      pasteForm.append(f);
      return f;
    };
    const title = field("input", "Title");
    title.required = true;
    const artist = field("input", "Artist (optional)");
    const lyrics = field("textarea", "Lyrics: one line per row; timestamps and credits are dropped");
    lyrics.rows = 8;
    const pasteNote = el("p", "muted");
    pasteForm.append(el("button", null, "Add song"), pasteNote);
    pasteForm.addEventListener("submit", (e) => {
      e.preventDefault();
      const lines = cleanLyrics(lyrics.value);
      if (!title.value.trim()) return;
      if (!lines.length) {
        pasteNote.textContent = "No line with Chinese characters to write.";
        return;
      }
      dialog.close();
      addSong({ id: 0, title: title.value.trim(), artist: artist.value.trim(), lines, source: "manual" });
    });
    paste.append(pasteForm);
    const close = button("Close", "Close", () => dialog.close());
    dialog.append(form, note, results, paste, close);
    showDialog(dialog);
    input.focus();
  }

  /** PaperItemsStore.createSong: a fixed 72dp card, 210–280dp wide, counting the Han characters. */
  async function addSong(hit) {
    status.textContent = `Adding ${hit.title}…`;
    try {
      const doc = await songDocument(hit);
      const id = crypto.randomUUID();
      const blob = new Blob([JSON.stringify(doc)], { type: "application/json" });
      const ref = await upload(`${id}.song.json`, blob);
      if (disposed || saver.stopped) return dropUpload(ref); // left the page while it uploaded
      const width = Math.max(dp(210), Math.min(pageW - dp(32), dp(280)));
      addItem({ id, kind: "song", ref, label: songLabel(hit), durationMs: hanCount(doc.lines), width, height: dp(72), rotation: 0, score: 0 });
    } catch (error) {
      if (disposed || saver.stopped) return;
      if (error instanceof AuthError) {
        saver.halt();
        return onAuth();
      }
      status.textContent = `Could not add ${hit.title}: ${error.message}`;
    }
  }

  // Media files of this page: those it opened with and those uploaded here. One the page no longer
  // uses when it closes (deleted, undone, or finished uploading after leaving) is deleted, so it does
  // not stay in storage with nothing pointing at it.
  const uploads = new Set(state.items.filter((it) => MEDIA_KINDS.has(it.kind)).map((it) => it.ref));
  function dropUpload(filename) {
    uploads.delete(filename);
    return fetch(`/v1/media/${date}/${encodeURIComponent(filename)}?updatedAt=${Date.now()}`, {
      method: "DELETE",
      credentials: "same-origin",
    }).catch(() => null); // best effort: a leftover file only costs storage
  }

  // ---- Keyboard ----

  const onKey = (e) => {
    if (editingText || e.target.closest?.("input, textarea, select, dialog")) return;
    const mod = e.ctrlKey || e.metaKey;
    if (mod && e.key.toLowerCase() === "z") {
      e.preventDefault();
      if (e.shiftKey) step(redo, undo);
      else step(undo, redo);
    } else if (mod && e.key.toLowerCase() === "y") {
      e.preventDefault();
      step(redo, undo);
    } else if ((e.key === "Delete" || e.key === "Backspace") && sel) {
      e.preventDefault();
      deleteSelection();
    } else if (e.key === "Escape") {
      cancelLasso();
      sel = null;
      renderOverlay();
    } else if (!mod && !e.altKey) {
      const tool = { p: "pen", b: "brush", k: "bank", e: "eraser", s: "select", t: "text", w: plugins.washi ? "washi" : null }[e.key.toLowerCase()];
      if (tool) setTool(tool);
    }
  };
  document.addEventListener("keydown", onKey);
  const onResize = () => {
    finishText?.(true); // its box is sized for the old scale
    layout();
  };
  window.addEventListener("resize", onResize);
  // Closing the tab skips flush(): ask first while a change is not saved yet.
  const onUnload = (e) => {
    if (!saver.stopped && saver.dirty) e.preventDefault();
  };
  window.addEventListener("beforeunload", onUnload);

  layout();
  updateToolbar();
  renderOptions();

  return {
    /** Saves every change now; call before leaving the page. */
    /** Saves every change now. Resolves false when a change could not be saved (offline). */
    async flush() {
      finishText?.(true);
      await saver.flush();
      if (saver.stopped) return true; // signed out or shown again from another device: nothing to keep
      if (saver.dirty) return false;
      const used = new Set(state.items.map((it) => it.ref));
      await Promise.all([...uploads].filter((name) => !used.has(name)).map(dropUpload));
      return true;
    },
    /** Never saves again (signed out). */
    stop: saver.halt,
    dispose() {
      finishText?.(true); // the box is still on the page, so its size can be measured
      disposed = true;
      for (const dialog of dialogs) dialog.close();
      document.removeEventListener("keydown", onKey);
      window.removeEventListener("resize", onResize);
      window.removeEventListener("beforeunload", onUnload);
    },
  };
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

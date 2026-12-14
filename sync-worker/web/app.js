// Web view of the diary: the calendar and each day, edited with the app's tools (editor.js). Signs in
// by pairing with the Android app (see src/web.ts), then uses the same /v1 sync API the app uses,
// with a session cookie instead of the token.
import { qrSvg } from "./qr.js";
import { decodeInkFile } from "./ink.js";
import { AuthError, el, openDayEditor } from "./editor.js";

const main = document.getElementById("main");
const titleEl = document.getElementById("title");
const logoutBtn = document.getElementById("logout");
const PIN_FILES = [null, "star", "heart", "flower", "sun", "important", "cat", "dog", "slime", "dragon", "sunrise", "rain", "mist", "cloud"];

let days = null; // Map date -> day DTO, deleted rows included (their updatedAt is the write base)
let pins = new Map(); // date -> pin code
let cursor = 0; // /v1/changes high-water mark of what days and pins hold
let pairRun = 0;
let routeRun = 0; // a newer route() makes an older one stop after its next await
let catalogs = null;


function show(...nodes) {
  main.replaceChildren(...nodes);
}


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
  routeRun++; // a route() still loading must not draw over the sign-in screen
  const open = editor;
  editor = null;
  open?.stop(); // signed out: nothing more can be saved
  open?.dispose();
  days = null;
  logoutBtn.hidden = true;
  titleEl.textContent = "";
  const res = await post("/web/pair");
  if (!res.ok) {
    show(el("p", "muted", res.status === 429 ? "Too many sign-in attempts. Try again in a few minutes." : `Could not start sign-in (HTTP ${res.status}).`));
    return;
  }
  const { code, pollSecret } = await res.json();
  const box = el("div", "pair");
  const qr = el("div");
  qr.innerHTML = qrSvg(`diary-pair:${code}`);
  qr.firstElementChild.setAttribute("role", "img");
  qr.firstElementChild.setAttribute("aria-label", "Sign-in QR code");
  box.append(
    el("h1", null, "Open your diary"),
    el("p", null, "On your tablet, open Diary → Settings → Sign in a browser, and scan this code."),
    qr,
    el("p", "muted", "Check that the app shows the same code:"),
    el("p", "check", code.slice(0, 6).toUpperCase()),
  );
  show(box);

  while (run === pairRun) {
    await new Promise((r) => setTimeout(r, 2000));
    if (run !== pairRun) return;
    // An expired code answers 410, which starts a new one below; no clock comparison, since this
    // browser's clock may not match the server's.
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
  // Only after the fetch worked: an empty list must never pass for a loaded diary.
  days = new Map();
  pins = new Map();
  apply(changes);
}

/** Pulls what changed since the last load (the tablet may have synced while this page was open). */
async function refresh() {
  apply(await (await get(`/v1/changes?since=${cursor}`)).json());
}

function apply(changes) {
  for (const d of changes.days) days.set(d.date, d);
  for (const p of changes.pins) {
    if (!p.deleted && p.pinCode) pins.set(p.date, p.pinCode);
    else pins.delete(p.date);
  }
  cursor = changes.cursor;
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

function pinPicker(date) {
  const dialog = el("dialog", "pin-dialog");
  dialog.append(el("p", null, new Date(`${date}T00:00`).toLocaleDateString(undefined, { day: "numeric", month: "long", year: "numeric" })));
  const grid = el("div", "pin-grid");
  const choose = async (code) => {
    dialog.close();
    const res = await fetch(`/v1/pins/${date}`, {
      method: "PUT",
      credentials: "same-origin",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ updatedAt: Date.now(), pinCode: code }),
    });
    if (res.status === 401) return pair();
    if (!res.ok) return alert(`Could not set the pin (HTTP ${res.status}).`);
    if (code) pins.set(date, code);
    else pins.delete(date);
    if (location.hash.slice(1) !== "" || editor) return; // the calendar is no longer on screen
    const y = window.scrollY;
    showCalendar();
    window.scrollTo(0, y);
  };
  for (let code = 1; code < PIN_FILES.length; code++) {
    const b = el("button", `pin-pick${pins.get(date) === code ? " active" : ""}`);
    b.type = "button";
    b.title = PIN_FILES[code];
    b.append(pinImg(code));
    b.addEventListener("click", () => choose(code));
    grid.append(b);
  }
  const clear = el("button", null, "No pin");
  clear.addEventListener("click", () => choose(null));
  const close = el("button", null, "Cancel");
  close.addEventListener("click", () => dialog.close());
  dialog.append(grid, clear, close);
  dialog.addEventListener("close", () => dialog.remove());
  document.body.append(dialog);
  dialog.showModal();
}

function showCalendar() {
  titleEl.textContent = "";
  const today = isoDate(new Date());
  const entries = [...days.keys()].filter(hasEntry);
  // Today's month is always there, so there is somewhere to start typing.
  const months = new Set([today, ...entries, ...pins.keys()].map((d) => d.slice(0, 7)));
  const wrap = el("div", "months");
  let current = null;
  for (const ym of [...months].sort()) {
    const [y, m] = ym.split("-").map(Number);
    const box = el("section", "month");
    if (ym === today.slice(0, 7)) current = box;
    const title = el("h2", null, new Date(y, m - 1, 1).toLocaleDateString(undefined, { month: "long" }));
    title.append(el("small", null, String(y)));
    box.append(title);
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
      // As a long-press does in the app: pick or clear the day's pin.
      cell.addEventListener("contextmenu", (e) => {
        e.preventDefault();
        pinPicker(date);
      });
      grid.append(cell);
    }
    box.append(grid);
    wrap.append(box);
  }
  show(wrap);
  current?.scrollIntoView({ block: "start" }); // older months above, as in the app
}

// ---- Day page ------------------------------------------------------------------------------

async function loadCatalogs() {
  if (catalogs) return catalogs;
  let ok = true;
  const [stickers, washi] = await Promise.all(
    ["/art/stickers/catalog.json", "/art/washi/catalog.json"].map((p) =>
      fetch(p).then((r) => (r.ok ? r.json() : Promise.reject())).catch(() => {
        ok = false;
        return {};
      })),
  );
  const loaded = {
    stickers: new Map((stickers.stickers ?? []).map((s) => [s.id, s])),
    washi: new Map((washi.tapes ?? []).map((t) => [t.id, t])),
  };
  if (ok) catalogs = loaded; // a failed fetch is tried again on the next page
  return loaded;
}

let editor = null; // the open day's editor

async function showDay(date, run) {
  titleEl.textContent = new Date(`${date}T00:00`).toLocaleDateString(undefined, { weekday: "long", year: "numeric", month: "long", day: "numeric" });
  show(el("p", "muted", "Loading…"));
  const density = Number(localStorage.getItem("density")) || 2;
  const day = days.get(date) ?? null;
  const [strokes, cat] = await Promise.all([
    day && !day.deleted && day.inkR2Key ? get(`/v1/days/${date}/ink`).then((r) => r.arrayBuffer()).then(decodeInkFile) : [],
    loadCatalogs(),
  ]);
  if (run !== routeRun) return; // navigated away while loading
  editorDate = date;
  editor = openDayEditor({
    host: main,
    date,
    day,
    strokes,
    cat,
    density,
    onSaved: (row) => days.set(date, row),
    onAuth: pair,
    onConflict(row) {
      // Only one device edits a day at a time; if another did, show its version.
      if (row) days.set(date, row);
      alert("This page was changed on another device, so it is shown again from there. Your last change was not saved.");
      if (location.hash.slice(1) === date) route();
    },
  });
}

let editorDate = null;
let leaving = null; // the leave in progress: a second route() waits for it instead of racing it

/**
 * Saves the open day, then closes it. Resolves false when a change could not be saved and the
 * user chose to stay on the page; the editor then stays open.
 */
function leaveDay() {
  leaving ??= (async () => {
    const open = editor;
    if (!open) return true;
    const saved = await open.flush();
    if (!saved && editor === open &&
      !confirm("Your last change could not be saved (are you offline?). Leave this page and lose it?")) {
      return false;
    }
    open.dispose();
    if (editor === open) editor = null;
    return true;
  })().finally(() => {
    leaving = null;
  });
  return leaving;
}

// ---- Routing -------------------------------------------------------------------------------

async function route() {
  pairRun++;
  const run = ++routeRun;
  try {
    if (!(await leaveDay())) {
      // Staying on the unsaved page: put its address back without routing again.
      if (run === routeRun) history.replaceState(null, "", `#${editorDate}`);
      return;
    }
    if (!days) await load();
    else {
      // Offline, the page still opens with what was loaded before.
      await refresh().catch((error) => {
        if (error instanceof AuthError) throw error;
      });
    }
    if (run !== routeRun) return;
    logoutBtn.hidden = false;
    const date = location.hash.slice(1);
    if (/^\d{4}-\d{2}-\d{2}$/.test(date)) await showDay(date, run);
    else showCalendar();
  } catch (error) {
    if (run !== routeRun) return;
    if (error instanceof AuthError) return pair();
    show(el("p", "muted", `Could not load the diary: ${error.message}`));
  }
}

logoutBtn.addEventListener("click", async () => {
  routeRun++;
  if (!(await leaveDay())) return; // staying on the unsaved page
  await post("/web/logout").catch(() => null);
  localStorage.removeItem("density");
  pair();
});
window.addEventListener("hashchange", route);
route();

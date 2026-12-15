// Web view of the diary: the calendar and each day, edited with the app's tools (editor.js). Signs in
// by pairing with the Android app (see src/web.ts), then uses the same /v1 sync API the app uses,
// with a session cookie instead of the token.
import { qrSvg } from "./qr.js";
import { decodeInkFile } from "./ink.js";
import { AuthError, el, openDayEditor } from "./editor.js";
import { SECTIONS, parseSettings } from "./settings.js";
import { brushRule, hasCompletedHanzi, inkGrid, inkRing, yearPost } from "./calendar.js";

const main = document.getElementById("main");
const titleEl = document.getElementById("title");
const logoutBtn = document.getElementById("logout");
const todayBtn = document.getElementById("today");
const settingsLink = document.getElementById("settings");
const PIN_FILES = [null, "star", "heart", "flower", "sun", "important", "cat", "dog", "slime", "dragon", "sunrise", "rain", "mist", "cloud"];

let days = null; // Map date -> day DTO, deleted rows included (their updatedAt is the write base)
let pins = new Map(); // date -> pin code
let settings = parseSettings(null); // the tablet's, as last synced
let cursor = 0; // /v1/changes high-water mark of what days and pins hold
let pairRun = 0;
let routeRun = 0; // a newer route() makes an older one stop after its next await
let catalogs = null;


let stopGrids = null; // stops the open calendar's grid observers

function show(...nodes) {
  stopGrids?.();
  stopGrids = null;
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
  todayBtn.hidden = true;
  settingsLink.hidden = true;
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
  if (changes.settings) settings = parseSettings(changes.settings.payload);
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

/** The months from a year before today (or the first entry) to a year after (or the last one). */
function monthRange(today, dates) {
  const [ty, tm] = today.split("-").map(Number);
  const key = (y, m) => y * 12 + m - 1;
  let first = key(ty, tm) - 12, last = key(ty, tm) + 12;
  for (const d of dates) {
    const k = key(Number(d.slice(0, 4)), Number(d.slice(5, 7)));
    first = Math.min(first, k);
    last = Math.max(last, k);
  }
  const months = [];
  for (let k = first; k <= last; k++) months.push([Math.floor(k / 12), (k % 12) + 1]);
  return months;
}

function monthBox(y, m, today, hanzi) {
  const ym = `${y}-${String(m).padStart(2, "0")}`;
  const box = el("section", "month");
  box.id = `m${ym}`;
  const head = el("div", "month-head");
  head.append(el("h2", "month-name", new Date(y, m - 1, 1).toLocaleDateString(undefined, { month: "long" })));
  head.insertAdjacentHTML("beforeend", yearPost(y) + brushRule());
  const dows = el("div", "dows");
  for (const dow of ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"]) dows.append(el("span", null, dow));
  const lead = (new Date(y, m - 1, 1).getDay() + 6) % 7; // Monday first
  const count = new Date(y, m, 0).getDate();
  const weeks = Math.ceil((lead + count) / 7);
  const grid = el("div", "grid");
  grid.style.setProperty("--weeks", weeks);
  grid.dataset.weeks = weeks;
  for (let i = 0; i < lead; i++) grid.append(el("span"));
  for (let d = 1; d <= count; d++) {
    const date = `${ym}-${String(d).padStart(2, "0")}`;
    const cell = el("a", "day");
    cell.href = `#${date}`;
    const num = el("span", "num", String(d));
    if (date === today) {
      cell.classList.add("today");
      num.insertAdjacentHTML("afterbegin", inkRing());
    }
    if (hasEntry(date)) num.append(el("span", "dot"));
    cell.append(num);
    const pin = pins.has(date) && pinImg(pins.get(date));
    if (pin) cell.append(pin);
    if (hanzi.has(date)) {
      const badge = el("img", "hanzi");
      badge.src = "/art/stickers/hanzi_done.webp";
      badge.alt = "Hanzi practiced";
      cell.append(badge);
    }
    // As a long-press does in the app: pick or clear the day's pin.
    cell.addEventListener("contextmenu", (e) => {
      e.preventDefault();
      pinPicker(date);
    });
    grid.append(cell);
  }
  box.append(head, dows, grid);
  return box;
}

function showCalendar() {
  titleEl.textContent = "";
  todayBtn.hidden = false;
  const today = isoDate(new Date());
  const entries = [...days.keys()].filter(hasEntry);
  const hanzi = new Set(entries.filter((d) => hasCompletedHanzi(days.get(d).itemsJson)));
  const wrap = el("div", "months");
  for (const [y, m] of monthRange(today, [...entries, ...pins.keys()])) wrap.append(monthBox(y, m, today, hanzi));
  show(wrap);
  // An old pin can mean hundreds of months: draw a month's ink grid, at its real size, only near the screen.
  const near = new Set();
  const draw = (grid) => grid.insertAdjacentHTML("beforeend", inkGrid(grid.clientWidth, grid.clientHeight, Number(grid.dataset.weeks)));
  const seen = new IntersectionObserver((changes) => {
    for (const { target, isIntersecting } of changes) {
      if (!isIntersecting) near.delete(target);
      else if (!near.has(target)) {
        near.add(target);
        if (!target.querySelector(":scope > .ink-grid")) draw(target);
      }
    }
  }, { rootMargin: "100% 0px" });
  const resized = new ResizeObserver((changes) => {
    for (const { target } of changes) {
      target.querySelector(":scope > .ink-grid")?.remove();
      if (near.has(target)) draw(target);
    }
  });
  for (const grid of wrap.querySelectorAll(".grid")) {
    seen.observe(grid);
    resized.observe(grid);
  }
  stopGrids = () => {
    seen.disconnect();
    resized.disconnect();
  };
  scrollToToday();
}

// As the app opens: today's month in the middle of the screen, older months above.
const scrollToToday = () => document.getElementById(`m${isoDate(new Date()).slice(0, 7)}`)?.scrollIntoView({ block: "center" });

// ---- Settings (read-only: they are changed on the tablet) ------------------------------------

function showSettings() {
  titleEl.textContent = "Settings";
  todayBtn.hidden = true;
  const page = el("div", "settings");
  page.append(el("p", "muted", "These are the tablet's settings, as it last synced them. Change them on the tablet."));
  for (const section of SECTIONS) {
    const box = el("section");
    box.append(el("h2", null, section.title), el("p", "muted", section.note));
    const rows = section.toggles
      ? section.toggles.map(([key, label, note]) => [label, note, settings[key], settings[key] ? "On" : "Off"])
      : section.options.map(([value, label, note]) => [label, note, settings[section.key] === value, settings[section.key] === value ? "✓" : ""]);
    for (const [label, note, on, mark] of rows) {
      const row = el("div", `setting${on ? " on" : ""}`);
      const text = el("div");
      text.append(el("strong", null, label), el("small", null, note));
      row.append(text, el("span", "mark", mark));
      box.append(row);
    }
    page.append(box);
  }
  show(page);
  window.scrollTo(0, 0);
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
  todayBtn.hidden = true;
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
    plugins: { song: settings.plugin_song, washi: settings.plugin_washi_tape },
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
    settingsLink.hidden = false;
    if (/^\d{4}-\d{2}-\d{2}$/.test(date)) await showDay(date, run);
    else if (date === "settings") showSettings();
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
todayBtn.addEventListener("click", scrollToToday);
window.addEventListener("hashchange", route);
route();

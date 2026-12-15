// The tablet's settings as it syncs them: its `settings.txt` lines (src/settings.rs). The browser
// only shows them; the Worker refuses a browser's PUT /v1/settings. Keep labels and defaults in
// step with settings.rs.

export const SECTIONS = [
  {
    title: "Plugins",
    note: "Optional tools that load into the day toolbox only when enabled.",
    toggles: [
      ["plugin_hanzi", "Chinese word everyday", "Load daily Hanzi stroke-practice cards in the day toolbox", true],
      ["plugin_contour", "Contour line 3D", "Draw 2D contour maps and render them as smooth or block 3D terrain", false],
      ["plugin_washi_tape", "Washi tape", "Pull and place decorative patterned Japanese washi tape strips on the page", false],
      ["plugin_song", "Chinese song writing", "Search a song on lrclib.net and write its lyrics stroke by stroke", false],
    ],
  },
  {
    title: "Theme",
    note: "Choose light, dark, or match your device setting.",
    key: "theme",
    options: [
      ["auto", "Auto", "Follow system appearance"],
      ["light", "Light", "Warm paper light theme"],
      ["dark", "Dark", "Night ink dark theme"],
    ],
  },
  {
    title: "Day toolbox",
    note: "Choose whether tools show icons, labels, or both.",
    key: "toolbar",
    options: [
      ["icon_only", "Icon only", "Compact icons with active tool color"],
      ["icon_and_label", "Icon + label", "Extended toolbar with icons and text"],
      ["label_only", "Label only", "Text labels without tool icons"],
    ],
  },
  {
    title: "Date format",
    note: "Choose how dates appear on a day's diary header, or follow System.",
    key: "date_format",
    options: [
      ["system", "System", "Follow your device locale date format"],
      ["mon_day_year", "Thu, Nov 26, 2026", "Weekday, month, day, year"],
      ["day_mon_year", "Thu, 26 Nov 2026", "Weekday, day, month, year"],
      ["iso", "2026-11-26", "ISO 8601 (YYYY-MM-DD)"],
      ["slash_dmy", "26/11/2026", "Day / Month / Year"],
      ["slash_mdy", "11/26/2026", "Month / Day / Year"],
      ["cjk", "2026年11月26日", "East Asian year-month-day"],
    ],
  },
];

/** settings.rs load: unknown keys and values keep the default; a missing file is all defaults. */
export function parseSettings(payload) {
  const out = { theme: "auto", toolbar: "icon_only", date_format: "system" };
  for (const s of SECTIONS) for (const [key, , , on] of s.toggles ?? []) out[key] = on;
  for (const line of (payload ?? "").split("\n")) {
    const at = line.indexOf("=");
    if (at < 0) continue;
    const key = line.slice(0, at).trim();
    const value = line.slice(at + 1).trim();
    const section = SECTIONS.find((s) => s.key === key);
    if (section?.options.some(([v]) => v === value)) out[key] = value;
    else if (typeof out[key] === "boolean" && ["true", "1", "false", "0"].includes(value)) out[key] = value === "true" || value === "1";
  }
  return out;
}

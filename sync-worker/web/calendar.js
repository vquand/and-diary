// The app's hand-drawn calendar art (src/calendar_view.rs), as SVG: ink grid, today's ring, the
// year on its lacquer beam, and the brush rule. Keep the shapes in step with the Rust side.

const svg = (cls, viewBox, body, ratio = "none") =>
  `<svg class="${cls}" viewBox="${viewBox}" preserveAspectRatio="${ratio}" aria-hidden="true">${body}</svg>`;

/** One wobbly brush line from (x0, y0) to (x1, y1), as a closed SVG subpath (ink_grid's stroke). */
function inkStroke(x0, y0, x1, y1, phase) {
  const dx = x1 - x0, dy = y1 - y0;
  const length = Math.hypot(dx, dy);
  if (length <= Number.EPSILON) return "";
  const nx = -dy / length, ny = dx / length;
  let d = "";
  for (const side of [1, -1]) {
    for (let step = 0; step <= 64; step++) {
      const t = (side > 0 ? step : 64 - step) / 64;
      const travel = t * length;
      const wobble = Math.sin(travel / 31 + phase) * 0.55 + Math.sin(travel / 13 + phase * 2) * 0.18;
      const pressure = 0.65 + 0.35 * Math.sin(travel / 23 + phase);
      const taper = Math.min(t * 16, (1 - t) * 16, 1);
      const edge = wobble + side * (0.12 + pressure * taper);
      d += `${d ? "L" : "M"}${(x0 + dx * t + nx * edge).toFixed(2)} ${(y0 + dy * t + ny * edge).toFixed(2)}`;
    }
  }
  return `${d}Z`;
}

/** The grid lines over a month's weeks, drawn at the box's real size so the wobble stays in pixels. */
export function inkGrid(width, height, weeks) {
  let columns = "", rows = "";
  for (let c = 0; c <= 7; c++) columns += inkStroke((width * c) / 7, 0, (width * c) / 7, height, c * 1.9);
  for (let r = 0; r <= weeks; r++) rows += inkStroke(0, (height * r) / weeks, width, (height * r) / weeks, r * 2.3 + 0.7);
  // Two paths in one translucent group: crossings neither darken nor cancel out.
  return svg("ink-grid", `0 0 ${width} ${height}`, `<g opacity="0.45"><path d="${columns}"/><path d="${rows}"/></g>`);
}

export const inkRing = () => svg("ink-ring", "0 0 30 30",
  '<path d="M22.2 3.3C9.3-1.8 0.3 6.9 3.6 17.7C5.7 31.5 23.1 31.2 25.8 21.6C31.5 11.1 27 2.1 18.3 2.4"/>');

export const brushRule = () => svg("brush-rule", "0 0 1 1",
  '<path d="M0 .5Q.35 .05 .96 .25L1 .5Q.55 .65 .02 .8Z"/>');

export function yearPost(year) {
  const rect = (x0, y0, x1, y1, cls) => `<rect class="${cls}" x="${x0}" y="${y0}" width="${(x1 - x0).toFixed(2)}" height="${(y1 - y0).toFixed(2)}"/>`;
  const body =
    '<path class="wood" d="M0 0Q.04 .14 .12 .14L.88 .14Q.96 .14 1 0L.94 .26L.06 .26Z"/>' +
    rect(0.14, 0.26, 0.24, 0.36, "wood bracket") + rect(0.76, 0.26, 0.86, 0.36, "wood bracket") +
    rect(0.08, 0.36, 0.92, 0.94, "lacquer") +
    rect(0.08, 0.36, 0.92, 0.43, "shade") + rect(0.08, 0.87, 0.92, 0.94, "shade") +
    rect(0.02, 0.4, 0.08, 0.9, "wood") + rect(0.92, 0.4, 0.98, 0.9, "wood");
  return `<span class="year-post">${svg("", "0 0 1 1", body)}<span>${year}</span></span>`;
}

/** Whether a day's items hold a practiced hanzi or song card (calendar.rs has_completed_hanzi). */
export function hasCompletedHanzi(itemsJson) {
  try {
    const items = JSON.parse(itemsJson ?? "[]");
    return Array.isArray(items) && items.some((i) => (i?.kind === "hanzi" || i?.kind === "song") && Number(i.score) > 0);
  } catch {
    return false;
  }
}

// The web editor keeps its own copies of the app's pins and brushes. Pin and brush ids are stored
// in diary files, so a copy that drifts writes or shows the wrong thing: this test keeps them equal.
import assert from "node:assert/strict";
import { existsSync, readFileSync } from "node:fs";
import { describe, it } from "node:test";

const root = new URL("../../", import.meta.url).pathname; // the repo
const read = (path: string): string => readFileSync(root + path, "utf8");
const kotlin = "app/src/main/java/io/github/vquand/anddiary/";
const editor = read("sync-worker/web/editor.js");
const app = read("sync-worker/web/app.js");

/** The JS literal assigned to `const name = ...;` in [source]. */
function literal(source: string, name: string): any {
  const match = new RegExp(`const ${name} = ([\\s\\S]*?);\\n`).exec(source);
  assert.ok(match, `${name} not found`);
  return Function(`return (${match[1]})`)();
}

const hex = (argb: string) => argb.slice(-6).toLowerCase(); // 0xff283948 -> 283948
const num = (body: string, key: string) => Number(new RegExp(`${key} = ([\\d.]+)f?`).exec(body)?.[1]);

describe("web copies of the app's pins and brushes", () => {
  it("pin codes and artwork match src/pins.rs", () => {
    const rust = [...read("src/pins.rs").matchAll(/^\s+(\w+) = (\d+),$/gm)].map(([, name, code]) => [Number(code), name.toLowerCase()]);
    const web = literal(app, "PIN_FILES") as (string | null)[];
    assert.deepEqual(web.map((name, code) => [code, name]).slice(1), rust);
    for (const name of web.slice(1)) assert.ok(existsSync(`${root}assets/stickers/${name}.webp`), `${name}.webp`);
  });

  it("ink swatches match BrushBank.INK_SWATCHES", () => {
    const block = /INK_SWATCHES = intArrayOf\(([\s\S]*?)\)\n/.exec(read(`${kotlin}BrushBank.kt`))![1];
    assert.deepEqual(literal(editor, "SWATCHES"), [...block.matchAll(/0x(\w{8})/g)].map(([, v]) => hex(v)));
  });

  it("song card sizes match SongCardSize", () => {
    const kt = read(`${kotlin}PaperItems.kt`);
    const web = literal(editor, "SONG_CARD");
    assert.deepEqual(
      [web.title, web.titleMax, web.header, web.row, web.compactRows],
      ["TITLE_DP", "TITLE_MAX_DP", "HEADER_DP", "ROW_DP", "COMPACT_ROWS"].map((name) => num(kt, `const val ${name}`)),
    );
  });

  it("pen, brush and eraser match DiaryBrushes", () => {
    const kt = read(`${kotlin}DiaryBrushes.kt`);
    const constant = (name: string) => num(kt, `const val ${name}`);
    const floats = (name: string) => new RegExp(`val ${name} = floatArrayOf\\(([^)]*)\\)`).exec(kt)![1].split(",").map((v) => parseFloat(v));
    const color = (name: string) => hex(new RegExp(`const val ${name} = (0x\\w{8})`).exec(kt)![1]);
    const pen = literal(editor, "PEN");
    const soft = literal(editor, "SOFT");
    const eraser = literal(editor, "ERASER");
    assert.deepEqual([pen.color, pen.size, pen.min, pen.max, pen.presets],
      [color("DEFAULT_PEN_COLOR"), constant("DEFAULT_PEN_SIZE_DP"), constant("PEN_MIN_DP"), constant("PEN_MAX_DP"), floats("PEN_PRESETS_DP")]);
    assert.deepEqual([soft.color, soft.size, soft.min, soft.max, soft.presets],
      [color("DEFAULT_BRUSH_COLOR"), constant("DEFAULT_BRUSH_SIZE_DP"), constant("BRUSH_MIN_DP"), constant("BRUSH_MAX_DP"), floats("BRUSH_PRESETS_DP")]);
    assert.deepEqual([eraser.size, eraser.min, eraser.max, eraser.presets],
      [constant("DEFAULT_ERASER_SIZE_DP"), constant("ERASER_MIN_DP"), constant("ERASER_MAX_DP"), floats("ERASER_PRESETS_DP")]);
  });

  it("bank brushes match BrushBank.all", () => {
    const kt = read(`${kotlin}BrushBank.kt`);
    const all = kt.slice(kt.indexOf("val all: List<BrushSpec>"));
    const specs = all.split(/\n {8}BrushSpec\(\n/).slice(1).map((body) => ({
      id: /id = "([^"]+)"/.exec(body)![1],
      kind: num(body, "storageCode"),
      color: hex(/defaultColor = (0x\w{8})/.exec(body)![1]),
      size: num(body, "defaultSizeDp"),
      min: num(body, "minSizeDp"),
      max: num(body, "maxSizeDp"),
      opacity: num(body, "\\n {12}opacity") || 1,
    }));
    const web = (literal(editor, "BANK") as any[]).map(({ id, kind, color, size, min, max, opacity }) => ({ id, kind, color, size, min, max, opacity: opacity ?? 1 }));
    assert.deepEqual(web, specs);
  });
});

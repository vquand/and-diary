import assert from "node:assert/strict";
import { gzipSync } from "node:zlib";
import { describe, it } from "node:test";
// @ts-expect-error: plain JS module served as-is to browsers, no type declarations.
import { decodeInkFile, encodeInkFile, strokeTail, unitLengthOf } from "../web/ink.js";

const varint = (n: number) => {
  const out: number[] = [];
  while (n >= 0x80) {
    out.push((n & 0x7f) | 0x80);
    n = Math.floor(n / 128);
  }
  out.push(n);
  return out;
};
const zigzag = (n: number) => (n >= 0 ? n * 2 : -n * 2 - 1);
const float = (f: number) => {
  const b = new Uint8Array(4);
  new DataView(b.buffer).setFloat32(0, f, true);
  return [...b];
};
const message = (field: number, body: number[]) => [...varint(field * 8 + 2), ...varint(body.length), ...body];
const run = (deltas: number[], scale?: number, offset?: number) => [
  ...message(1, deltas.flatMap((d) => varint(zigzag(d)))),
  ...(scale === undefined ? [] : [0x15, ...float(scale)]),
  ...(offset === undefined ? [] : [0x1d, ...float(offset)]),
];

describe("web ink decoder", () => {
  it("reads an ADI1 file with coded numeric runs", async () => {
    const batch = gzipSync(new Uint8Array([
      ...message(1, run([10, 5, -300], 0.5, 100)),
      ...message(2, run([2, 2, 2])),
      ...message(3, run([0, 1, 1], 0.01)), // time: ignored
      ...message(4, run([50, 25, -5], 0.01)),
      0x38, 3, // tool_type = STYLUS
    ]));
    const header = new Uint8Array(8 + 17);
    const view = new DataView(header.buffer);
    view.setInt32(0, 0x41444931);
    view.setInt32(4, 1);
    view.setUint8(8, 0);
    view.setUint32(9, 0xff112233);
    view.setFloat32(13, 4.5);
    view.setFloat32(17, 0.1);
    view.setInt32(21, batch.length);
    const file = new Uint8Array([...header, ...batch]);

    const [stroke] = await decodeInkFile(file.buffer);
    assert.equal(stroke.color, "rgba(17,34,51,1)");
    assert.equal(stroke.size, 4.5);
    assert.deepEqual(stroke.points.map((p: { x: number }) => p.x), [105, 107.5, -42.5]);
    assert.deepEqual(stroke.points.map((p: { y: number }) => p.y), [2, 4, 6]);
    assert.deepEqual(stroke.points.map((p: { p: number }) => Math.round(p.p * 100)), [50, 75, 70]);
  });

  it("writes strokes the decoder reads back, and keeps untouched strokes byte for byte", async () => {
    const points = [
      { x: 10.5, y: 20, t: 0, p: 0.5, tilt: 0.3, o: 1 },
      { x: 10.5, y: 20, t: 0, p: 0.6, tilt: 0.3, o: 1 }, // same place and time: must not repeat
      { x: -4.25, y: 30.0625, t: 0.016, p: 1, tilt: 0.2, o: 6 },
    ];
    const tail = strokeTail(0.00923);
    const file = await encodeInkFile([
      { kind: 17, argb: 0xff984631, size: 18, epsilon: 0.2, payload: null, tail, points },
      { kind: 0, argb: 0xff283948, size: 5, epsilon: 0.2, payload: null, tail: strokeTail(0.00923), points: points.map((pt) => ({ ...pt, tilt: -1, o: -1 })) },
    ]);
    const [a, b] = await decodeInkFile(file.buffer);
    assert.deepEqual([a.kind, a.argb, a.size], [17, 0xff984631, 18]);
    assert.deepEqual(a.points.map((pt: { x: number }) => pt.x), [10.5, 10.5, -4.25]);
    assert.deepEqual(a.points.map((pt: { y: number }) => pt.y), [20, 20, 30.0625]);
    const ts = a.points.map((pt: { t: number }) => pt.t);
    assert.ok(ts[1] > ts[0] && ts[2] > ts[1], "times strictly increase");
    assert.ok(Math.abs(a.points[2].o - 6) < 0.002 && Math.abs(a.points[0].p - 0.5) < 0.001);
    assert.ok(b.points.every((pt: { tilt: number; o: number }) => pt.tilt === -1 && pt.o === -1), "no tilt written when a point has none");
    assert.ok(Math.abs(unitLengthOf(a.tail) - 0.00923) < 1e-7);
    const again = await encodeInkFile([a, b]);
    assert.deepEqual([...again], [...file]);
  });

  it("keeps orientation below 2π and reads the unit length only from field 8", async () => {
    // 2π - tiny rounds to 4096 steps, which Ink decodes as exactly 2π and rejects; it must wrap to 0.
    const pts = [
      { x: 0, y: 0, t: 0, p: 1.2, tilt: 2, o: 2 * Math.PI - 1e-5 },
      { x: 1, y: 1, t: 0.01, p: -0, tilt: 0, o: 7 },
    ];
    const [s] = await decodeInkFile((await encodeInkFile([{ kind: 0, argb: 0xff000000, size: 5, epsilon: 0.2, payload: null, tail: strokeTail(0.01), points: pts }])).buffer);
    const f32 = (v: number) => Math.fround(v);
    assert.ok(s.points.every((pt: { o: number }) => pt.o >= 0 && pt.o < f32(2 * Math.PI)), "orientation in [0, 2π)");
    assert.equal(s.points[0].p, 1); // pressure clamped to [0, 1]
    assert.ok(s.points[0].tilt <= f32(Math.PI / 2));
    // No field 8, and a noise seed holding 0x45 (field 8's key byte): no unit length.
    const tail = new Uint8Array([0x38, 3, 0x4d, 0x45, 0, 0x80, 0x7f]);
    assert.equal(unitLengthOf(tail), null);
    assert.ok(Math.abs(unitLengthOf(strokeTail(0.01))! - 0.01) < 1e-9);
  });
});

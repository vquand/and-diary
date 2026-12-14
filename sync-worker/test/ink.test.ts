import assert from "node:assert/strict";
import { gzipSync } from "node:zlib";
import { describe, it } from "node:test";
// @ts-expect-error: plain JS module served as-is to browsers, no type declarations.
import { decodeInkFile } from "../web/ink.js";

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
});

// Reads and writes the app's .ink file (see AGENTS.md): big-endian header "ADI1", a stroke count,
// then records of brush kind, ARGB color, size, epsilon and a gzip AndroidX Ink StrokeInputBatch.
// The batch is ink.proto.CodedStrokeInputBatch: x = 1, y = 2, elapsed seconds = 3, pressure = 4,
// tilt = 5, orientation = 6, each a CodedNumericRun { repeated sint32 deltas = 1 [packed];
// float scale = 2 [default 1]; float offset = 3 }, where value[i] = offset + scale * (deltas[0] +
// ... + deltas[i]); then tool type (7 = STYLUS) and fields 8-10, which the app writes as 5.

const MAGIC = 0x41444931;

async function gunzip(bytes) {
  const stream = new Blob([bytes]).stream().pipeThrough(new DecompressionStream("gzip"));
  return new Uint8Array(await new Response(stream).arrayBuffer());
}

/** Yields [fieldNumber, wireType, value] for each field; value is a number or a byte slice. */
function* protoFields(buf) {
  const view = new DataView(buf.buffer, buf.byteOffset, buf.byteLength);
  let pos = 0;
  const varint = () => {
    let result = 0;
    let shift = 1;
    for (;;) {
      if (pos >= buf.length) throw new Error("Truncated varint");
      const b = buf[pos++];
      result += (b & 0x7f) * shift;
      if (b < 0x80) return result;
      shift *= 128;
    }
  };
  while (pos < buf.length) {
    const key = varint();
    const field = Math.floor(key / 8);
    const wire = key & 7;
    if (wire === 0) yield [field, wire, varint()];
    else if (wire === 1) {
      if (pos + 8 > buf.length) throw new Error("Truncated field");
      yield [field, wire, buf.subarray(pos, pos + 8)];
      pos += 8;
    }
    else if (wire === 2) {
      const len = varint();
      if (pos + len > buf.length) throw new Error("Truncated field");
      yield [field, wire, buf.subarray(pos, pos + len)];
      pos += len;
    } else if (wire === 5) {
      yield [field, wire, view.getFloat32(pos, true)];
      pos += 4;
    } else throw new Error(`Unsupported wire type ${wire}`);
  }
}

const unzigzag = (n) => (n % 2 === 0 ? n / 2 : -(n + 1) / 2);

function numericRun(buf) {
  const deltas = [];
  let scale = 1;
  let offset = 0;
  for (const [field, wire, value] of protoFields(buf)) {
    if (field === 1 && wire === 2) for (const v of packedVarints(value)) deltas.push(unzigzag(v));
    else if (field === 1 && wire === 0) deltas.push(unzigzag(value));
    else if (field === 2 && wire === 5) scale = value;
    else if (field === 3 && wire === 5) offset = value;
  }
  let sum = 0;
  return deltas.map((d) => offset + scale * (sum += d));
}

function* packedVarints(bytes) {
  let value = 0;
  let shift = 1;
  for (const b of bytes) {
    value += (b & 0x7f) * shift;
    shift *= 128;
    if (b < 0x80) {
      yield value;
      value = 0;
      shift = 1;
    }
  }
}

/**
 * Decodes one gzip StrokeInputBatch into points {x, y, t, p, tilt, o} (t in seconds; p, tilt and o
 * are -1 when the batch has none) and `tail`: the raw bytes of every other field (tool type and
 * the rest), which encodeBatch writes back unchanged.
 */
export async function decodeBatch(gz) {
  const pb = await gunzip(gz);
  const runs = {};
  const tail = [];
  let pos = 0;
  for (const [field, wire, value] of protoFields(pb)) {
    const start = pos;
    pos = nextFieldEnd(pb, start);
    if (wire === 2 && field >= 1 && field <= 6) runs[field] = numericRun(value);
    else tail.push(...pb.subarray(start, pos));
  }
  const xs = runs[1] ?? [];
  const at = (run, i) => run?.[i] ?? -1;
  const points = xs.map((x, i) => ({
    x, y: runs[2]?.[i] ?? 0, t: runs[3]?.[i] ?? i / 120, p: at(runs[4], i), tilt: at(runs[5], i), o: at(runs[6], i),
  }));
  return { points, tail: new Uint8Array(tail) };
}

/** Byte offset just past the field starting at [start]. */
function nextFieldEnd(buf, start) {
  let pos = start;
  const varint = () => {
    let result = 0;
    let shift = 1;
    for (;;) {
      const b = buf[pos++];
      result += (b & 0x7f) * shift;
      shift *= 128;
      if (b < 0x80) return result;
    }
  };
  const wire = varint() & 7;
  if (wire === 0) varint();
  else if (wire === 1) pos += 8;
  else if (wire === 2) {
    const len = varint(); // `pos += varint()` would read pos before varint() moves it
    pos += len;
  } else if (wire === 5) pos += 4;
  return pos;
}

/**
 * Decodes a whole .ink file into strokes {kind, argb, color: "rgba()", size, epsilon, payload,
 * points, tail}. `payload` is the stored gzip batch, which encodeInkFile reuses for a stroke that
 * has not changed.
 */
export async function decodeInkFile(arrayBuffer) {
  const view = new DataView(arrayBuffer);
  if (view.getInt32(0) !== MAGIC) throw new Error("Unsupported diary ink format");
  const count = view.getInt32(4);
  let pos = 8;
  const strokes = [];
  for (let i = 0; i < count; i++) {
    const kind = view.getUint8(pos);
    const argb = view.getUint32(pos + 1);
    const size = view.getFloat32(pos + 5);
    const epsilon = view.getFloat32(pos + 9);
    const len = view.getInt32(pos + 13);
    pos += 17;
    if (len <= 0 || pos + len > arrayBuffer.byteLength) throw new Error("Invalid diary stroke size");
    const payload = new Uint8Array(arrayBuffer.slice(pos, pos + len));
    const { points, tail } = await decodeBatch(payload);
    pos += len;
    strokes.push({ kind, argb, color: argbCss(argb), size, epsilon, payload, points, tail });
  }
  return strokes;
}

export const argbCss = (argb) =>
  `rgba(${(argb >>> 16) & 255},${(argb >>> 8) & 255},${argb & 255},${((argb >>> 24) & 255) / 255})`;

// ---- Writing ------------------------------------------------------------------------------------

// Steps the app's own S Pen strokes use: time in microseconds, pressure, tilt and orientation in
// 4096ths of their range. Positions keep 1/16 px.
const STEP = { x: 1 / 16, y: 1 / 16, t: 1e-6, p: 1 / 4096, tilt: Math.PI / 2 / 4096, o: (2 * Math.PI) / 4096 };
/**
 * The fields after the runs, as the app writes them: tool type 7 = STYLUS, 8 = stroke unit length
 * (cm per px; 0.00923 on a Galaxy Tab S9), 9 = a random noise seed (fixed32), 10 = 0.
 */
export function strokeTail(unitCm) {
  const b = new Uint8Array(17);
  const view = new DataView(b.buffer);
  b.set([0x38, 3, 0x45], 0);
  view.setFloat32(3, unitCm, true);
  b[7] = 0x4d;
  view.setUint32(8, crypto.getRandomValues(new Uint32Array(1))[0], true);
  b[12] = 0x55; // float 0 follows
  return b;
}

/** Field 8 of a stored stroke's tail (see strokeTail), or null. */
export function unitLengthOf(tail) {
  for (const [field, wire, value] of protoFields(tail)) {
    if (field === 8 && wire === 5) return Number.isFinite(value) && value > 0 ? value : null;
  }
  return null;
}

const varintBytes = (n, out) => {
  while (n >= 0x80) {
    out.push((n % 128) | 0x80);
    n = Math.floor(n / 128);
  }
  out.push(n);
};
const lenField = (field, body, out) => {
  varintBytes(field * 8 + 2, out);
  varintBytes(body.length, out);
  for (const b of body) out.push(b);
};

// Ink's ranges, in steps: pressure [0, 1] and tilt [0, π/2] end at 4096 steps; orientation is
// [0, 2π), so 4096 steps (which decodes to exactly 2π as a float) wraps to 0.
const LIMIT = {
  p: (q) => Math.min(Math.max(q, 0), 4096),
  tilt: (q) => Math.min(Math.max(q, 0), 4096),
  o: (q) => ((q % 4096) + 4096) % 4096,
};

/** A CodedNumericRun: value[i] = scale * (deltas[0] + ... + deltas[i]), offset 0. */
function runBytes(values, scale, limit = (q) => q) {
  const packed = [];
  let prev = 0;
  for (const v of values) {
    const q = limit(Math.round(v / scale));
    const d = q - prev;
    prev = q;
    varintBytes(d >= 0 ? d * 2 : -d * 2 - 1, packed);
  }
  const out = [];
  lenField(1, packed, out);
  out.push(0x15);
  const f = new Uint8Array(4);
  new DataView(f.buffer).setFloat32(0, scale, true);
  out.push(...f);
  return out;
}

async function gzip(bytes) {
  const stream = new Blob([bytes]).stream().pipeThrough(new CompressionStream("gzip"));
  return new Uint8Array(await new Response(stream).arrayBuffer());
}

/**
 * Encodes points {x, y, t, p, tilt, o} as a gzip StrokeInputBatch. Times are made strictly
 * increasing, since Ink rejects a sample that repeats the previous position and time. Pressure,
 * tilt and orientation are written only when every point has one.
 */
export async function encodeBatch(points, tail) {
  if (!points.length) throw new Error("Empty stroke");
  let last = -1;
  const ts = points.map((pt) => {
    const q = Math.max(Math.round(pt.t / STEP.t), last + 1);
    last = q;
    return q * STEP.t;
  });
  const out = [];
  lenField(1, runBytes(points.map((pt) => pt.x), STEP.x), out);
  lenField(2, runBytes(points.map((pt) => pt.y), STEP.y), out);
  lenField(3, runBytes(ts, STEP.t), out);
  const field = (n, key) => {
    if (points.every((pt) => pt[key] >= 0)) lenField(n, runBytes(points.map((pt) => pt[key]), STEP[key], LIMIT[key]), out);
  };
  field(4, "p");
  field(5, "tilt");
  field(6, "o");
  out.push(...tail);
  return gzip(new Uint8Array(out));
}

/**
 * Builds a whole .ink file. A stroke keeps its stored `payload` unless it has none (new or
 * changed), so untouched strokes are written back byte for byte.
 */
export async function encodeInkFile(strokes) {
  const payloads = [];
  for (const s of strokes) payloads.push(s.payload ?? (await encodeBatch(s.points, s.tail)));
  const total = 8 + payloads.reduce((n, p) => n + 17 + p.length, 0);
  const bytes = new Uint8Array(total);
  const view = new DataView(bytes.buffer);
  view.setInt32(0, MAGIC);
  view.setInt32(4, strokes.length);
  let pos = 8;
  strokes.forEach((s, i) => {
    view.setUint8(pos, s.kind);
    view.setUint32(pos + 1, s.argb >>> 0);
    view.setFloat32(pos + 5, s.size);
    view.setFloat32(pos + 9, s.epsilon ?? 0.2);
    view.setInt32(pos + 13, payloads[i].length);
    bytes.set(payloads[i], pos + 17);
    pos += 17 + payloads[i].length;
  });
  return bytes;
}

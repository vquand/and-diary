// Reads the app's .ink file (see AGENTS.md): big-endian header "ADI1", a stroke count, then
// records of brush kind, ARGB color, size, epsilon and a gzip AndroidX Ink StrokeInputBatch.
// The batch is ink.proto.CodedStrokeInputBatch: x = 1, y = 2, pressure = 4, each a
// CodedNumericRun { repeated sint32 deltas = 1 [packed]; float scale = 2 [default 1]; float offset = 3 },
// where value[i] = offset + scale * (deltas[0] + ... + deltas[i]).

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
    else if (wire === 1) { pos += 8; }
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

/** Decodes one gzip StrokeInputBatch into points {x, y, p} (p is -1 when there is no pressure). */
export async function decodeBatch(gz) {
  const runs = {};
  for (const [field, wire, value] of protoFields(await gunzip(gz))) {
    if (wire === 2 && (field === 1 || field === 2 || field === 4)) runs[field] = numericRun(value);
  }
  const xs = runs[1] ?? [];
  const ys = runs[2] ?? [];
  const ps = runs[4];
  return xs.map((x, i) => ({ x, y: ys[i] ?? 0, p: ps ? ps[i] : -1 }));
}

/** Decodes a whole .ink file into strokes {kind, color: "rgba()", size, points}. */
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
    const len = view.getInt32(pos + 13);
    pos += 17;
    if (len <= 0 || pos + len > arrayBuffer.byteLength) throw new Error("Invalid diary stroke size");
    const points = await decodeBatch(new Uint8Array(arrayBuffer, pos, len));
    pos += len;
    const a = ((argb >>> 24) & 255) / 255;
    const color = `rgba(${(argb >>> 16) & 255},${(argb >>> 8) & 255},${argb & 255},${a})`;
    strokes.push({ kind, color, size, points });
  }
  return strokes;
}

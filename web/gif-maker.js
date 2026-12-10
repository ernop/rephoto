// Animated GIFs made in the browser for a rephoto's blink. Each frame keeps at most 256 colours: the few the caller
// names exactly, the rest chosen by Wu's quantizer (Xiaolin Wu, "Efficient statistical computations for optimal color
// quantization", Graphics Gems II, 1991), and is dithered by Floyd and Steinberg's error diffusion, row by row in
// alternate directions; LZW codes it in GIF89a, which loops forever. The file holds the pictures, how long each shows
// and the loop, nothing else: no comment, no software's name, no date. The work runs in a worker where the browser
// gives one, so the page stays responsive.

const SIDE = 33; // Wu's histogram: 32 levels a channel, from its top 5 bits, over a plane of zeros
const at3 = (r, g, b) => (r * SIDE + g) * SIDE + b;
const MOST_CODES = 4096; // LZW's codes reach 12 bits
const MOST_KEPT = 16;

// The growing bytes of a file.
class Bytes {
  constructor(size = 1 << 16) {
    this.data = new Uint8Array(size);
    this.length = 0;
  }

  room(more) {
    if (this.length + more <= this.data.length) return;
    let size = this.data.length * 2;
    while (size < this.length + more) size *= 2;
    const data = new Uint8Array(size);
    data.set(this.data.subarray(0, this.length));
    this.data = data;
  }

  byte(value) {
    this.room(1);
    this.data[this.length] = value;
    this.length += 1;
  }

  word(value) {
    this.byte(value & 255);
    this.byte((value >> 8) & 255);
  }

  bytes(values) {
    this.room(values.length);
    this.data.set(values, this.length);
    this.length += values.length;
  }

  text(words) {
    for (const letter of words) this.byte(letter.charCodeAt(0));
  }

  done() {
    return this.data.slice(0, this.length);
  }
}

// The sum of moment m over the cells (r0, r1] x (g0, g1] x (b0, b1] of its cumulative histogram.
function sum(m, box) {
  const [r0, r1, g0, g1, b0, b1] = box;
  return m[at3(r1, g1, b1)] - m[at3(r1, g1, b0)] - m[at3(r1, g0, b1)] + m[at3(r1, g0, b0)]
    - m[at3(r0, g1, b1)] + m[at3(r0, g1, b0)] + m[at3(r0, g0, b1)] - m[at3(r0, g0, b0)];
}

// Up to `most` colours for the RGBA pixels, Wu's way: the colour cube cut again and again, each time through the box
// whose colours spread the most, where the two halves' colours lie closest to their own means; each colour the mean of
// its box. Pixels whose colour is in skip (red << 16 | green << 8 | blue) are left out, as they keep their own.
function wu(pixels, most, skip) {
  const weight = new Float64Array(SIDE ** 3);
  const red = new Float64Array(SIDE ** 3);
  const green = new Float64Array(SIDE ** 3);
  const blue = new Float64Array(SIDE ** 3);
  const squares = new Float64Array(SIDE ** 3);
  for (let i = 0; i < pixels.length; i += 4) {
    const r = pixels[i];
    const g = pixels[i + 1];
    const b = pixels[i + 2];
    if (skip.length && skip.includes((r << 16) | (g << 8) | b)) continue;
    const cell = at3((r >> 3) + 1, (g >> 3) + 1, (b >> 3) + 1);
    weight[cell] += 1;
    red[cell] += r;
    green[cell] += g;
    blue[cell] += b;
    squares[cell] += r * r + g * g + b * b;
  }
  // Each cell becomes the sum of every cell at or below it in all three channels.
  for (const m of [weight, red, green, blue, squares]) {
    for (let r = 1; r < SIDE; r += 1) {
      const area = new Float64Array(SIDE);
      for (let g = 1; g < SIDE; g += 1) {
        let line = 0;
        for (let b = 1; b < SIDE; b += 1) {
          const cell = at3(r, g, b);
          line += m[cell];
          area[b] += line;
          m[cell] = m[cell - SIDE * SIDE] + area[b];
        }
      }
    }
  }
  const moments = [weight, red, green, blue];
  const cells = ([r0, r1, g0, g1, b0, b1]) => (r1 - r0) * (g1 - g0) * (b1 - b0);
  const spread = (box) => {
    const w = sum(weight, box);
    return w ? sum(squares, box) - (sum(red, box) ** 2 + sum(green, box) ** 2 + sum(blue, box) ** 2) / w : 0;
  };
  // Where to cut box across axis (0 red, 1 green, 2 blue), and how much that leaves its halves apart.
  const bestCut = (box, axis, whole) => {
    let best = 0;
    let cut = -1;
    const part = box.slice();
    for (let place = box[axis * 2] + 1; place < box[axis * 2 + 1]; place += 1) {
      part[axis * 2 + 1] = place;
      const w = sum(weight, part);
      const rest = whole[0] - w;
      if (!w || !rest) continue;
      const r = sum(red, part);
      const g = sum(green, part);
      const b = sum(blue, part);
      const score = (r * r + g * g + b * b) / w
        + ((whole[1] - r) ** 2 + (whole[2] - g) ** 2 + (whole[3] - b) ** 2) / rest;
      if (score > best) {
        best = score;
        cut = place;
      }
    }
    return [best, cut];
  };
  // Cuts box in two, keeping the lower half in it; the upper half, or null where nothing divides it.
  const split = (box) => {
    const whole = moments.map((m) => sum(m, box));
    const [r, g, b] = [0, 1, 2].map((axis) => bestCut(box, axis, whole));
    const [, cut, axis] = r[0] >= g[0] && r[0] >= b[0] ? [...r, 0] : g[0] >= b[0] ? [...g, 1] : [...b, 2];
    if (cut < 0) return null;
    const upper = box.slice();
    upper[axis * 2] = cut;
    box[axis * 2 + 1] = cut;
    return upper;
  };
  const boxes = [[0, SIDE - 1, 0, SIDE - 1, 0, SIDE - 1]];
  const spreads = [0];
  let next = 0;
  while (boxes.length < most) {
    const upper = split(boxes[next]);
    if (upper) {
      spreads[next] = cells(boxes[next]) > 1 ? spread(boxes[next]) : 0;
      boxes.push(upper);
      spreads.push(cells(upper) > 1 ? spread(upper) : 0);
    } else {
      spreads[next] = 0;
    }
    next = spreads.indexOf(Math.max(...spreads));
    if (spreads[next] <= 0) break;
  }
  const colours = [];
  for (const box of boxes) {
    const w = sum(weight, box);
    if (w) colours.push([sum(red, box) / w, sum(green, box) / w, sum(blue, box) / w].map(Math.round));
  }
  return colours;
}

// Each pixel's colour in the palette (red, green, blue, one after another): a kept colour where the pixel is exactly
// that, taking none of its neighbours' error, else the nearest, Floyd-Steinberg dithered over the first `dithered`
// rows; rows below them take the nearest alone.
function indices(pixels, width, height, palette, kept, dithered) {
  const count = palette.length / 3;
  const out = new Uint8Array(width * height);
  const exact = kept.map(([r, g, b]) => (r << 16) | (g << 8) | b);
  // The nearest colour of each cell of 4 levels a channel, found once, from the cell's middle: the colours in order of
  // green, searched outward from the cell's green until green alone is farther than the nearest so far.
  const known = new Int16Array(1 << 18).fill(-1);
  const order = Int32Array.from({ length: count }, (_, k) => k).sort((a, b) => palette[a * 3 + 1] - palette[b * 3 + 1]);
  const from = new Int32Array(257); // the first place in order whose green is at least the index
  for (let level = 0, place = 0; level <= 256; level += 1) {
    while (place < count && palette[order[place] * 3 + 1] < level) place += 1;
    from[level] = place;
  }
  const nearest = (r, g, b) => {
    const cell = ((r >> 2) << 12) | ((g >> 2) << 6) | (b >> 2);
    let found = known[cell];
    if (found < 0) {
      const mr = (r & 252) + 2;
      const mg = (g & 252) + 2;
      const mb = (b & 252) + 2;
      let least = Infinity;
      const near = (k) => {
        const dr = mr - palette[k * 3];
        const dg = mg - palette[k * 3 + 1];
        const db = mb - palette[k * 3 + 2];
        const distance = dr * dr + dg * dg + db * db;
        if (distance < least) {
          least = distance;
          found = k;
        }
      };
      for (let place = from[mg]; place < count; place += 1) {
        const k = order[place];
        if ((palette[k * 3 + 1] - mg) ** 2 >= least) break;
        near(k);
      }
      for (let place = from[mg] - 1; place >= 0; place -= 1) {
        const k = order[place];
        if ((mg - palette[k * 3 + 1]) ** 2 >= least) break;
        near(k);
      }
      known[cell] = found;
    }
    return found;
  };
  const level = (value) => (value <= 0 ? 0 : value >= 255 ? 255 : Math.round(value));
  let here = new Float32Array((width + 2) * 3);
  let below = new Float32Array((width + 2) * 3);
  for (let y = 0; y < height; y += 1) {
    const dither = y < dithered;
    const step = y % 2 ? -1 : 1;
    for (let n = 0, x = step > 0 ? 0 : width - 1; n < width; n += 1, x += step) {
      const p = y * width + x;
      const e = (x + 1) * 3;
      let r = pixels[p * 4];
      let g = pixels[p * 4 + 1];
      let b = pixels[p * 4 + 2];
      const own = exact.length ? exact.indexOf((r << 16) | (g << 8) | b) : -1;
      if (own >= 0) {
        out[p] = own;
        continue;
      }
      if (dither) {
        r = level(r + here[e]);
        g = level(g + here[e + 1]);
        b = level(b + here[e + 2]);
      }
      const k = nearest(r, g, b);
      out[p] = k;
      if (!dither) continue;
      const er = r - palette[k * 3];
      const eg = g - palette[k * 3 + 1];
      const eb = b - palette[k * 3 + 2];
      const ahead = e + step * 3;
      const behind = e - step * 3;
      here[ahead] += er * 0.4375;
      here[ahead + 1] += eg * 0.4375;
      here[ahead + 2] += eb * 0.4375;
      below[behind] += er * 0.1875;
      below[behind + 1] += eg * 0.1875;
      below[behind + 2] += eb * 0.1875;
      below[e] += er * 0.3125;
      below[e + 1] += eg * 0.3125;
      below[e + 2] += eb * 0.3125;
      below[ahead] += er * 0.0625;
      below[ahead + 1] += eg * 0.0625;
      below[ahead + 2] += eb * 0.0625;
    }
    [here, below] = [below, here];
    below.fill(0);
  }
  return out;
}

// The palette indices LZW-coded as GIF codes them, from codes of least + 1 bits up to 12, starting afresh each time
// the 4,096 codes are used up; table is MOST_CODES << 8 entries, each a code stamped with the round that set it.
function lzw(map, least, table) {
  const out = new Bytes(Math.max(1 << 12, map.length >> 1));
  const clear = 1 << least;
  const end = clear + 1;
  let size = least + 1;
  let free = end + 1;
  let round = 1;
  let held = 0;
  let bits = 0;
  const put = (code) => {
    held |= code << bits;
    bits += size;
    while (bits >= 8) {
      out.byte(held & 255);
      held >>>= 8;
      bits -= 8;
    }
  };
  table.fill(0);
  put(clear);
  let prefix = map[0];
  for (let i = 1; i < map.length; i += 1) {
    const k = map[i];
    const key = (prefix << 8) | k;
    const entry = table[key];
    if (entry >>> 12 === round) {
      prefix = entry & 4095;
      continue;
    }
    put(prefix);
    if (free < MOST_CODES) {
      table[key] = (round << 12) | free;
      free += 1;
      if (free > 1 << size) size += 1;
    } else {
      put(clear);
      round += 1;
      size = least + 1;
      free = end + 1;
    }
    prefix = k;
  }
  put(prefix);
  // The reader adds an entry for the last code too, which may widen the end code.
  if (free === 1 << size && size < 12) size += 1;
  put(end);
  if (bits > 0) out.byte(held & 255);
  return out.done();
}

// A GIF89a written a frame at a time, every frame the whole picture, looping forever.
export class GifWriter {
  constructor(width, height) {
    if (!(Number.isInteger(width) && Number.isInteger(height) && width >= 1 && height >= 1
      && width <= 65535 && height <= 65535)) {
      throw new RangeError(`A GIF is 1 to 65,535 pixels a side, not ${width} x ${height}`);
    }
    this.width = width;
    this.height = height;
    this.table = new Int32Array(MOST_CODES << 8);
    this.file = new Bytes();
    this.file.text('GIF89a');
    this.file.word(width);
    this.file.word(height);
    this.file.bytes([0x70, 0, 0]); // no colour table for the whole file, each frame its own; square pixels
    // The loop, forever: Netscape's application extension, which every browser reads.
    this.file.bytes([0x21, 0xff, 11]);
    this.file.text('NETSCAPE2.0');
    this.file.bytes([3, 1, 0, 0, 0]);
  }

  // One frame: RGBA pixels, width x height, shown for delay hundredths of a second. keep: colours ([red, green,
  // blue]) kept exactly where a pixel has them, such as the black around a photo; dithered: how many rows from the top
  // are dithered, the rest each taking its nearest colour, as text does best.
  add(pixels, delay, { keep = [], dithered = this.height } = {}) {
    const { width, height, file } = this;
    if (pixels.length !== width * height * 4) throw new RangeError('A frame has the GIF\'s own size');
    const kept = [];
    for (const colour of keep.slice(0, MOST_KEPT)) {
      const [r, g, b] = colour.map((value) => Math.min(255, Math.max(0, Math.round(value))));
      if (!kept.some(([kr, kg, kb]) => kr === r && kg === g && kb === b)) kept.push([r, g, b]);
    }
    const skip = kept.map(([r, g, b]) => (r << 16) | (g << 8) | b);
    const colours = [...kept, ...wu(pixels, 256 - kept.length, skip)];
    if (!colours.length) colours.push([0, 0, 0]);
    const palette = new Uint8Array(colours.flat());
    const map = indices(pixels, width, height, palette, kept, dithered);
    const bits = Math.max(1, Math.ceil(Math.log2(colours.length)));
    const time = Math.min(65535, Math.max(0, Math.round(delay)));
    // How the frame shows: left in place under the next, which covers it, for its time.
    file.bytes([0x21, 0xf9, 4, 0x04, time & 255, time >> 8, 0, 0]);
    file.byte(0x2c);
    file.word(0);
    file.word(0);
    file.word(width);
    file.word(height);
    file.byte(0x80 | (bits - 1)); // its own colour table, of 2 ** bits colours; not interlaced
    const table = new Uint8Array(3 << bits);
    table.set(palette);
    file.bytes(table);
    const least = Math.max(2, bits);
    file.byte(least);
    const codes = lzw(map, least, this.table);
    for (let at = 0; at < codes.length; at += 255) {
      const piece = codes.subarray(at, Math.min(at + 255, codes.length));
      file.byte(piece.length);
      file.bytes(piece);
    }
    file.byte(0);
  }

  finish() {
    this.file.byte(0x3b);
    return this.file.done();
  }
}

// As a worker: start, then each frame, then finish, each answered by its id.
if (typeof WorkerGlobalScope !== 'undefined' && self instanceof WorkerGlobalScope) {
  let writer = null;
  self.addEventListener('message', ({ data }) => {
    try {
      if (data.kind === 'start') writer = new GifWriter(data.width, data.height);
      else if (data.kind === 'frame') writer.add(new Uint8ClampedArray(data.pixels), data.delay, data.options);
      else if (data.kind === 'finish') {
        const bytes = writer.finish();
        self.postMessage({ id: data.id, bytes }, [bytes.buffer]);
        return;
      }
      self.postMessage({ id: data.id });
    } catch (error) {
      self.postMessage({ id: data.id, error: error.message || String(error) });
    }
  });
}

// This file run as a worker, answering once it has started; null where the browser runs none.
async function worker(width, height) {
  let thread;
  try {
    thread = new Worker(import.meta.url, { type: 'module' });
  } catch {
    return null;
  }
  const waiting = new Map();
  let last = 0;
  const fail = (error) => {
    for (const { reject } of waiting.values()) reject(error);
    waiting.clear();
  };
  thread.addEventListener('message', ({ data }) => {
    const call = waiting.get(data.id);
    if (!call) return;
    waiting.delete(data.id);
    if (data.error) call.reject(new Error(data.error));
    else call.resolve(data);
  });
  thread.addEventListener('error', (event) => {
    event.preventDefault();
    fail(new Error(event.message || 'The GIF\'s worker stopped'));
  });
  const call = (message, transfer = []) => new Promise((resolve, reject) => {
    last += 1;
    waiting.set(last, { resolve, reject });
    thread.postMessage({ ...message, id: last }, transfer);
  });
  try {
    await Promise.race([call({ kind: 'start', width, height }), new Promise((resolve, reject) => {
      setTimeout(() => reject(new Error('The worker did not start')), 10000);
    })]);
  } catch {
    thread.terminate();
    return null;
  }
  return {
    add: (pixels, delay, options) => call({ kind: 'frame', pixels: pixels.buffer, delay, options }, [pixels.buffer]),
    async finish() {
      const { bytes } = await call({ kind: 'finish' });
      thread.terminate();
      return new Blob([bytes], { type: 'image/gif' });
    },
    stop() {
      thread.terminate();
      fail(new Error('Stopped'));
    },
  };
}

// A GIF of width x height made a frame at a time: await add(pixels, delay, options) for each (GifWriter's add; the
// pixels' buffer goes to the worker), then finish() for its Blob; stop() gives up. In a worker where the browser gives
// one, else here, letting the page draw between frames.
export async function gifMaker(width, height) {
  const thread = await worker(width, height);
  if (thread) return thread;
  const writer = new GifWriter(width, height);
  return {
    async add(pixels, delay, options) {
      await new Promise((resolve) => { setTimeout(resolve, 0); });
      writer.add(pixels, delay, options);
    },
    async finish() {
      return new Blob([writer.finish()], { type: 'image/gif' });
    },
    stop() {},
  };
}

// Draws the part [sx, sy, sw, sh] of a picture (an img or canvas, in its own pixels) into the context at [dx, dy, dw,
// dh], halved first while it is more than twice too big: one step that shrinks more reads only some of the pixels under
// each new one, which makes fine detail sparkle.
export function drawPart(context, picture, [sx, sy, sw, sh], [dx, dy, dw, dh]) {
  let source = picture;
  let part = [sx, sy, sw, sh];
  while (part[2] > dw * 2 && part[3] > dh * 2) {
    const canvas = document.createElement('canvas');
    canvas.width = Math.max(1, Math.round(part[2] / 2));
    canvas.height = Math.max(1, Math.round(part[3] / 2));
    const half = canvas.getContext('2d');
    half.imageSmoothingEnabled = true;
    half.imageSmoothingQuality = 'high';
    half.drawImage(source, ...part, 0, 0, canvas.width, canvas.height);
    source = canvas;
    part = [0, 0, canvas.width, canvas.height];
  }
  context.imageSmoothingEnabled = true;
  context.imageSmoothingQuality = 'high';
  context.drawImage(source, ...part, dx, dy, dw, dh);
}

// A CSS colour's red, green and blue, as the browser paints it.
export function channels(css) {
  const canvas = document.createElement('canvas');
  canvas.width = 1;
  canvas.height = 1;
  const context = canvas.getContext('2d', { willReadFrequently: true });
  context.fillStyle = css;
  context.fillRect(0, 0, 1, 1);
  const [r, g, b] = context.getImageData(0, 0, 1, 1).data;
  return [r, g, b];
}

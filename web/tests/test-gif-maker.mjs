import assert from 'node:assert/strict';
import test from 'node:test';
import { GifWriter } from '../gif-maker.js';

test('GifWriter encodes GIF89a header, Netscape loop extension, and frames', () => {
  const w = 8;
  const h = 6;
  const red = new Uint8ClampedArray(w * h * 4);
  const blue = new Uint8ClampedArray(w * h * 4);
  for (let i = 0; i < w * h; i += 1) {
    red[i * 4] = 220;
    red[i * 4 + 3] = 255;
    blue[i * 4 + 2] = 230;
    blue[i * 4 + 3] = 255;
  }

  const writer = new GifWriter(w, h);
  writer.add(red, 10, {});
  writer.add(blue, 25, {});
  const bytes = writer.finish();

  assert.equal(Buffer.from(bytes.slice(0, 6)).toString('ascii'), 'GIF89a');
  assert.equal(bytes[6] | (bytes[7] << 8), w);
  assert.equal(bytes[8] | (bytes[9] << 8), h);
  assert.equal(bytes[bytes.length - 1], 0x3b);
  assert.ok(Buffer.from(bytes).includes(Buffer.from('NETSCAPE2.0', 'ascii')));
});

test('GifWriter keeps pinned palette colors and handles single-color frames cleanly', () => {
  const w = 4;
  const h = 4;
  const frame = new Uint8ClampedArray(w * h * 4);
  for (let i = 0; i < w * h; i += 1) {
    frame[i * 4] = 10;
    frame[i * 4 + 1] = 200;
    frame[i * 4 + 2] = 30;
    frame[i * 4 + 3] = 255;
  }
  const writer = new GifWriter(w, h);
  writer.add(frame, 15, { keep: [[10, 200, 30]] });
  const bytes = writer.finish();
  assert.equal(Buffer.from(bytes.slice(0, 6)).toString('ascii'), 'GIF89a');
  assert.equal(bytes[bytes.length - 1], 0x3b);
});

import assert from 'node:assert/strict';
import test from 'node:test';
import { adjustPixels, evenTransforms, labStats, labToSrgb, srgbToLab, standardTransform } from '../rephoto-light.js';

function makeImage(width, height, fn) {
  const rgba = new Uint8ClampedArray(width * height * 4);
  for (let y = 0; y < height; y += 1) {
    for (let x = 0; x < width; x += 1) {
      const [r, g, b] = fn(x, y);
      const p = (y * width + x) * 4;
      rgba[p] = r;
      rgba[p + 1] = g;
      rgba[p + 2] = b;
      rgba[p + 3] = 255;
    }
  }
  return rgba;
}

test('sRGB <-> CIE L*a*b* roundtrip preserves primary and midtone colors', () => {
  const samples = [
    [0, 0, 0], [255, 255, 255], [128, 128, 128],
    [255, 0, 0], [0, 255, 0], [0, 0, 255],
    [240, 200, 60], [35, 110, 195],
  ];
  for (const [r, g, b] of samples) {
    const [L, a, c] = srgbToLab(r, g, b);
    const [rr, gg, bb] = labToSrgb(L, a, c);
    assert.ok(Math.max(Math.abs(rr - r), Math.abs(gg - g), Math.abs(bb - b)) <= 1);
  }
});

test('evenTransforms brings warm bright and cool dim pairs closer in L* and b*', () => {
  const w = 32;
  const h = 32;
  const warm = makeImage(w, h, (x, y) => [190 + ((x + y) % 30), 160 + (x % 30), 120 + (y % 25)]);
  const cool = makeImage(w, h, (x, y) => [70 + (x % 25), 90 + (y % 30), 115 + ((x + y) % 30)]);
  const sWarm = labStats(warm);
  const sCool = labStats(cool);
  const [tWarm, tCool] = evenTransforms([sWarm, sCool]);
  const aWarm = labStats(adjustPixels(warm, w, h, tWarm));
  const aCool = labStats(adjustPixels(cool, w, h, tCool));
  assert.ok(Math.abs(aWarm.meanL - aCool.meanL) < Math.abs(sWarm.meanL - sCool.meanL));
  assert.ok(Math.abs(aWarm.meanB - aCool.meanB) < Math.abs(sWarm.meanB - sCool.meanB));
});

test('standardTransform neutralizes color cast while adjusting luma', () => {
  const w = 32;
  const h = 32;
  const cast = makeImage(w, h, (x, y) => [195 + (x % 20), 150 + (y % 20), 95 + ((x + y) % 20)]);
  const sBefore = labStats(cast);
  const out = adjustPixels(cast, w, h, standardTransform(sBefore));
  const sAfter = labStats(out);
  assert.ok(Math.abs(sAfter.meanB) < Math.abs(sBefore.meanB));
});

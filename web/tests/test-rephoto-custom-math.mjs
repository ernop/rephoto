import assert from 'node:assert/strict';
import test from 'node:test';
import { applyHomography, invert3x3, mapTargetToSource, solveCustom } from '../rephoto-custom-math.js';

test('solveCustom recovers synthetic affine/projective point-and-line match cleanly', () => {
  const sizeA = [800, 600];
  const sizeB = [800, 600];
  const shiftX = 24;
  const shiftY = -12;
  const scale = 1.05;

  const mapPt = (x, y) => [x * scale + shiftX, y * scale + shiftY];
  const rawPts = [[120, 120], [660, 140], [640, 480], [140, 470], [400, 300]];
  const points = rawPts.map(([x, y], id) => {
    const [bx, by] = mapPt(x, y);
    return { id: `p${id}`, ax: x, ay: y, bx, by, enabled: true };
  });
  const lines = [
    {
      id: 'l0',
      a: [[100, 250], [700, 250]],
      b: [mapPt(180, 250), mapPt(620, 250)],
      enabled: true,
    },
  ];

  const sol = solveCustom(sizeA, sizeB, points, lines, 'a_to_b', 'homography');
  assert.ok(sol.ok, JSON.stringify(sol));
  assert.ok(sol.healthy);
  assert.ok(sol.rms_px < 0.25, `Unexpected RMS ${sol.rms_px}`);
  const [px, py] = applyHomography(sol.homography, 300, 220);
  const [ex, ey] = mapPt(300, 220);
  assert.ok(Math.hypot(px - ex, py - ey) < 0.5);
  const hInv = invert3x3(sol.homography);
  const [sx, sy] = mapTargetToSource(hInv, 0, sizeA, ex, ey);
  assert.ok(Math.hypot(sx - 300, sy - 220) < 0.5);
});

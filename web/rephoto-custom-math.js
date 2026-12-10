// Pure client-side mixed point-and-line homography (+ optional radial lens curve k1) solver for custom pair matching,
// so dragging or nudging constraints updates the alignment, residuals and cropped frame instantaneously in the browser.

export const K1_BOUND = 0.35;

export function mat3Mul(a, b) {
  const out = [[0, 0, 0], [0, 0, 0], [0, 0, 0]];
  for (let i = 0; i < 3; i += 1) {
    for (let j = 0; j < 3; j += 1) {
      out[i][j] = a[i][0] * b[0][j] + a[i][1] * b[1][j] + a[i][2] * b[2][j];
    }
  }
  return out;
}

export function invert3x3(m) {
  const [a, b, c] = m[0];
  const [d, e, f] = m[1];
  const [g, h, i] = m[2];
  const A = e * i - f * h;
  const B = -(d * i - f * g);
  const C = d * h - e * g;
  const D = -(b * i - c * h);
  const E = a * i - c * g;
  const F = -(a * h - b * g);
  const G = b * f - c * e;
  const H = -(a * f - c * d);
  const I = a * e - b * d;
  const det = a * A + b * B + c * C;
  if (!Number.isFinite(det) || Math.abs(det) < 1e-18) return null;
  const invDet = 1 / det;
  return [
    [A * invDet, D * invDet, G * invDet],
    [B * invDet, E * invDet, H * invDet],
    [C * invDet, F * invDet, I * invDet],
  ];
}

export function applyRadial(x, y, k1, width, height) {
  if (!k1) return [x, y];
  const cx = width / 2;
  const cy = height / 2;
  const reach = Math.hypot(width, height) / 2;
  const dx = x - cx;
  const dy = y - cy;
  const r2 = (dx * dx + dy * dy) / (reach * reach);
  const factor = 1 + k1 * r2;
  return [cx + dx * factor, cy + dy * factor];
}

export function invertRadial(x, y, k1, width, height) {
  if (!k1) return [x, y, true];
  const cx = width / 2;
  const cy = height / 2;
  const reach = Math.hypot(width, height) / 2;
  const dx = x - cx;
  const dy = y - cy;
  const rd = Math.hypot(dx, dy) / reach;
  let rCap = 10;
  if (k1 < 0) {
    const rPeak = 1 / Math.sqrt(-3 * k1);
    if (rd >= rPeak * (2 / 3)) return [-1, -1, false];
    rCap = rPeak - 1e-6;
  }
  let r = Math.min(rd, rCap * 0.9);
  for (let iter = 0; iter < 8; iter += 1) {
    const f = r * (1 + k1 * r * r) - rd;
    const df = Math.max(1e-6, 1 + 3 * k1 * r * r);
    r = Math.min(rCap, Math.max(0, r - f / df));
  }
  const ratio = rd > 1e-12 ? r / rd : 1;
  return [cx + dx * ratio, cy + dy * ratio, true];
}

export function applyHomography(h, x, y) {
  const w = h[2][0] * x + h[2][1] * y + h[2][2];
  if (Math.abs(w) < 1e-12) return [0, 0, w];
  return [
    (h[0][0] * x + h[0][1] * y + h[0][2]) / w,
    (h[1][0] * x + h[1][1] * y + h[1][2]) / w,
    w,
  ];
}

export function mapSourceToTarget(h, k1, srcSize, x, y) {
  const [rx, ry] = applyRadial(x, y, k1, srcSize[0], srcSize[1]);
  return applyHomography(h, rx, ry);
}

export function mapTargetToSource(hInv, k1, srcSize, x, y) {
  const [sx, sy, w] = applyHomography(hInv, x, y);
  if (w <= 1e-9) return [-1, -1, false];
  return invertRadial(sx, sy, k1, srcSize[0], srcSize[1]);
}

function unitLine(p1, p2) {
  const dx = p2[0] - p1[0];
  const dy = p2[1] - p1[1];
  const len = Math.hypot(dx, dy);
  if (len < 1e-9) return null;
  const a = -dy / len;
  const b = dx / len;
  return [a, b, -(a * p1[0] + b * p1[1])];
}

function hartleyTransform(points) {
  if (!points.length) return null;
  let mx = 0;
  let my = 0;
  for (const [x, y] of points) {
    mx += x;
    my += y;
  }
  mx /= points.length;
  my /= points.length;
  let dist = 0;
  for (const [x, y] of points) dist += Math.hypot(x - mx, y - my);
  dist /= points.length;
  if (!Number.isFinite(dist) || dist < 1e-9) return null;
  const s = Math.SQRT2 / dist;
  return [
    [s, 0, -s * mx],
    [0, s, -s * my],
    [0, 0, 1],
  ];
}

// Smallest eigenvector of a symmetric n x n matrix via cyclic Jacobi rotations.
function smallestEigenvector(sym) {
  const n = sym.length;
  const a = sym.map((row) => row.slice());
  const v = Array.from({ length: n }, (_, i) => Array.from({ length: n }, (_, j) => (i === j ? 1 : 0)));
  for (let sweep = 0; sweep < 50; sweep += 1) {
    let maxOff = 0;
    for (let p = 0; p < n; p += 1) {
      for (let q = p + 1; q < n; q += 1) {
        const apq = a[p][q];
        if (Math.abs(apq) > maxOff) maxOff = Math.abs(apq);
        if (Math.abs(apq) < 1e-15) continue;
        const tau = (a[q][q] - a[p][p]) / (2 * apq);
        const t = tau >= 0 ? 1 / (tau + Math.sqrt(1 + tau * tau)) : -1 / (-tau + Math.sqrt(1 + tau * tau));
        const c = 1 / Math.sqrt(1 + t * t);
        const s = t * c;
        const app = a[p][p];
        const aqq = a[q][q];
        a[p][p] = app - t * apq;
        a[q][q] = aqq + t * apq;
        a[p][q] = 0;
        a[q][p] = 0;
        for (let r = 0; r < n; r += 1) {
          if (r === p || r === q) continue;
          const arp = a[r][p];
          const arq = a[r][q];
          a[r][p] = c * arp - s * arq;
          a[p][r] = a[r][p];
          a[r][q] = s * arp + c * arq;
          a[q][r] = a[r][q];
        }
        for (let r = 0; r < n; r += 1) {
          const vrp = v[r][p];
          const vrq = v[r][q];
          v[r][p] = c * vrp - s * vrq;
          v[r][q] = s * vrp + c * vrq;
        }
      }
    }
    if (maxOff < 1e-14) break;
  }
  let bestIdx = 0;
  let secondIdx = 1;
  const evals = Array.from({ length: n }, (_, i) => a[i][i]);
  const order = evals.map((val, i) => [val, i]).sort((x, y) => x[0] - y[0]);
  bestIdx = order[0][1];
  secondIdx = order[1][1];
  return {
    vector: Array.from({ length: n }, (_, r) => v[r][bestIdx]),
    minVal: order[0][0],
    secondVal: order[1][0],
    maxVal: order[n - 1][0],
    secondIdx,
  };
}

// Solve linear system M * x = b by Gaussian elimination with partial pivoting.
function solveLinear(mat, rhs) {
  const n = rhs.length;
  const a = mat.map((row, i) => [...row, rhs[i]]);
  for (let col = 0; col < n; col += 1) {
    let pivot = col;
    let best = Math.abs(a[col][col]);
    for (let row = col + 1; row < n; row += 1) {
      if (Math.abs(a[row][col]) > best) {
        best = Math.abs(a[row][col]);
        pivot = row;
      }
    }
    if (best < 1e-14) return null;
    if (pivot !== col) [a[col], a[pivot]] = [a[pivot], a[col]];
    const diag = a[col][col];
    for (let row = col + 1; row < n; row += 1) {
      const factor = a[row][col] / diag;
      for (let k = col; k <= n; k += 1) a[row][k] -= factor * a[col][k];
    }
  }
  const x = new Float64Array(n);
  for (let row = n - 1; row >= 0; row -= 1) {
    let sum = a[row][n];
    for (let k = row + 1; k < n; k += 1) sum -= a[row][k] * x[k];
    x[row] = sum / a[row][row];
  }
  return x;
}

export function homographyValid(h, dstSize, srcSize) {
  const hInv = invert3x3(h);
  if (!hInv || Math.abs(hInv[2][2]) < 1e-12) return false;
  const norm = hInv.map((row) => row.map((v) => v / hInv[2][2]));
  const [dw, dh] = dstSize;
  const [sw, sh] = srcSize;
  let vis = 0;
  for (let yi = 0; yi < 11; yi += 1) {
    const y = (yi / 10) * (dh - 1);
    for (let xi = 0; xi < 11; xi += 1) {
      const x = (xi / 10) * (dw - 1);
      const w = norm[2][0] * x + norm[2][1] * y + norm[2][2];
      if (w <= 1e-9) continue;
      const bx = (norm[0][0] * x + norm[0][1] * y + norm[0][2]) / w;
      const by = (norm[1][0] * x + norm[1][1] * y + norm[1][2]) / w;
      if (bx < 0 || bx > sw - 1 || by < 0 || by > sh - 1) continue;
      vis += 1;
      const j00 = (norm[0][0] - bx * norm[2][0]) / w;
      const j01 = (norm[0][1] - bx * norm[2][1]) / w;
      const j10 = (norm[1][0] - by * norm[2][0]) / w;
      const j11 = (norm[1][1] - by * norm[2][1]) / w;
      if (j00 * j11 - j01 * j10 <= 1e-9) return false;
    }
  }
  return vis >= 4;
}

export function overlapAndBox(h, k1, srcSize, dstSize) {
  const hInv = invert3x3(h);
  if (!hInv) return { shared: 0, box: null };
  const [sw, sh] = srcSize;
  const [dw, dh] = dstSize;
  const cols = 96;
  const rows = Math.max(12, Math.round((cols * dh) / Math.max(dw, 1)));
  const mask = new Uint8Array(rows * cols);
  let insideCount = 0;
  for (let r = 0; r < rows; r += 1) {
    const y = ((r + 0.5) / rows) * dh;
    for (let c = 0; c < cols; c += 1) {
      const x = ((c + 0.5) / cols) * dw;
      const [bx, by, ok] = mapTargetToSource(hInv, k1, srcSize, x, y);
      if (ok && bx >= 0 && bx <= sw - 1 && by >= 0 && by <= sh - 1) {
        mask[r * cols + c] = 1;
        insideCount += 1;
      }
    }
  }
  const shared = insideCount / (rows * cols);
  if (!insideCount) return { shared: 0, box: null };

  // Largest inscribed axis-aligned rectangle (monotone stack), matching rephoto_adjust._largest_rect_in_mask.
  const frameAspect = dw / Math.max(dh, 1);
  const minAspect = Math.min(0.5, frameAspect);
  const maxAspect = Math.max(2.0, frameAspect);
  const heights = new Int32Array(cols);
  let bestArea = 0;
  let best = [0, 0, 0, 0];
  for (let r = 0; r < rows; r += 1) {
    for (let c = 0; c < cols; c += 1) heights[c] = mask[r * cols + c] ? heights[c] + 1 : 0;
    const stack = [];
    for (let c = 0; c <= cols; c += 1) {
      const cur = c < cols ? heights[c] : 0;
      let start = c;
      while (stack.length && stack[stack.length - 1][1] > cur) {
        const [sx, shCells] = stack.pop();
        const swCells = c - sx;
        const pxH = (shCells * dh) / rows;
        const maxWCells = Math.min(swCells, Math.floor(((pxH * maxAspect) / dw) * cols + 1e-9));
        const pxW = (maxWCells * dw) / cols;
        if (maxWCells > 0 && pxW >= pxH * minAspect - 1e-6) {
          const area = maxWCells * shCells;
          if (area > bestArea) {
            bestArea = area;
            best = [sx + Math.floor((swCells - maxWCells) / 2), r - shCells + 1, maxWCells, shCells];
          }
        }
        start = sx;
      }
      if (cur > 0 && (!stack.length || stack[stack.length - 1][1] < cur)) stack.push([start, cur]);
    }
  }
  if (!bestArea) return { shared, box: null };
  // Shrink by half a coarse cell on each interior edge so no black border leaks in live preview.
  const x0 = Math.min(dw - 1, Math.max(0, Math.ceil(((best[0] + (best[0] > 0 ? 0.5 : 0)) / cols) * dw)));
  const y0 = Math.min(dh - 1, Math.max(0, Math.ceil(((best[1] + (best[1] > 0 ? 0.5 : 0)) / rows) * dh)));
  const x1 = Math.min(dw, Math.max(x0 + 1, Math.floor(((best[0] + best[2] - (best[0] + best[2] < cols ? 0.5 : 0)) / cols) * dw)));
  const y1 = Math.min(dh, Math.max(y0 + 1, Math.floor(((best[1] + best[3] - (best[1] + best[3] < rows ? 0.5 : 0)) / rows) * dh)));
  return { shared, box: [x0, y0, x1 - x0, y1 - y0] };
}

export function solveCustom(sizeA, sizeB, points, lines, warp = 'a_to_b', model = 'homography') {
  const srcIsA = warp === 'a_to_b';
  const srcSize = srcIsA ? sizeA : sizeB;
  const dstSize = srcIsA ? sizeB : sizeA;
  const ptPair = (p) => (srcIsA ? [[p.ax, p.ay], [p.bx, p.by]] : [[p.bx, p.by], [p.ax, p.ay]]);
  const linePair = (ln) => (srcIsA ? [ln.a, ln.b] : [ln.b, ln.a]);

  const activePts = points.filter((p) => p.enabled !== false).map(ptPair);
  const activeLines = lines.filter((ln) => ln.enabled !== false).map(linePair);
  const count = activePts.length + activeLines.length;
  const needed = model === 'homography_k1' ? 5 : 4;
  if (count < needed) {
    const label = model === 'homography_k1' ? 'Homography + lens curve (k1)' : 'Homography';
    return {
      ok: false,
      error: `${label} needs at least ${needed} active points or lines (${count} active now).`,
      homography: null,
      k1: 0,
      healthy: false,
      rms_px: null,
      max_px: null,
      point_residuals: [],
      line_residuals: [],
      shared: null,
      auto_box: null,
    };
  }

  const allSrc = [];
  const allDst = [];
  for (const [ps, pd] of activePts) {
    allSrc.push(ps);
    allDst.push(pd);
  }
  for (const [ls, ld] of activeLines) {
    allSrc.push(ls[0], ls[1]);
    allDst.push(ld[0], ld[1]);
  }
  const ts = hartleyTransform(allSrc);
  const td = hartleyTransform(allDst);
  if (!ts || !td) {
    return {
      ok: false,
      error: 'Active points and lines are degenerate (coincident).',
      homography: null,
      k1: 0,
      healthy: false,
      rms_px: null,
      max_px: null,
      point_residuals: [],
      line_residuals: [],
      shared: null,
      auto_box: null,
    };
  }
  const norm = (t, p) => [t[0][0] * p[0] + t[0][2], t[1][1] * p[1] + t[1][2]];

  const rows = [];
  for (const [ps, pd] of activePts) {
    const [x, y] = norm(ts, ps);
    const [u, v] = norm(td, pd);
    rows.push([-x, -y, -1, 0, 0, 0, u * x, u * y, u]);
    rows.push([0, 0, 0, -x, -y, -1, v * x, v * y, v]);
  }
  for (const [ls, ld] of activeLines) {
    const s1 = norm(ts, ls[0]);
    const s2 = norm(ts, ls[1]);
    const lt = unitLine(norm(td, ld[0]), norm(td, ld[1]));
    if (!lt) {
      return {
        ok: false,
        error: 'A line has identical endpoints on the target image.',
        homography: null,
        k1: 0,
        healthy: false,
        rms_px: null,
        max_px: null,
        point_residuals: [],
        line_residuals: [],
        shared: null,
        auto_box: null,
      };
    }
    const [a, b, c] = lt;
    for (const [x, y] of [s1, s2]) rows.push([a * x, a * y, a, b * x, b * y, b, c * x, c * y, c]);
  }

  // Gram matrix AtA (9 x 9).
  const ata = Array.from({ length: 9 }, () => Array(9).fill(0));
  for (const row of rows) {
    for (let i = 0; i < 9; i += 1) {
      for (let j = i; j < 9; j += 1) {
        ata[i][j] += row[i] * row[j];
      }
    }
  }
  for (let i = 0; i < 9; i += 1) {
    for (let j = 0; j < i; j += 1) ata[i][j] = ata[j][i];
  }
  const eig = smallestEigenvector(ata);
  if (eig.secondVal < 1e-18 * Math.max(eig.maxVal, 1)) {
    return {
      ok: false,
      error: 'Active points and lines are under-constrained or collinear; add spread across both axes.',
      homography: null,
      k1: 0,
      healthy: false,
      rms_px: null,
      max_px: null,
      point_residuals: [],
      line_residuals: [],
      shared: null,
      auto_box: null,
    };
  }

  const hv = eig.vector;
  const hNorm0 = [[hv[0], hv[1], hv[2]], [hv[3], hv[4], hv[5]], [hv[6], hv[7], hv[8]]];
  const tdInv = invert3x3(td);
  const tsInv = invert3x3(ts);
  let h0 = mat3Mul(mat3Mul(tdInv, hNorm0), ts);
  const ws0 = allSrc.map(([x, y]) => applyHomography(h0, x, y)[2]).sort((a, b) => a - b);
  if (ws0[Math.floor(ws0.length / 2)] < 0) h0 = h0.map((row) => row.map((v) => -v));
  const hScale = Math.abs(h0[2][2]) > 1e-12 ? h0[2][2] : Math.hypot(...h0.flat());
  h0 = h0.map((row) => row.map((v) => v / hScale));

  // Target-pixel line equations for nonlinear LM polish.
  const dstLineEqs = activeLines.map(([, ld]) => unitLine(ld[0], ld[1]));
  if (dstLineEqs.some((eq) => !eq)) {
    return {
      ok: false,
      error: 'A line has identical endpoints on the target image.',
      homography: null,
      k1: 0,
      healthy: false,
      rms_px: null,
      max_px: null,
      point_residuals: [],
      line_residuals: [],
      shared: null,
      auto_box: null,
    };
  }

  const hN0 = mat3Mul(mat3Mul(td, h0), tsInv);
  const flat0 = hN0.flat();
  let fixedIdx = 0;
  for (let i = 1; i < 9; i += 1) if (Math.abs(flat0[i]) > Math.abs(flat0[fixedIdx])) fixedIdx = i;
  const fixedVal = flat0[fixedIdx];
  const freeIndices = [];
  for (let i = 0; i < 9; i += 1) if (i !== fixedIdx) freeIndices.push(i);
  const fitK1 = model === 'homography_k1';
  const nParams = fitK1 ? 9 : 8;
  const diag = Math.hypot(dstSize[0], dstSize[1]);

  function unpack(params) {
    const flat = new Float64Array(9);
    for (let i = 0; i < 8; i += 1) flat[freeIndices[i]] = params[i];
    flat[fixedIdx] = fixedVal;
    const hn = [[flat[0], flat[1], flat[2]], [flat[3], flat[4], flat[5]], [flat[6], flat[7], flat[8]]];
    const h = mat3Mul(mat3Mul(tdInv, hn), ts);
    const k1 = fitK1 ? Math.max(-K1_BOUND, Math.min(K1_BOUND, params[8])) : 0;
    return [h, k1];
  }

  function evalResiduals(params) {
    const [h, k1] = unpack(params);
    const out = [];
    for (const [ps, pd] of activePts) {
      const [wx, wy, w] = mapSourceToTarget(h, k1, srcSize, ps[0], ps[1]);
      if (w <= 1e-6) {
        out.push(diag, diag);
      } else {
        out.push(wx - pd[0], wy - pd[1]);
      }
    }
    for (let i = 0; i < activeLines.length; i += 1) {
      const [ls] = activeLines[i];
      const [a, b, c] = dstLineEqs[i];
      for (const pt of ls) {
        const [wx, wy, w] = mapSourceToTarget(h, k1, srcSize, pt[0], pt[1]);
        out.push(w <= 1e-6 ? diag : a * wx + b * wy + c);
      }
    }
    return out;
  }

  const p = new Float64Array(nParams);
  for (let i = 0; i < 8; i += 1) p[i] = flat0[freeIndices[i]];
  if (fitK1) p[8] = 0;

  let res = evalResiduals(p);
  let cost = res.reduce((acc, v) => acc + v * v, 0);
  let lambda = 1e-3;
  const m = res.length;
  for (let iter = 0; iter < 40; iter += 1) {
    const jtj = Array.from({ length: nParams }, () => Array(nParams).fill(0));
    const jtr = Array(nParams).fill(0);
    const jac = Array.from({ length: nParams }, () => new Float64Array(m));
    for (let k = 0; k < nParams; k += 1) {
      const eps = k === 8 ? 1e-5 : Math.max(1e-7, Math.abs(p[k]) * 1e-6);
      const saved = p[k];
      p[k] = saved + eps;
      const rPlus = evalResiduals(p);
      p[k] = saved;
      for (let i = 0; i < m; i += 1) jac[k][i] = (rPlus[i] - res[i]) / eps;
    }
    for (let k = 0; k < nParams; k += 1) {
      let s = 0;
      for (let i = 0; i < m; i += 1) s += jac[k][i] * res[i];
      jtr[k] = -s;
      for (let l = k; l < nParams; l += 1) {
        let dot = 0;
        for (let i = 0; i < m; i += 1) dot += jac[k][i] * jac[l][i];
        jtj[k][l] = dot;
        jtj[l][k] = dot;
      }
    }
    let accepted = false;
    for (let tries = 0; tries < 8; tries += 1) {
      const damped = jtj.map((row, k) => row.map((v, l) => (k === l ? v + lambda * Math.max(1, v) : v)));
      const step = solveLinear(damped, jtr);
      if (!step) {
        lambda *= 10;
        continue;
      }
      const next = p.slice();
      for (let k = 0; k < nParams; k += 1) next[k] += step[k];
      if (fitK1) next[8] = Math.max(-K1_BOUND, Math.min(K1_BOUND, next[8]));
      const nextRes = evalResiduals(next);
      const nextCost = nextRes.reduce((acc, v) => acc + v * v, 0);
      if (nextCost < cost) {
        const gain = cost - nextCost;
        for (let k = 0; k < nParams; k += 1) p[k] = next[k];
        res = nextRes;
        cost = nextCost;
        lambda = Math.max(1e-9, lambda * 0.3);
        accepted = true;
        if (gain < 1e-12 * Math.max(1, cost)) iter = 40;
        break;
      }
      lambda *= 5;
    }
    if (!accepted) break;
  }

  let [hFinal, k1Final] = unpack(p);
  const wsF = allSrc.map(([x, y]) => mapSourceToTarget(hFinal, k1Final, srcSize, x, y)[2]).sort((a, b) => a - b);
  if (wsF[Math.floor(wsF.length / 2)] < 0) hFinal = hFinal.map((row) => row.map((v) => -v));
  if (Math.abs(hFinal[2][2]) > 1e-12) hFinal = hFinal.map((row) => row.map((v) => v / hFinal[2][2]));

  const pointResiduals = [];
  const activeSq = [];
  const activeErrs = [];
  for (const pt of points) {
    const [ps, pd] = ptPair(pt);
    const [wx, wy, w] = mapSourceToTarget(hFinal, k1Final, srcSize, ps[0], ps[1]);
    const dx = wx - pd[0];
    const dy = wy - pd[1];
    const err = w > 1e-6 ? Math.hypot(dx, dy) : diag;
    pointResiduals.push({
      id: pt.id,
      pred_x: Math.round(wx * 100) / 100,
      pred_y: Math.round(wy * 100) / 100,
      dx: Math.round(dx * 100) / 100,
      dy: Math.round(dy * 100) / 100,
      error_px: Math.round(err * 100) / 100,
      enabled: pt.enabled !== false,
    });
    if (pt.enabled !== false) {
      activeSq.push(dx * dx, dy * dy);
      activeErrs.push(err);
    }
  }

  const lineResiduals = [];
  for (const ln of lines) {
    const [ls, ld] = linePair(ln);
    const eq = unitLine(ld[0], ld[1]);
    const p1 = mapSourceToTarget(hFinal, k1Final, srcSize, ls[0][0], ls[0][1]);
    const p2 = mapSourceToTarget(hFinal, k1Final, srcSize, ls[1][0], ls[1][1]);
    let d1 = diag;
    let d2 = diag;
    let rmsL = diag;
    let maxL = diag;
    if (eq && p1[2] > 1e-6 && p2[2] > 1e-6) {
      d1 = eq[0] * p1[0] + eq[1] * p1[1] + eq[2];
      d2 = eq[0] * p2[0] + eq[1] * p2[1] + eq[2];
      rmsL = Math.sqrt(0.5 * (d1 * d1 + d2 * d2));
      maxL = Math.max(Math.abs(d1), Math.abs(d2));
    }
    lineResiduals.push({
      id: ln.id,
      d1_px: Math.round(d1 * 100) / 100,
      d2_px: Math.round(d2 * 100) / 100,
      rms_px: Math.round(rmsL * 100) / 100,
      error_px: Math.round(maxL * 100) / 100,
      enabled: ln.enabled !== false,
    });
    if (ln.enabled !== false) {
      activeSq.push(d1 * d1, d2 * d2);
      activeErrs.push(maxL);
    }
  }

  const rmsPx = Math.sqrt(activeSq.reduce((a, b) => a + b, 0) / Math.max(activeSq.length, 1));
  const maxPx = activeErrs.length ? Math.max(...activeErrs) : 0;
  const valid = homographyValid(hFinal, dstSize, srcSize);
  const { shared, box } = valid ? overlapAndBox(hFinal, k1Final, srcSize, dstSize) : { shared: 0, box: null };

  return {
    ok: true,
    error: valid ? '' : 'Solved homography folds or crosses the horizon inside the overlap; inspect points.',
    homography: hFinal,
    k1: k1Final,
    healthy: valid,
    rms_px: Math.round(rmsPx * 1000) / 1000,
    max_px: Math.round(maxPx * 1000) / 1000,
    point_residuals: pointResiduals,
    line_residuals: lineResiduals,
    shared: Math.round(shared * 10000) / 10000,
    auto_box: box,
  };
}

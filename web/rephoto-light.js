// Client-side lighting modes for Rephoto pair comparison.
// Pure pixel math runs in both the browser and Node tests; canvas wrappers sample and render images without altering
// any stored files.
//
// Standards:
// - IEC 61966-2-1 sRGB transfer function
// - CIE 1931 XYZ (D65 illuminant) and CIE 1976 L*a*b* perceptual colour space
// - ITU-R BT.601 luma coefficients (0.299, 0.587, 0.114)
// - Zuiderveld (1994) Contrast Limited Adaptive Histogram Equalization (CLAHE)

export const LIGHT_MODES = ['original', 'even', 'standard'];
export const LIGHT_LABELS = { original: 'Original', even: 'Even', standard: 'Standard' };
export const MAX_LIGHT_SIDE = 2400; // cap rendered comparison copies along the long side
const SAMPLE_SIDE = 256; // long side for measuring Lab statistics
const LUT_SIZE = 33; // 33^3 = 35,937 lattice points for trilinear 3D colour lookup
const CLAHE_DEFAULTS = { tiles: 8, clip: 2.0, blend: 0.42 };

// CIE D65 reference white point (2 deg observer).
const XN = 0.95047;
const YN = 1.00000;
const ZN = 1.08883;
const LAB_DELTA = 6 / 29;
const LAB_DELTA3 = LAB_DELTA ** 3;
const LAB_KAPPA = 1 / (3 * LAB_DELTA * LAB_DELTA);
const LAB_OFFSET = 4 / 29;

const clamp = (value, low, high) => Math.min(high, Math.max(low, value));

// IEC 61966-2-1 sRGB channel [0..255] <-> linear light [0..1].
const SRGB_TO_LIN = new Float32Array(256);
for (let i = 0; i < 256; i += 1) {
  const c = i / 255;
  SRGB_TO_LIN[i] = c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4;
}

const linToSrgbByte = (linear) => {
  const c = clamp(linear, 0, 1);
  const s = c <= 0.0031308 ? 12.92 * c : 1.055 * (c ** (1 / 2.4)) - 0.055;
  return clamp(Math.round(s * 255), 0, 255);
};

const labF = (t) => (t > LAB_DELTA3 ? Math.cbrt(t) : LAB_KAPPA * t + LAB_OFFSET);
const labFInv = (t) => (t > LAB_DELTA ? t * t * t : 3 * LAB_DELTA * LAB_DELTA * (t - LAB_OFFSET));

// IEC 61966-2-1 sRGB [0..255] -> CIE 1976 L*a*b* (D65).
export function srgbToLab(r, g, b) {
  const rl = SRGB_TO_LIN[clamp(Math.round(r), 0, 255)];
  const gl = SRGB_TO_LIN[clamp(Math.round(g), 0, 255)];
  const bl = SRGB_TO_LIN[clamp(Math.round(b), 0, 255)];
  const x = (0.4124564 * rl + 0.3575761 * gl + 0.1804375 * bl) / XN;
  const y = (0.2126729 * rl + 0.7151522 * gl + 0.0721750 * bl) / YN;
  const z = (0.0193339 * rl + 0.1191920 * gl + 0.9503041 * bl) / ZN;
  const fx = labF(x);
  const fy = labF(y);
  const fz = labF(z);
  return [116 * fy - 16, 500 * (fx - fy), 200 * (fy - fz)];
}

// CIE 1976 L*a*b* (D65) -> IEC 61966-2-1 sRGB [0..255].
export function labToSrgb(L, a, b) {
  const fy = (L + 16) / 116;
  const fx = fy + a / 500;
  const fz = fy - b / 200;
  const x = XN * labFInv(fx);
  const y = YN * labFInv(fy);
  const z = ZN * labFInv(fz);
  const rl = 3.2404542 * x - 1.5371385 * y - 0.4985314 * z;
  const gl = -0.9692660 * x + 1.8760108 * y + 0.0415560 * z;
  const bl = 0.0556434 * x - 0.2040259 * y + 1.0572252 * z;
  return [linToSrgbByte(rl), linToSrgbByte(gl), linToSrgbByte(bl)];
}

// Mean and standard deviation of CIE L*a*b* over non-clipped pixels (10 <= L* <= 95, falling back to all opaque pixels
// if too few midtones exist) so specular highlights and crushed black edges do not skew colour or exposure.
export function labStats(rgba) {
  const accumulate = (midtonesOnly) => {
    let n = 0;
    let sL = 0;
    let sA = 0;
    let sB = 0;
    let qL = 0;
    let qA = 0;
    let qB = 0;
    for (let i = 0; i < rgba.length; i += 4) {
      if (rgba[i + 3] < 128) continue;
      const [L, a, b] = srgbToLab(rgba[i], rgba[i + 1], rgba[i + 2]);
      if (midtonesOnly && (L < 10 || L > 95)) continue;
      n += 1;
      sL += L;
      sA += a;
      sB += b;
      qL += L * L;
      qA += a * a;
      qB += b * b;
    }
    if (!n) return null;
    const meanL = sL / n;
    const meanA = sA / n;
    const meanB = sB / n;
    return {
      count: n,
      meanL,
      stdL: Math.sqrt(Math.max(0, qL / n - meanL * meanL)),
      meanA,
      stdA: Math.sqrt(Math.max(0, qA / n - meanA * meanA)),
      meanB,
      stdB: Math.sqrt(Math.max(0, qB / n - meanB * meanB)),
    };
  };
  const totalPixels = rgba.length / 4;
  const mid = accumulate(true);
  if (mid && mid.count >= Math.max(16, totalPixels * 0.05)) return mid;
  return accumulate(false) || {
    count: 0, meanL: 50, stdL: 20, meanA: 0, stdA: 0, meanB: 0, stdB: 0,
  };
}

const isPureGrayscale = (stats) => Math.hypot(stats.stdA, stats.stdB) < 2.5
  && Math.hypot(stats.meanA, stats.meanB) < 2.5;

// Even: match every picture in a compared set to their shared midpoint in CIE L*a*b*. Pure grayscale historic photos
// match luminance without receiving a false tint, and do not drag a colour retake's saturation down.
export function evenTransforms(statsList) {
  if (!statsList.length) return [];
  const meanOf = (list, pick) => list.reduce((sum, each) => sum + pick(each), 0) / list.length;
  const targetL = meanOf(statsList, (s) => s.meanL);
  const targetStdL = meanOf(statsList, (s) => s.stdL);
  const chromatic = statsList.filter((s) => !isPureGrayscale(s));
  const colourBase = chromatic.length ? chromatic : statsList;
  const targetA = meanOf(colourBase, (s) => s.meanA);
  const targetB = meanOf(colourBase, (s) => s.meanB);
  const targetStdA = meanOf(colourBase, (s) => s.stdA);
  const targetStdB = meanOf(colourBase, (s) => s.stdB);

  return statsList.map((stats) => {
    const scaleL = stats.stdL >= 2 ? clamp(targetStdL / stats.stdL, 0.60, 1.65) : 1;
    const shiftL = clamp(targetL - stats.meanL, -24, 24);
    if (isPureGrayscale(stats)) {
      return {
        meanL: stats.meanL, meanA: stats.meanA, meanB: stats.meanB,
        scaleL, shiftL, scaleA: 1, shiftA: 0, scaleB: 1, shiftB: 0,
      };
    }
    const rawScaleA = stats.stdA >= 3 ? clamp(targetStdA / stats.stdA, 0.65, 1.50) : 1;
    const rawScaleB = stats.stdB >= 3 ? clamp(targetStdB / stats.stdB, 0.65, 1.50) : 1;
    return {
      meanL: stats.meanL,
      meanA: stats.meanA,
      meanB: stats.meanB,
      scaleL,
      shiftL,
      scaleA: 1 + 0.80 * (rawScaleA - 1),
      shiftA: clamp(targetA - stats.meanA, -20, 20),
      scaleB: 1 + 0.80 * (rawScaleB - 1),
      shiftB: clamp(targetB - stats.meanB, -24, 24),
    };
  });
}

// Standard: bring one photo on its own to neutral D65 daylight white balance and canonical midtone brightness/contrast,
// regardless of its partner photo; pair with gentle Zuiderveld CLAHE to even out cast shadows and bright highlights.
export function standardTransform(stats) {
  const targetL = 52;
  const targetStdL = 22;
  const shiftL = clamp(0.75 * (targetL - stats.meanL), -20, 20);
  const rawScaleL = stats.stdL >= 2 ? clamp(targetStdL / stats.stdL, 0.75, 1.35) : 1;
  const scaleL = 1 + 0.65 * (rawScaleL - 1);
  const neutral = Math.hypot(stats.meanA, stats.meanB) < 1.5;
  return {
    meanL: stats.meanL,
    meanA: stats.meanA,
    meanB: stats.meanB,
    scaleL,
    shiftL,
    scaleA: 1,
    shiftA: neutral ? 0 : clamp(-0.75 * stats.meanA, -14, 14),
    scaleB: 1,
    shiftB: neutral ? 0 : clamp(-0.75 * stats.meanB, -18, 18),
  };
}

// Build a 33 x 33 x 33 sRGB -> sRGB lookup table for one Lab affine transform.
export function buildLabLut(params) {
  const n = LUT_SIZE;
  const lut = new Uint8Array(n * n * n * 3);
  const step = 255 / (n - 1);
  let at = 0;
  for (let ri = 0; ri < n; ri += 1) {
    const r = ri * step;
    for (let gi = 0; gi < n; gi += 1) {
      const g = gi * step;
      for (let bi = 0; bi < n; bi += 1) {
        const b = bi * step;
        const [L, a, c] = srgbToLab(r, g, b);
        const outL = clamp((L - params.meanL) * params.scaleL + params.meanL + params.shiftL, 0, 100);
        const outA = clamp((a - params.meanA) * params.scaleA + params.meanA + params.shiftA, -128, 127);
        const outB = clamp((c - params.meanB) * params.scaleB + params.meanB + params.shiftB, -128, 127);
        const [or, og, ob] = labToSrgb(outL, outA, outB);
        lut[at] = or;
        lut[at + 1] = og;
        lut[at + 2] = ob;
        at += 3;
      }
    }
  }
  return lut;
}

// Apply a 33 x 33 x 33 3D LUT with trilinear interpolation to RGBA pixels in place (or into a new Uint8ClampedArray).
export function applyLabLut(rgba, lut) {
  const out = new Uint8ClampedArray(rgba.length);
  const n = LUT_SIZE;
  const last = n - 1;
  const scale = last / 255;
  const strideG = n * 3;
  const strideR = n * n * 3;
  for (let i = 0; i < rgba.length; i += 4) {
    const rf = rgba[i] * scale;
    const gf = rgba[i + 1] * scale;
    const bf = rgba[i + 2] * scale;
    const r0 = rf < last ? Math.floor(rf) : last;
    const g0 = gf < last ? Math.floor(gf) : last;
    const b0 = bf < last ? Math.floor(bf) : last;
    const r1 = r0 < last ? r0 + 1 : last;
    const g1 = g0 < last ? g0 + 1 : last;
    const b1 = b0 < last ? b0 + 1 : last;
    const dr = rf - r0;
    const dg = gf - g0;
    const db = bf - b0;
    const o000 = r0 * strideR + g0 * strideG + b0 * 3;
    const o001 = r0 * strideR + g0 * strideG + b1 * 3;
    const o010 = r0 * strideR + g1 * strideG + b0 * 3;
    const o011 = r0 * strideR + g1 * strideG + b1 * 3;
    const o100 = r1 * strideR + g0 * strideG + b0 * 3;
    const o101 = r1 * strideR + g0 * strideG + b1 * 3;
    const o110 = r1 * strideR + g1 * strideG + b0 * 3;
    const o111 = r1 * strideR + g1 * strideG + b1 * 3;
    for (let ch = 0; ch < 3; ch += 1) {
      const c00 = lut[o000 + ch] + (lut[o001 + ch] - lut[o000 + ch]) * db;
      const c01 = lut[o010 + ch] + (lut[o011 + ch] - lut[o010 + ch]) * db;
      const c10 = lut[o100 + ch] + (lut[o101 + ch] - lut[o100 + ch]) * db;
      const c11 = lut[o110 + ch] + (lut[o111 + ch] - lut[o110 + ch]) * db;
      const c0 = c00 + (c01 - c00) * dg;
      const c1 = c10 + (c11 - c10) * dg;
      out[i + ch] = Math.round(c0 + (c1 - c0) * dr);
    }
    out[i + 3] = rgba[i + 3];
  }
  return out;
}

// Gentle Zuiderveld (1994) CLAHE on ITU-R BT.601 luma, blended with the input luma and applied with damped chroma
// scaling so lifted shadows keep natural colour without exploding noise and bright highlights roll off cleanly.
export function applyClaheLuma(rgba, width, height, options = {}) {
  const { tiles, clip, blend } = { ...CLAHE_DEFAULTS, ...options };
  if (blend <= 0 || width < 4 || height < 4) return rgba;
  const cols = Math.max(1, Math.min(tiles, Math.floor(width / 16)));
  const rows = Math.max(1, Math.min(tiles, Math.floor(height / 16)));
  const luma = new Uint8Array(width * height);
  for (let i = 0, p = 0; i < luma.length; i += 1, p += 4) {
    luma[i] = Math.round(0.299 * rgba[p] + 0.587 * rgba[p + 1] + 0.114 * rgba[p + 2]);
  }
  // Build one clipped CDF [0..255] per tile.
  const cdfs = new Array(rows * cols);
  const hist = new Int32Array(256);
  for (let ty = 0; ty < rows; ty += 1) {
    const y0 = Math.floor((ty * height) / rows);
    const y1 = Math.floor(((ty + 1) * height) / rows);
    for (let tx = 0; tx < cols; tx += 1) {
      const x0 = Math.floor((tx * width) / cols);
      const x1 = Math.floor(((tx + 1) * width) / cols);
      hist.fill(0);
      let count = 0;
      for (let y = y0; y < y1; y += 1) {
        const rowOffset = y * width;
        for (let x = x0; x < x1; x += 1) {
          hist[luma[rowOffset + x]] += 1;
          count += 1;
        }
      }
      const limit = Math.max(1, Math.round((clip * count) / 256));
      let excess = 0;
      for (let b = 0; b < 256; b += 1) {
        if (hist[b] > limit) {
          excess += hist[b] - limit;
          hist[b] = limit;
        }
      }
      const share = Math.floor(excess / 256);
      const upper = limit - share;
      let leftover = excess - share * 256;
      for (let b = 0; b < 256; b += 1) {
        if (hist[b] > upper) {
          leftover += hist[b] - upper;
          hist[b] = limit;
        } else {
          hist[b] += share;
        }
      }
      // Spread any remaining excess evenly across bins still under the clip limit.
      let bin = 0;
      let guard = 0;
      while (leftover > 0 && guard < 256 * 4) {
        const step = Math.max(1, Math.floor(256 / Math.max(1, leftover)));
        for (let b = bin; b < 256 && leftover > 0; b += step) {
          if (hist[b] < limit) {
            hist[b] += 1;
            leftover -= 1;
          }
        }
        bin = (bin + 1) % 256;
        guard += 1;
      }
      const cdf = new Float32Array(256);
      let sum = 0;
      const norm = 255 / Math.max(1, count);
      for (let b = 0; b < 256; b += 1) {
        sum += hist[b];
        cdf[b] = sum * norm;
      }
      cdfs[ty * cols + tx] = cdf;
    }
  }
  const tileW = width / cols;
  const tileH = height / rows;
  for (let y = 0; y < height; y += 1) {
    const fy = (y + 0.5) / tileH - 0.5;
    const ty0 = clamp(Math.floor(fy), 0, rows - 1);
    const ty1 = Math.min(rows - 1, ty0 + 1);
    const wy = clamp(fy - ty0, 0, 1);
    const rowA = ty0 * cols;
    const rowB = ty1 * cols;
    for (let x = 0; x < width; x += 1) {
      const fx = (x + 0.5) / tileW - 0.5;
      const tx0 = clamp(Math.floor(fx), 0, cols - 1);
      const tx1 = Math.min(cols - 1, tx0 + 1);
      const wx = clamp(fx - tx0, 0, 1);
      const idx = y * width + x;
      const v = luma[idx];
      const top = cdfs[rowA + tx0][v] + (cdfs[rowA + tx1][v] - cdfs[rowA + tx0][v]) * wx;
      const bot = cdfs[rowB + tx0][v] + (cdfs[rowB + tx1][v] - cdfs[rowB + tx0][v]) * wx;
      const yEq = top + (bot - top) * wy;
      const p = idx * 4;
      const r0 = rgba[p];
      const g0 = rgba[p + 1];
      const b0 = rgba[p + 2];
      const yOld = 0.299 * r0 + 0.587 * g0 + 0.114 * b0;
      const yOut = yOld + (yEq - yOld) * blend;
      const chromaScale = clamp((yOut + 24) / (yOld + 24), 0.65, 1.60);
      rgba[p] = clamp(Math.round(yOut + (r0 - yOld) * chromaScale), 0, 255);
      rgba[p + 1] = clamp(Math.round(yOut + (g0 - yOld) * chromaScale), 0, 255);
      rgba[p + 2] = clamp(Math.round(yOut + (b0 - yOld) * chromaScale), 0, 255);
    }
  }
  return rgba;
}

// Pure RGBA pipeline used by both the browser renderer and Node tests.
export function adjustPixels(rgba, width, height, params, claheOptions = null) {
  const out = applyLabLut(rgba, buildLabLut(params));
  if (claheOptions) applyClaheLuma(out, width, height, claheOptions);
  return out;
}

// Measure Lab statistics of a loaded browser HTMLImageElement on a fast downsampled canvas.
export function sampleImageStats(img) {
  const long = Math.max(img.naturalWidth, img.naturalHeight);
  const scale = Math.min(1, SAMPLE_SIDE / long);
  const width = Math.max(1, Math.round(img.naturalWidth * scale));
  const height = Math.max(1, Math.round(img.naturalHeight * scale));
  const canvas = document.createElement('canvas');
  canvas.width = width;
  canvas.height = height;
  const context = canvas.getContext('2d', { willReadFrequently: true });
  context.imageSmoothingQuality = 'high';
  context.drawImage(img, 0, 0, width, height);
  return labStats(context.getImageData(0, 0, width, height).data);
}

// Render one loaded HTMLImageElement with params (and optional CLAHE) to a JPEG Blob URL.
export function renderAdjustedBlobUrl(img, params, claheOptions = null) {
  const long = Math.max(img.naturalWidth, img.naturalHeight);
  const scale = Math.min(1, MAX_LIGHT_SIDE / long);
  const width = Math.max(1, Math.round(img.naturalWidth * scale));
  const height = Math.max(1, Math.round(img.naturalHeight * scale));
  const canvas = document.createElement('canvas');
  canvas.width = width;
  canvas.height = height;
  const context = canvas.getContext('2d', { willReadFrequently: true });
  context.imageSmoothingQuality = 'high';
  context.drawImage(img, 0, 0, width, height);
  const frame = context.getImageData(0, 0, width, height);
  const adjusted = adjustPixels(frame.data, width, height, params, claheOptions);
  frame.data.set(adjusted);
  context.putImageData(frame, 0, 0);
  return new Promise((resolve, reject) => {
    canvas.toBlob((blob) => {
      if (!blob) reject(new Error('could not encode adjusted photo'));
      else resolve(URL.createObjectURL(blob));
    }, 'image/jpeg', 0.93);
  });
}

// Render a set of loaded images in 'even' or 'standard' mode. Returns an array of JPEG Blob URLs aligned with images.
export async function renderLightSet(images, mode) {
  const stats = images.map(sampleImageStats);
  if (mode === 'even') {
    const transforms = evenTransforms(stats);
    return Promise.all(images.map((img, n) => renderAdjustedBlobUrl(img, transforms[n], null)));
  }
  if (mode === 'standard') {
    return Promise.all(images.map((img, n) => renderAdjustedBlobUrl(img, standardTransform(stats[n]), CLAHE_DEFAULTS)));
  }
  throw new Error(`unknown light mode: ${mode}`);
}

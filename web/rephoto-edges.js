// Shared Canny edge overlay for Rephoto pair pages and custom matching: old/warped photo edges in magenta and
// retake/target edges in green, added with lighter compositing so aligned lines turn white.

export const EDGE_SIDE = 640; // long side at which both pictures are read, as the phone does
export const EDGE_COLOURS = { old: [255, 0, 255], retake: [0, 255, 0] };
export const WHOLE_PART = { x: 0, y: 0, size: 1 };

// A picture's brightness at width x height, 0 to 255, weighted by ITU-R BT.601 luma.
function brightness(img, width, height, part) {
  const canvas = document.createElement('canvas');
  canvas.width = width;
  canvas.height = height;
  const context = canvas.getContext('2d', { willReadFrequently: true });
  context.imageSmoothingQuality = 'high';
  const nw = img.naturalWidth || img.width;
  const nh = img.naturalHeight || img.height;
  context.drawImage(img, part.x * nw, part.y * nh, part.size * nw, part.size * nh, 0, 0, width, height);
  const { data } = context.getImageData(0, 0, width, height);
  const out = new Uint8ClampedArray(width * height);
  for (let i = 0; i < out.length; i += 1) {
    out[i] = 0.299 * data[i * 4] + 0.587 * data[i * 4 + 1] + 0.114 * data[i * 4 + 2];
  }
  return out;
}

const mirrored = (n, size) => (n < 0 ? Math.min(-n, size - 1) : n >= size ? Math.max(2 * size - 2 - n, 0) : n);

// OpenCV's GaussianBlur with a 3 x 3 kernel: 1 2 1 across, then down, over 16.
function smooth(gray, width, height) {
  const across = new Float32Array(width * height);
  for (let y = 0; y < height; y += 1) {
    const row = y * width;
    for (let x = 0; x < width; x += 1) {
      across[row + x] = gray[row + mirrored(x - 1, width)] + 2 * gray[row + x] + gray[row + mirrored(x + 1, width)];
    }
  }
  const out = new Uint8ClampedArray(width * height);
  for (let y = 0; y < height; y += 1) {
    const up = mirrored(y - 1, height) * width;
    const row = y * width;
    const down = mirrored(y + 1, height) * width;
    for (let x = 0; x < width; x += 1) out[row + x] = (across[up + x] + 2 * across[row + x] + across[down + x]) / 16;
  }
  return out;
}

function median(gray) {
  const histogram = new Uint32Array(256);
  for (const level of gray) histogram[level] += 1;
  let seen = 0;
  for (let level = 0; level < 256; level += 1) {
    seen += histogram[level];
    if (seen * 2 >= gray.length) return level;
  }
  return 128;
}

function stretched(gray, width, height, toWidth, toHeight) {
  const place = (n, scale, size) => {
    const at = Math.min(size - 1, Math.max(0, (n + 0.5) * scale - 0.5));
    const before = Math.floor(at);
    return [before, Math.min(size - 1, before + 1), at - before];
  };
  const columns = Array.from({ length: toWidth }, (_, x) => place(x, width / toWidth, width));
  const out = new Uint8ClampedArray(toWidth * toHeight);
  for (let y = 0; y < toHeight; y += 1) {
    const [y0, y1, fy] = place(y, height / toHeight, height);
    const above = y0 * width;
    const below = y1 * width;
    for (let x = 0; x < toWidth; x += 1) {
      const [x0, x1, fx] = columns[x];
      const top = gray[above + x0] + (gray[above + x1] - gray[above + x0]) * fx;
      const bottom = gray[below + x0] + (gray[below + x1] - gray[below + x0]) * fx;
      out[y * toWidth + x] = top + (bottom - top) * fy;
    }
  }
  return out;
}

function canny(gray, width, height, low, high) {
  const size = width * height;
  const gx = new Float32Array(size);
  const gy = new Float32Array(size);
  const strength = new Float32Array(size);
  for (let y = 0; y < height; y += 1) {
    const up = Math.max(0, y - 1) * width;
    const row = y * width;
    const down = Math.min(height - 1, y + 1) * width;
    for (let x = 0; x < width; x += 1) {
      const left = Math.max(0, x - 1);
      const right = Math.min(width - 1, x + 1);
      const dx = gray[up + right] - gray[up + left] + 2 * (gray[row + right] - gray[row + left])
        + gray[down + right] - gray[down + left];
      const dy = gray[down + left] - gray[up + left] + 2 * (gray[down + x] - gray[up + x])
        + gray[down + right] - gray[up + right];
      gx[row + x] = dx;
      gy[row + x] = dy;
      strength[row + x] = Math.abs(dx) + Math.abs(dy);
    }
  }
  const TAN_22 = Math.SQRT2 - 1;
  const marks = new Uint8Array(size);
  const grow = [];
  for (let y = 1; y < height - 1; y += 1) {
    for (let x = 1; x < width - 1; x += 1) {
      const i = y * width + x;
      const m = strength[i];
      if (m <= low) continue;
      const across = Math.abs(gx[i]);
      const down = Math.abs(gy[i]);
      let peak;
      if (down < across * TAN_22) peak = m > strength[i - 1] && m >= strength[i + 1];
      else if (down > across * (TAN_22 + 2)) peak = m > strength[i - width] && m >= strength[i + width];
      else {
        const s = (gx[i] < 0) !== (gy[i] < 0) ? -1 : 1;
        peak = m > strength[i - width - s] && m > strength[i + width + s];
      }
      if (!peak) continue;
      marks[i] = m > high ? 2 : 1;
      if (m > high) grow.push(i);
    }
  }
  const around = [-width - 1, -width, -width + 1, -1, 1, width - 1, width, width + 1];
  while (grow.length) {
    const i = grow.pop();
    for (const step of around) {
      if (marks[i + step] === 1) {
        marks[i + step] = 2;
        grow.push(i + step);
      }
    }
  }
  return marks;
}

export function edgeLines(img, width, height, [red, green, blue], part = WHOLE_PART) {
  const nw = img.naturalWidth || img.width;
  const nh = img.naturalHeight || img.height;
  const across = nw * part.size;
  const down = nh * part.size;
  const long = Math.max(across, down);
  const side = Math.min(EDGE_SIDE, long);
  const readWidth = Math.max(1, Math.round((side * across) / long));
  const readHeight = Math.max(1, Math.round((side * down) / long));
  const gray = smooth(brightness(img, readWidth, readHeight, part), readWidth, readHeight);
  const middle = median(gray);
  const stretch = width / readWidth;
  const marks = canny(stretched(gray, readWidth, readHeight, width, height), width, height,
    Math.max(20, 0.66 * middle) / stretch, Math.max(40, 1.33 * middle) / stretch);
  const canvas = document.createElement('canvas');
  canvas.width = width;
  canvas.height = height;
  const context = canvas.getContext('2d');
  const lines = context.createImageData(width, height);
  for (let i = 0; i < marks.length; i += 1) {
    if (marks[i] !== 2) continue;
    lines.data.set([red, green, blue, 255], i * 4);
  }
  context.putImageData(lines, 0, 0);
  return canvas;
}

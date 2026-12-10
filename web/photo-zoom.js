// Zooming into a photo: up to 10x; + and - step by half again, a wheel notch (100 px) by a quarter, and a
// double-click goes to 3x; Shift with an arrow moves a tenth of what shows. A view is how many times the photo is
// enlarged and the spot of it in the middle of what shows, 0 to 1 across and down; it never shows past the photo's edge.
// rephoto-pair.js uses these pieces among gestures of its own; zoomer() puts them together for single-photo pages.
import { isTyping } from './rephoto-dom.js';

export const MAX_ZOOM = 10;
export const ZOOM_STEP = 1.5;
export const WHEEL_RATE = Math.log(1.25) / 100;
export const DOUBLE_CLICK_ZOOM = 3;
export const PAN_STEP = 0.1;
export const DRAG_SLOP = 4; // a press that travels less is a click

// The view at next about the spot x, y, kept inside the photo.
export function settle(view, next, x, y) {
  const clamped = Math.min(MAX_ZOOM, Math.max(1, next));
  view.scale = clamped < 1.01 ? 1 : clamped;
  const half = 0.5 / view.scale;
  view.x = Math.min(1 - half, Math.max(half, x));
  view.y = Math.min(1 - half, Math.max(half, y));
}

// Where a point on the screen is on a photo drawn at photo (its left, top, width and height there), 0 to 1 across and
// down; the middle for a photo not drawn yet.
export function spotOn(photo, clientX, clientY) {
  if (!photo || !photo.width || !photo.height) return [0.5, 0.5];
  return [Math.min(1, Math.max(0, (clientX - photo.left) / photo.width)),
    Math.min(1, Math.max(0, (clientY - photo.top) / photo.height))];
}

// Zoomed to next with the spot across, down of the photo staying where it shows: [scale, x, y] for settle().
export function about(view, next, across, down) {
  const before = view.scale;
  const after = Math.min(MAX_ZOOM, Math.max(1, next));
  return [after, view.x + (across - 0.5) / before - (across - 0.5) / after,
    view.y + (down - 0.5) / before - (down - 0.5) / after];
}

// Shift with an arrow ('arrowleft' and so on): [x, y].
export function stepped(view, key) {
  const reach = PAN_STEP / view.scale;
  return [view.x + (key === 'arrowright' ? reach : key === 'arrowleft' ? -reach : 0),
    view.y + (key === 'arrowdown' ? reach : key === 'arrowup' ? -reach : 0)];
}

// A drag (its view and the photo as drawn when it began) moved dx, dy pixels at scale: [x, y].
export const panned = (drag, dx, dy, scale) => [drag.view.x - dx / (drag.photo.width * scale),
  drag.view.y - dy / (drag.photo.height * scale)];

// Two fingers that began at drag.start (their distance apart and middle), with the view and the photo as drawn then,
// now at now: [scale, x, y], the spot between them staying under them.
export function pinched(drag, now) {
  const { photo, start } = drag;
  const before = drag.view.scale;
  const after = Math.min(MAX_ZOOM, Math.max(1, (before * now.distance) / start.distance));
  return [after,
    drag.view.x + ((start.x - photo.left) / photo.width - 0.5) / before
      - ((now.x - photo.left) / photo.width - 0.5) / after,
    drag.view.y + ((start.y - photo.top) / photo.height - 0.5) / before
      - ((now.y - photo.top) / photo.height - 0.5) / after];
}

// The zoom a wheel turn asks for; null for none, and for a turn back at the whole photo, which scrolls the page on.
export function wheeled(view, e) {
  if (!e.deltaY) return null;
  const pixels = e.deltaY * (e.deltaMode === 1 ? 33 : e.deltaMode === 2 ? 800 : 1);
  if (!e.ctrlKey && view.scale === 1 && pixels > 0) return null;
  const turn = Math.max(-300, Math.min(300, pixels));
  return view.scale * Math.exp(-turn * WHEEL_RATE);
}

// Where object-fit: contain draws img's whole picture in its pane, in pixels from the pane's top left; null until it
// has loaded and while the pane has no size.
export function fitted(pane, img) {
  const across = pane.clientWidth;
  const down = pane.clientHeight;
  if (!img.naturalWidth || !across || !down) return null;
  const fit = Math.min(across / img.naturalWidth, down / img.naturalHeight);
  const width = img.naturalWidth * fit;
  const height = img.naturalHeight * fit;
  return { left: (across - width) / 2, top: (down - height) / 2, width, height };
}

// picture (transform-origin 0 0) enlarged about the view's spot, the whole of it drawn at drawn, in pixels from the
// picture's own top left; its pane clipped to where the whole picture lies, at clip, in pixels from the pane's top
// left, so a zoomed picture keeps the whole one's place.
export function placeZoomed(pane, picture, view, drawn, clip = drawn) {
  const zoomed = view.scale > 1;
  picture.style.transform = zoomed
    ? `translate(${drawn.left + drawn.width / 2 - view.scale * (drawn.left + view.x * drawn.width)}px, `
      + `${drawn.top + drawn.height / 2 - view.scale * (drawn.top + view.y * drawn.height)}px) scale(${view.scale})`
    : '';
  pane.style.clipPath = zoomed ? `inset(${clip.top}px ${pane.clientWidth - clip.left - clip.width}px `
    + `${pane.clientHeight - clip.top - clip.height}px ${clip.left}px)` : '';
}

// One picture to zoom, the pane's first child, in its own box, which may be swapped for another (a crop for the
// original); controls holds the buttons (data-zoom in, out and whole), the level (data-zoom-level) and Full screen
// (data-zoom-full), which shows full. A drag moves around what shows, two fingers pinch, a double-click zooms in or
// back to the whole picture, the wheel zooms at the pointer; + and = zoom in, − and _ out, 0 and Esc show the whole
// picture (Esc at the whole picture is the browser's, which leaves full screen), Shift with an arrow moves, F is full
// screen. Another picture, or another crop of it (data-photo-crop), and the photo editor closing start it whole.
export function zoomer(pane, controls, full) {
  const view = { scale: 1, x: 0.5, y: 0.5 };
  const pointers = new Map();
  let drag = null;
  let moved = false; // the press now ending travelled, so its click does nothing
  const picture = () => pane.firstElementChild;
  const level = controls.querySelector('[data-zoom-level]');

  // Where the whole picture lies in its pane, untransformed, and on the screen.
  function box() {
    const shown = picture();
    return { left: shown.offsetLeft, top: shown.offsetTop, width: shown.offsetWidth, height: shown.offsetHeight };
  }
  function onScreen() {
    const at = pane.getBoundingClientRect();
    const own = box();
    return { left: at.left + pane.clientLeft + own.left, top: at.top + pane.clientTop + own.top,
      width: own.width, height: own.height };
  }

  function apply() {
    const own = box();
    if (!own.width || !own.height) return;
    placeZoomed(pane, picture(), view, { left: 0, top: 0, width: own.width, height: own.height }, own);
    pane.classList.toggle('is-zoomed', view.scale > 1);
    level.textContent = `${view.scale.toFixed(1)}×`;
    for (const button of controls.querySelectorAll('[data-zoom]')) {
      button.disabled = button.dataset.zoom === 'in' ? view.scale >= MAX_ZOOM : view.scale === 1;
    }
  }

  const panFrom = (x, y) => ({ kind: 'pan', x, y, view: { ...view }, photo: onScreen() });

  function set(next, x, y) {
    const before = view.scale;
    settle(view, next, x, y);
    apply();
    // A drag held through a wheel turn or a key goes on from here.
    if (view.scale !== before && drag?.kind === 'pan') {
      const [pointer] = pointers.values();
      if (pointer) drag = panFrom(pointer.x, pointer.y);
    }
  }
  const zoomTo = (next, clientX, clientY) => set(...about(view, next,
    ...(clientX === undefined ? [0.5, 0.5] : spotOn(onScreen(), clientX, clientY))));
  const whole = () => set(1, 0.5, 0.5);

  function pinchNow() {
    const [one, two] = [...pointers.values()];
    return { distance: Math.hypot(one.x - two.x, one.y - two.y) || 1, x: (one.x + two.x) / 2, y: (one.y + two.y) / 2 };
  }
  // A captured press's click and double-click go to the pane, so a press is captured only once it drags.
  function capture(pointerId) {
    try {
      pane.setPointerCapture(pointerId);
    } catch {
      // The drag still works while over the picture.
    }
  }

  pane.addEventListener('pointerdown', (e) => {
    if (e.pointerType === 'mouse' && e.button !== 0) return;
    pointers.set(e.pointerId, { x: e.clientX, y: e.clientY });
    if (pointers.size === 2) {
      drag = { kind: 'pinch', start: pinchNow(), view: { ...view }, photo: onScreen() };
      moved = true;
      pointers.forEach((_, pointerId) => capture(pointerId));
      return;
    }
    if (pointers.size > 2) return;
    moved = false;
    if (view.scale > 1) e.preventDefault();
    drag = panFrom(e.clientX, e.clientY);
  });
  pane.addEventListener('pointermove', (e) => {
    const pointer = pointers.get(e.pointerId);
    if (!pointer) return;
    pointer.x = e.clientX;
    pointer.y = e.clientY;
    if (!drag) return;
    if (drag.kind === 'pinch') {
      if (pointers.size === 2 && drag.photo.width) set(...pinched(drag, pinchNow()));
      return;
    }
    const dx = e.clientX - drag.x;
    const dy = e.clientY - drag.y;
    if (!moved && Math.hypot(dx, dy) < DRAG_SLOP) return;
    if (!moved) capture(e.pointerId);
    moved = true;
    if (view.scale === 1 || !drag.photo.width) return;
    pane.classList.add('is-panning');
    set(view.scale, ...panned(drag, dx, dy, view.scale));
  });
  function release(e) {
    if (!pointers.delete(e.pointerId)) return;
    if (drag?.kind === 'pinch') {
      // The finger left on the picture goes on moving what shows.
      if (pointers.size === 1) {
        const [rest] = pointers.values();
        drag = panFrom(rest.x, rest.y);
      } else if (!pointers.size) drag = null;
      return;
    }
    if (pointers.size) return;
    drag = null;
    pane.classList.remove('is-panning');
  }
  pane.addEventListener('pointerup', release);
  pane.addEventListener('pointercancel', release);
  pane.addEventListener('click', (e) => {
    if (!moved) return;
    moved = false;
    e.preventDefault();
    e.stopPropagation();
  }, true);
  pane.addEventListener('dblclick', (e) => {
    if (view.scale > 1) whole();
    else zoomTo(DOUBLE_CLICK_ZOOM, e.clientX, e.clientY);
  });
  pane.addEventListener('wheel', (e) => {
    const next = wheeled(view, e);
    if (next === null) return;
    e.preventDefault();
    zoomTo(next, e.clientX, e.clientY);
  }, { passive: false });

  for (const button of controls.querySelectorAll('button')) {
    // A click leaves no focus on the button, so the keys go on working the zoom.
    button.addEventListener('mousedown', (e) => e.preventDefault());
  }
  controls.addEventListener('click', (e) => {
    const button = e.target.closest('button');
    if (!button) return;
    if (button.dataset.zoom === 'in') zoomTo(view.scale * ZOOM_STEP);
    else if (button.dataset.zoom === 'out') zoomTo(view.scale / ZOOM_STEP);
    else if (button.dataset.zoom === 'whole') whole();
    else if ('zoomFull' in button.dataset) showFull();
  });
  function showFull() {
    if (document.fullscreenElement) document.exitFullscreen();
    else full.requestFullscreen?.();
  }

  const keys = {
    '+': () => zoomTo(view.scale * ZOOM_STEP),
    '=': () => zoomTo(view.scale * ZOOM_STEP),
    '-': () => zoomTo(view.scale / ZOOM_STEP),
    _: () => zoomTo(view.scale / ZOOM_STEP),
    0: whole,
    escape: whole,
    f: showFull,
  };
  document.addEventListener('keydown', (e) => {
    if (e.defaultPrevented || e.repeat || e.ctrlKey || e.metaKey || e.altKey || isTyping(e.target)
      || document.querySelector('.modal.show, dialog[open]')) return;
    const key = e.key.toLowerCase();
    if (e.shiftKey && key.startsWith('arrow') && view.scale > 1) {
      e.preventDefault();
      set(view.scale, ...stepped(view, key));
      return;
    }
    if (key === 'escape' && view.scale === 1) return;
    const act = keys[key];
    if (!act) return;
    e.preventDefault();
    act();
  });

  // The picture is measured again whenever it or its pane changes size, and starts whole when another takes its place.
  const resized = new ResizeObserver(apply);
  resized.observe(pane);
  resized.observe(picture());
  new MutationObserver(() => {
    resized.observe(picture());
    whole();
  }).observe(pane, { childList: true, subtree: true, attributes: true, attributeFilter: ['data-photo-crop'] });
  document.addEventListener('photo-editor:closed', whole);
}

// A page's picture to zoom: its pane data-photo-zoom, inside what shows full screen (data-zoom-screen), which holds the
// controls (data-zoom-controls).
for (const pane of document.querySelectorAll('[data-photo-zoom]')) {
  const screen = pane.closest('[data-zoom-screen]') || pane;
  zoomer(pane, screen.querySelector('[data-zoom-controls]'), screen);
}

// An old photo and its retakes: split by a draggable wiper (old photo left, retake right, opening view); side by side;
// single-image toggle by click or Space; Blink or Blink all retakes in turn; Blend with Edges over any mode; switching
// between retakes with Earlier/Later; shared zoom across views, photos and forms; Reshaped/Redrawn/As taken forms;
// fullscreen; optional Accept, Publish, and GIF export hooks via custom events. A page without an Accept button (such
// as the local ADB viewer) disables Accept and Enter.
import { isTyping } from './rephoto-dom.js';
import {
  DOUBLE_CLICK_ZOOM, DRAG_SLOP, MAX_ZOOM, ZOOM_STEP, about, fitted, panned, pinched, placeZoomed, settle, spotOn,
  stepped, wheeled,
} from './photo-zoom.js?v=2';
import { EDGE_COLOURS, WHOLE_PART as WHOLE, edgeLines } from './rephoto-edges.js?v=1';
import { LIGHT_LABELS, LIGHT_MODES, renderLightSet } from './rephoto-light.js?v=1';
import { arrived, post, send, undoLine } from './rephoto-not-a-match.js?v=3';

const HOLD_MS = 200; // Space down longer than this flips until let go; a shorter press steps once
const FLIP_MS = 100; // default blink interval
const FIRST_VIEW = 'split'; // opening view, and the one an active view button toggles back to
// Zoom uses photo-zoom.js. A press within LINE_REACH px of Split's line drags the line; shorter than DRAG_SLOP clicks.
const LINE_REACH = { mouse: 12, pen: 12, touch: 24 };

const stage = document.querySelector('[data-rephoto-stage]');
const controls = document.querySelector('[data-rephoto-controls]');
if (stage && controls) {
  const figures = [...stage.querySelectorAll('[data-version]')];
  const sections = [...document.querySelectorAll('[data-retake]')];
  const picks = [...document.querySelectorAll('[data-pick]')];
  const laterLine = document.querySelector('[data-later-line]');
  const later = document.querySelector('[data-later]');
  const place = document.querySelector('[data-place]');
  const line = stage.querySelector('[data-line]');
  const field = stage.querySelector('[data-line-field]');
  const slider = field.querySelector('input');
  const splitLabel = slider.getAttribute('aria-label');
  const blendLabel = slider.dataset.blendLabel;
  const lineValue = field.querySelector('[data-line-value]');
  const lineLabel = field.querySelector('[data-line-label]');
  const lineHead = field.querySelector('.rp-line-head');
  const lineOld = field.querySelector('[data-line-old]');
  const lineMiddle = lineValue.parentElement;
  const lineNew = field.querySelector('[data-line-new]');
  const oldCaption = stage.querySelector('[data-old-caption]');
  const panes = [...stage.querySelectorAll('.rp-pane')];
  const zoomLevel = controls.querySelector('[data-zoom-level]');
  const edgesCanvas = stage.querySelector('[data-edges]');
  const listUrl = controls.querySelector('[data-not-a-match]').dataset.list;
  const acceptButton = controls.querySelector('[data-accept]');
  const acceptWords = acceptButton?.querySelector('[data-accept-words]');
  const FORM_WORDS = { taken: 'as taken', reshaped: 'reshaped', redrawn: 'redrawn' };
  const FORM_LABELS = { taken: 'As taken', reshaped: 'Reshaped', redrawn: 'Redrawn' };
  const FORMS = ['reshaped', 'redrawn', 'taken'];
  // A retake without the form chosen shows the next it has that is drawn less.
  const FALLBACKS = { redrawn: ['redrawn', 'reshaped', 'taken'], reshaped: ['reshaped', 'taken'], taken: ['taken'] };
  const speeds = [...controls.querySelectorAll('[data-every]')].map((button) => Number(button.dataset.every));
  const count = sections.length;
  const has = (section, form) => section.dataset.forms.split(' ').includes(form);
  const anyAdjusted = sections.some((section) => has(section, 'reshaped') || has(section, 'redrawn'));
  const undo = undoLine();
  arrived(undo, (keys) => location.pathname.replace(/[^/]+\/$/, `${keys[0]}/`));

  const kept = (name) => {
    try {
      return JSON.parse(localStorage.getItem(`rephoto.${name}`));
    } catch {
      return null;
    }
  };
  const keep = (name, value) => {
    try {
      localStorage.setItem(`rephoto.${name}`, JSON.stringify(value));
    } catch {
      // A private window keeps nothing.
    }
  };
  const percent = (value) => Math.min(100, Math.max(0, Number.isFinite(value) ? value : 50));

  // view: 'side' (the old photo beside the chosen retake), 'split' (the two over each other, split by a line), 'blend'
  // (the old photo over the chosen retake, see-through), 'one' (one version alone), 'blink' (the old photo and the
  // chosen retake in turn) or 'all' (the old photo and every retake in turn). version 0 is the old photo, 1 to count the retakes in time order; retake is the chosen one,
  // whose facts show. form is the one he chose, null until he does. at is the line's place, in percent of the photo's
  // width; mix the old photo's strength in Blend, in percent, half at first as on the phone; edges whether Edges is on.
  // light: 'original', 'even' (matched midpoint in CIE Lab) or 'standard' (independent neutral daylight + gentle CLAHE),
  // kept in the URL.
  const initialLight = new URLSearchParams(location.search).get('light');
  const state = {
    view: FIRST_VIEW,
    version: 0,
    retake: Math.max(1, sections.findIndex((section) => !section.hidden) + 1),
    form: null,
    light: LIGHT_MODES.includes(initialLight) ? initialLight : 'original',
    every: speeds.includes(kept('every')) ? kept('every') : FLIP_MS,
    at: percent(kept('line')),
    mix: percent(kept('blend')),
    edges: kept('edges') === true,
    included: new Set(sections.map((section, n) => n + 1)),
  };
  const pageUrl = (base) => {
    const url = new URL(base, location.href);
    const params = new URLSearchParams(location.search);
    if (state.light === 'original') params.delete('light');
    else params.set('light', state.light);
    const query = params.toString();
    return `${url.pathname}${query ? `?${query}` : ''}${location.hash}`;
  };
  const originalSrcOf = (img) => {
    if (!img.dataset.originalSrc) img.dataset.originalSrc = img.getAttribute('src') || img.src;
    return img.dataset.originalSrc;
  };
  for (const img of stage.querySelectorAll('img')) originalSrcOf(img);
  const rawImages = new Map();
  function rawImage(url) {
    if (!rawImages.has(url)) {
      rawImages.set(url, new Promise((resolve, reject) => {
        const probe = new Image();
        probe.addEventListener('load', () => resolve(probe), { once: true });
        probe.addEventListener('error', () => {
          rawImages.delete(url);
          reject(new Error('photo did not load'));
        }, { once: true });
        probe.src = url;
      }));
    }
    return rawImages.get(url);
  }
  const MAX_LIGHT_CACHE = 48;
  const lightCache = new Map(); // `${mode}|${orig}|${partnerKey}` -> blob URL
  let lightGen = 0;
  let lightBusy = false;
  function putLightCache(key, blobUrl) {
    if (lightCache.has(key)) URL.revokeObjectURL(lightCache.get(key));
    lightCache.set(key, blobUrl);
    while (lightCache.size > MAX_LIGHT_CACHE) {
      const oldest = lightCache.keys().next().value;
      URL.revokeObjectURL(lightCache.get(oldest));
      lightCache.delete(oldest);
    }
  }
  function evictLightFor(origUrl) {
    for (const [key, blobUrl] of [...lightCache.entries()]) {
      if (key.includes(origUrl)) {
        URL.revokeObjectURL(blobUrl);
        lightCache.delete(key);
      }
    }
  }
  window.addEventListener('pagehide', () => {
    for (const blobUrl of lightCache.values()) URL.revokeObjectURL(blobUrl);
    lightCache.clear();
  });
  // Blink all's order: the old photo, then the retakes he included, in time order.
  const sequence = () => [0, ...[...state.included].sort((a, b) => a - b)];
  let timer = null;
  // The zoom every photo shares: how many times enlarged, and the spot of the photo in the middle of what shows, 0 to 1
  // across and down. It never shows past a photo's edge.
  const view = { scale: 1, x: 0.5, y: 0.5 };
  // Pointers on the photos: one moves Split's line or what shows, two pinch. dragged is set once a press has moved, so
  // the click that ends it does nothing.
  const pointers = new Map();
  let drag = null;
  let dragged = false;

  // The form a retake shows: its best until he chooses one.
  const shownForm = (section) => (state.form
    ? FALLBACKS[state.form].find((form) => has(section, form)) : section.dataset.best);

  // Reshaped or redrawn, the chosen retake beside its class's own crop of the old photo; as taken, beside the whole
  // old photo.
  function figureOf(version) {
    if (version === 0) {
      const shot = `${shownForm(sections[state.retake - 1])}-old`;
      return figures.find((figure) => figure.dataset.shot === shot && Number(figure.dataset.of) === state.retake)
        || figures.find((figure) => figure.dataset.shot === 'old');
    }
    const shot = shownForm(sections[version - 1]);
    return figures.find((figure) => Number(figure.dataset.version) === version && figure.dataset.shot === shot);
  }

  const pressed = (selector, on) => {
    for (const button of controls.querySelectorAll(selector)) button.setAttribute('aria-pressed', String(on(button)));
  };

  // Where object-fit: contain draws the whole picture in its pane: centered, at its own shape. The pane, not the
  // picture, is measured, as the zoom moves the picture and not its pane.
  function drawn(img) {
    const box = img.parentElement.getBoundingClientRect();
    const scale = Math.min(box.width / img.naturalWidth, box.height / img.naturalHeight);
    const width = img.naturalWidth * scale;
    const height = img.naturalHeight * scale;
    return { left: box.left + (box.width - width) / 2, top: box.top + (box.height - height) / 2, width, height };
  }

  // The part of each picture the zoom shows, as fractions of it (WHOLE's).
  const shownPart = () => ({ x: view.x - 0.5 / view.scale, y: view.y - 0.5 / view.scale, size: 1 / view.scale });

  // Every photo enlarged about the same spot of it, in its own pane, behind ones too, so a flip shows it zoomed at once;
  // each pane clipped to where its whole photo lies, so a zoomed photo keeps that place.
  function applyView() {
    const zoomed = view.scale > 1;
    for (const pane of panes) {
      const img = pane.firstElementChild;
      const box = fitted(pane, img);
      if (box) placeZoomed(pane, img, view, box);
    }
    stage.classList.toggle('is-zoomed', zoomed);
    if (!zoomed) stage.classList.remove('is-at-line');
    zoomLevel.textContent = `${view.scale.toFixed(1)}×`;
    for (const button of controls.querySelectorAll('[data-zoom]')) {
      const { zoom } = button.dataset;
      button.disabled = zoom === 'in' ? view.scale >= MAX_ZOOM : !zoomed;
    }
    // Publish (rephoto-publish.js) offers to crop to what shows while Reshaped or Redrawn is zoomed in.
    const section = sections[state.retake - 1];
    document.dispatchEvent(new CustomEvent('rephoto:viewed', {
      detail: { scale: view.scale, form: section ? shownForm(section) : 'taken' },
    }));
  }

  // Edges are found again for what shows once the zoom stops, as each finding takes a moment; meanwhile they are off.
  let edgesTimer = null;
  function edgesLater() {
    if (state.edges) edgesCanvas.hidden = true;
    clearTimeout(edgesTimer);
    edgesTimer = setTimeout(drawEdges, 150);
  }

  function setView(next, x, y) {
    const before = view.scale;
    settle(view, next, x, y);
    applyView();
    edgesLater();
    // A drag held through a wheel turn or a key goes on from here.
    if (view.scale !== before && drag && drag.kind === 'pan') {
      const [pointer] = pointers.values();
      if (pointer) drag = panFrom(pointer.x, pointer.y);
    }
  }

  function whole() {
    const zoomed = view.scale > 1;
    setView(1, 0.5, 0.5);
    return zoomed;
  }

  // The photo shown under a point: of the two side by side, the one there; otherwise the one in front.
  function photoAt(clientX, clientY) {
    const shown = figures.filter((figure) => !figure.classList.contains('is-behind'))
      .map((figure) => figure.querySelector('img'));
    return shown.find((img) => {
      const box = img.parentElement.getBoundingClientRect();
      return clientX >= box.left && clientX <= box.right && clientY >= box.top && clientY <= box.bottom;
    }) || shown[0] || figureOf(0).querySelector('img');
  }

  // Zoom to next, the spot under the point staying there; without a point, the middle of what shows stays.
  function zoomTo(next, clientX, clientY) {
    let spot = [0.5, 0.5];
    if (clientX !== undefined) {
      const img = photoAt(clientX, clientY);
      spot = spotOn(img.naturalWidth ? drawn(img) : null, clientX, clientY);
    }
    setView(...about(view, next, ...spot));
  }

  const pan = (key) => setView(view.scale, ...stepped(view, key));

  // Split and Blend share the slider under the photo, which spans it, so its knob (Bootstrap's, 1rem across) sits
  // under the line. In Split it places the line, the retake over the old photo cut away left of it; in Blend it sets
  // how strongly the old photo shows over the retake. At its right end both show the old photo alone.
  // The captions above it reach past a narrow photo's edges as far as they need, toward the frame's.
  function placeField() {
    const old = figureOf(0);
    const retake = figureOf(state.retake);
    const split = state.view === 'split';
    const value = split ? state.at : state.mix;
    lineValue.textContent = `${Math.round(value)}%`;
    lineLabel.hidden = split;
    slider.value = String(value);
    slider.setAttribute('aria-label', split ? splitLabel : blendLabel);
    lineOld.innerHTML = old.querySelector('figcaption').innerHTML;
    lineNew.innerHTML = retake.querySelector('figcaption').innerHTML;
    if (!split) old.style.opacity = String(state.mix / 100);
    const img = old.querySelector('img');
    if (!img.naturalWidth) return; // placed again once it has loaded
    const photo = drawn(img);
    const box = stage.getBoundingClientRect();
    if (split) {
      const x = photo.left + (photo.width * state.at) / 100;
      retake.style.clipPath = `inset(0 0 0 ${x - retake.getBoundingClientRect().left}px)`;
      line.style.left = `${x - box.left}px`;
      line.style.top = `${photo.top - box.top}px`;
      line.style.height = `${photo.height}px`;
    }
    const half = parseFloat(getComputedStyle(document.documentElement).fontSize) / 2;
    const padding = parseFloat(getComputedStyle(stage).paddingLeft);
    const left = Math.max(0, photo.left - box.left - padding - half);
    const right = Math.max(0, box.right - padding - (photo.left + photo.width) - half);
    field.style.setProperty('--rp-under-left', `${left}px`);
    field.style.setProperty('--rp-under-right', `${right}px`);
    const gap = parseFloat(getComputedStyle(lineHead).columnGap) || 0;
    const need = lineOld.scrollWidth + lineMiddle.scrollWidth + lineNew.scrollWidth + 2 * gap;
    const short = Math.max(0, need - (box.width - 2 * padding - left - right));
    const fromLeft = Math.min(left, short / 2);
    const fromRight = Math.min(right, short - fromLeft);
    lineHead.style.marginLeft = `${left - Math.min(left, fromLeft + (short - fromLeft - fromRight))}px`;
    lineHead.style.marginRight = `${right - fromRight}px`;
  }

  // Over each photo shown, the old photo's edges and the chosen retake's, each where object-fit: contain draws that
  // picture in the photo's box: in one frame they lie as the photos do, and side by side each photo carries the
  // other's lines as well as its own. Drawn again only when what shows or where it lies changes, so a blink does not.
  const edgeCache = new Map(); // the last pictures' lines, by picture, size, colour and the part shown
  let edgesDrawn = '';

  function linesOf(img, width, height, colour, part) {
    const key = `${img.currentSrc || img.src} ${width}x${height} ${colour} ${part.x} ${part.y} ${part.size}`;
    if (!edgeCache.has(key)) {
      edgeCache.set(key, edgeLines(img, width, height, EDGE_COLOURS[colour], part));
      if (edgeCache.size > 2 * count + 6) edgeCache.delete(edgeCache.keys().next().value);
    }
    return edgeCache.get(key);
  }

  function drawEdges() {
    edgesCanvas.hidden = !state.edges;
    if (!state.edges) {
      edgesDrawn = '';
      return;
    }
    const box = stage.getBoundingClientRect();
    const together = state.view === 'all' ? [0, state.version].filter((v, n) => !n || v) : [0, state.retake];
    const pictures = together.map((version) => [pictureOf(version), version ? 'retake' : 'old'])
      .map(([figure, colour]) => [figure.querySelector('img'), colour])
      .filter(([img]) => img.naturalWidth);
    const frames = new Map();
    for (const figure of figures) {
      if (figure.classList.contains('is-behind')) continue;
      const frame = figure.querySelector('.rp-pane').getBoundingClientRect();
      frames.set(`${frame.left} ${frame.top} ${frame.width} ${frame.height}`, frame);
    }
    const part = shownPart();
    const places = [];
    for (const frame of frames.values()) {
      for (const [img, colour] of pictures) {
        const scale = Math.min(frame.width / img.naturalWidth, frame.height / img.naturalHeight);
        const width = Math.round(img.naturalWidth * scale);
        const height = Math.round(img.naturalHeight * scale);
        if (width < 3 || height < 3) continue;
        const left = Math.round(frame.left - box.left + (frame.width - width) / 2);
        const top = Math.round(frame.top - box.top + (frame.height - height) / 2);
        places.push({ img, colour, width, height, left, top });
      }
    }
    const now = JSON.stringify([Math.round(box.width), Math.round(box.height), part, places.map(
      ({ img, colour, width, height, left, top }) => [img.currentSrc || img.src, colour, width, height, left, top])]);
    if (now === edgesDrawn) return;
    edgesDrawn = now;
    edgesCanvas.width = Math.round(box.width);
    edgesCanvas.height = Math.round(box.height);
    const context = edgesCanvas.getContext('2d');
    context.globalCompositeOperation = 'lighter';
    for (const { img, colour, width, height, left, top } of places) {
      try {
        context.drawImage(linesOf(img, width, height, colour, part), left, top);
      } catch {
        // A picture from another site cannot be read; it shows without its lines.
      }
    }
  }

  function draw() {
    const side = state.view === 'side';
    const split = state.view === 'split';
    const blend = state.view === 'blend';
    stage.classList.toggle('is-side', side);
    stage.classList.toggle('is-split', split);
    stage.classList.toggle('is-blend', blend);
    const shown = new Set(side || split || blend ? [figureOf(0), figureOf(state.retake)] : [pictureOf(state.version)]);
    for (const figure of figures) {
      figure.classList.toggle('is-behind', !shown.has(figure));
      figure.style.clipPath = '';
      figure.style.opacity = '';
    }
    line.hidden = !split;
    field.hidden = !split && !blend;
    applyView();
    sections.forEach((section, n) => { section.hidden = n + 1 !== state.retake; });
    for (const row of picks) row.classList.toggle('is-selected', Number(row.dataset.pick) === state.retake);
    const facts = sections[state.retake - 1];
    if (facts && later) {
      later.textContent = facts.dataset.later;
      laterLine.hidden = !facts.dataset.later;
    }
    if (place) place.textContent = String(state.retake);
    if (oldCaption && facts) oldCaption.textContent = facts.dataset.oldCaption;
    pressed('[data-view]', (button) => button.dataset.view === shownView());
    pressed('[data-every]', (button) => Number(button.dataset.every) === state.every);
    pressed('[data-edges-switch]', () => state.edges);
    pressed('[data-light]', (button) => button.dataset.light === state.light);
    drawForms();
    drawAccept();
    syncLight();
    if (split || blend) placeField();
    drawEdges();
  }

  // Keep the compared pictures in the chosen Light mode ('original', 'even' or 'standard'), computed client-side from
  // their pristine originals so no stored file changes and rapid switches never race.
  function syncLight() {
    if (state.light === 'original') {
      lightGen += 1;
      lightBusy = false;
      for (const figure of figures) {
        const img = figure.querySelector('img');
        const orig = originalSrcOf(img);
        if (img.getAttribute('src') !== orig) img.src = orig;
      }
      return;
    }
    let targets;
    if (state.view === 'all') {
      if (!allOf(0)) return; // Blink all will call draw() once its cropped pictures are ready
      targets = sequence().map((version) => pictureOf(version));
    } else {
      targets = [figureOf(0), figureOf(state.retake)];
    }
    const items = targets.filter(Boolean).map((figure) => {
      const img = figure.querySelector('img');
      return { img, orig: originalSrcOf(img) };
    });
    if (!items.length) return;
    const mode = state.light;
    const partnerKey = mode === 'even' ? items.map((item) => item.orig).sort().join('|') : '';
    const keys = items.map((item) => `${mode}|${item.orig}|${partnerKey}`);
    if (keys.every((key, n) => lightCache.get(key) === items[n].img.getAttribute('src'))) {
      lightBusy = false;
      return;
    }
    if (keys.every((key) => lightCache.has(key))) {
      lightGen += 1;
      lightBusy = false;
      keys.forEach((key, n) => {
        const url = lightCache.get(key);
        if (items[n].img.getAttribute('src') !== url) items[n].img.src = url;
      });
      return;
    }
    const gen = ++lightGen;
    lightBusy = true;
    (async () => {
      try {
        const loadedRaw = await Promise.all(items.map((item) => rawImage(item.orig)));
        if (gen !== lightGen) return;
        const urls = await renderLightSet(loadedRaw, mode);
        if (gen !== lightGen) {
          urls.forEach((blobUrl) => URL.revokeObjectURL(blobUrl));
          return;
        }
        keys.forEach((key, n) => {
          putLightCache(key, urls[n]);
          items[n].img.src = urls[n];
        });
        await Promise.all(items.map((item) => loaded(item.img)));
        if (gen !== lightGen) return;
        lightBusy = false;
        applyView();
        if (state.view === 'split' || state.view === 'blend') placeField();
        drawEdges();
      } catch (error) {
        if (gen !== lightGen) return;
        lightBusy = false;
        undo.fail(`Light: ${error.message}`);
      }
    })();
  }

  function setLight(mode) {
    if (!LIGHT_MODES.includes(mode) || state.light === mode) return;
    state.light = mode;
    const current = sections[state.retake - 1];
    if (current) history.replaceState(null, '', pageUrl(current.dataset.url));
    draw();
  }

  function nextLight() {
    setLight(LIGHT_MODES[(LIGHT_MODES.indexOf(state.light) + 1) % LIGHT_MODES.length]);
  }

  // Edges stays on, as on the phone, until he turns it off.
  function toggleEdges() {
    state.edges = !state.edges;
    keep('edges', state.edges);
    draw();
  }

  // The form buttons follow the chosen retake: the form it shows pressed, those it lacks off, saying why.
  function drawForms() {
    const section = sections[state.retake - 1];
    const shown = shownForm(section);
    const why = { reshaped: section.dataset.whyReshaped, redrawn: section.dataset.whyRedrawn };
    for (const button of controls.querySelectorAll('[data-form]')) {
      const { form } = button.dataset;
      button.setAttribute('aria-pressed', String(form === shown));
      button.disabled = !has(section, form);
      if (button.disabled) button.title = why[form];
      else button.removeAttribute('title');
    }
  }

  // Accept takes the form the chosen retake shows.
  function drawAccept() {
    if (!acceptButton) return;
    const section = sections[state.retake - 1];
    const shown = shownForm(section);
    const on = section.dataset.accepted === shown;
    acceptButton.setAttribute('aria-pressed', String(on));
    acceptWords.textContent = `${on ? 'Accepted' : 'Accept'} ${FORM_WORDS[shown]}`;
    for (const each of sections) {
      const { accepted } = each.dataset;
      each.querySelector('[data-accepted-text]').textContent = accepted ? `Yes, ${FORM_WORDS[accepted]}` : 'No';
    }
    for (const row of picks) {
      const { accepted } = sections[Number(row.dataset.pick) - 1].dataset;
      row.querySelector('[data-accepted-cell]').textContent = accepted ? FORM_LABELS[accepted] : '';
    }
  }

  // Saves one retake's Accept; resolves to any other retakes in the same visit that the server unchecked.
  async function saveAccept(section, form) {
    const answer = await send(section.dataset.acceptUrl, [['form', form]]);
    section.dataset.accepted = form;
    const others = sections.filter((each) => answer.taken_back?.includes(each.dataset.key))
      .map((each) => [each, each.dataset.accepted]);
    for (const [each] of others) each.dataset.accepted = '';
    draw();
    document.dispatchEvent(new CustomEvent('rephoto:accept-changed'));
    return others;
  }

  // Accept again takes it back; accepting another form changes it; accepting a try takes back the one accepted from
  // its visit. The undo line can take back either, and puts back what it took.
  async function accept() {
    const section = sections[state.retake - 1];
    const before = section.dataset.accepted;
    const shown = shownForm(section);
    const after = before === shown ? '' : shown;
    let others;
    try {
      others = await saveAccept(section, after);
    } catch (error) {
      undo.fail(`Not saved: ${error.message}`);
      return;
    }
    const retake = `the retake of ${section.dataset.taken}`;
    const instead = others.map(([each]) => `, in place of the one of ${each.dataset.taken}`).join('');
    undo.push({
      text: after ? `Accepted ${FORM_WORDS[after]}: ${retake}${instead}.` : `No longer accepted: ${retake}.`,
      undo: async () => {
        await saveAccept(section, before);
        for (const [each, form] of others) await saveAccept(each, form);
      },
    });
  }

  // A retake chosen while it blinks goes on blinking with the old photo.
  function choose(retake) {
    state.retake = Math.min(count, Math.max(1, retake));
    if ((state.view === 'one' || state.view === 'blink') && state.version) state.version = state.retake;
    history.replaceState(null, '', pageUrl(sections[state.retake - 1].dataset.url));
  }

  // The blink flips between the old photo and the chosen retake, one retake at a time; Blink all shows
  // the old photo and then each retake he included (all at first), in time order, and again.
  function blink() {
    clearInterval(timer);
    timer = state.view === 'blink' || state.view === 'all' ? setInterval(() => {
      const order = sequence();
      state.version = state.view === 'all'
        ? order[(order.indexOf(state.version) + 1) % order.length] : (state.version ? 0 : state.retake);
      draw();
    }, state.every) : null;
  }

  // Blink all's pictures, by version: each included retake reshaped or redrawn, and the old photo, cut to the part of
  // the old frame every one of them covers, so they line up as they flip; a retake as taken as it is. Made in the page from
  // the pictures it has, again when a form changes.
  const all = { forms: '', made: '', pictures: null };

  // Resolves once img has loaded; decode() waits for a tab to show, and this works in one behind others too.
  const loaded = (img) => new Promise((resolve, reject) => {
    if (img.complete && img.naturalWidth) resolve();
    else {
      img.addEventListener('load', () => resolve(), { once: true });
      img.addEventListener('error', () => reject(new Error(`${img.alt} did not load`)), { once: true });
    }
  });

  async function cropped(figure, box, common) {
    const src = originalSrcOf(figure.querySelector('img'));
    const img = await rawImage(src);
    const ratio = img.naturalWidth / box[2];
    const canvas = document.createElement('canvas');
    canvas.width = Math.round(common[2] * ratio);
    canvas.height = Math.round(common[3] * ratio);
    canvas.getContext('2d').drawImage(img, (common[0] - box[0]) * ratio, (common[1] - box[1]) * ratio,
      canvas.width, canvas.height, 0, 0, canvas.width, canvas.height);
    const blob = await new Promise((resolve) => { canvas.toBlob(resolve, 'image/jpeg', 0.92); });
    const copy = figure.cloneNode(true);
    copy.dataset.shot = 'all';
    copy.classList.add('is-behind');
    const picture = copy.querySelector('img');
    const url = URL.createObjectURL(blob);
    picture.dataset.originalSrc = url;
    picture.src = url;
    await loaded(picture);
    return copy;
  }

  async function makeAll(forms) {
    const shown = sections.map(shownForm);
    const framed = sequence().slice(1).filter((version) => shown[version - 1] !== 'taken');
    const boxes = Object.fromEntries(framed.map((version) => [version,
      JSON.parse(sections[version - 1].dataset.boxes || '{}')[shown[version - 1]]]));
    const pictures = new Map();
    if (framed.length) {
      const left = Math.max(...framed.map((v) => boxes[v][0]));
      const top = Math.max(...framed.map((v) => boxes[v][1]));
      const right = Math.min(...framed.map((v) => boxes[v][0] + boxes[v][2]));
      const bottom = Math.min(...framed.map((v) => boxes[v][1] + boxes[v][3]));
      if (right <= left || bottom <= top) throw new Error('the retakes reshaped and redrawn share no part of the frame');
      const common = [left, top, right - left, bottom - top];
      const first = framed[0];
      const oldFigure = figures.find((figure) => figure.dataset.shot === `${shown[first - 1]}-old`
        && Number(figure.dataset.of) === first);
      const made = await Promise.all([cropped(oldFigure, boxes[first], common),
        ...framed.map((version) => cropped(figureOf(version), boxes[version], common))]);
      [0, ...framed].forEach((version, n) => pictures.set(version, made[n]));
    }
    if (all.forms !== forms) {
      for (const unused of pictures.values()) {
        const unusedSrc = unused.querySelector('img').dataset.originalSrc;
        if (unusedSrc) URL.revokeObjectURL(unusedSrc);
      }
      return;
    }
    for (const old of all.pictures?.values() ?? []) {
      if (old.dataset.shot !== 'all') continue;
      const oldImg = old.querySelector('img');
      const oldOrig = oldImg.dataset.originalSrc || oldImg.src;
      URL.revokeObjectURL(oldOrig);
      rawImages.delete(oldOrig);
      evictLightFor(oldOrig);
      old.remove();
      resized.unobserve(old.querySelector('.rp-pane'));
      figures.splice(figures.indexOf(old), 1);
      panes.splice(panes.indexOf(old.querySelector('.rp-pane')), 1);
    }
    for (const picture of pictures.values()) {
      edgesCanvas.before(picture);
      figures.push(picture);
      panes.push(picture.querySelector('.rp-pane'));
      resized.observe(picture.querySelector('.rp-pane'));
    }
    all.pictures = pictures;
    all.made = forms;
    draw();
  }

  // The picture of a version the view shows: in Blink all its own, until they are made the others.
  const pictureOf = (version) => (state.view === 'all' ? allOf(version) ?? figureOf(version) : figureOf(version));

  // Blink all's picture of a version, or null while it is being made.
  function allOf(version) {
    const forms = `${sections.map(shownForm).join(' ')} ${sequence().join(' ')}`;
    if (all.forms !== forms) {
      all.forms = forms;
      makeAll(forms).catch((error) => {
        all.forms = '';
        undo.fail(`Blink all: ${error.message}`);
      });
    }
    if (all.made !== forms) return null;
    return all.pictures.get(version) ?? (version ? figureOf(version) : figures.find((f) => f.dataset.shot === 'old'));
  }

  function show(view, version = state.version) {
    state.view = view;
    state.version = version;
    blink();
    draw();
  }

  // The view as its button names it: Old and New for one photo alone.
  const shownView = () => (state.view === 'one' ? (state.version ? 'new' : 'old') : state.view);

  // A view's button or key: the view shown, chosen again, goes back to the first, Split.
  function chooseView(view) {
    if (view === shownView()) show(FIRST_VIEW);
    else if (view === 'old') show('one', 0);
    else if (view === 'new') show('one', state.retake);
    else show(view);
  }

  // One photo alone, or a blink, goes on to the other of the old photo and the chosen retake; side by side, the split
  // and the blend open the old photo.
  function flip() {
    if (state.view === 'side' || state.view === 'split' || state.view === 'blend') {
      show('one', 0);
      return;
    }
    show('one', state.version ? 0 : state.retake);
  }

  // Space: a press steps once at once; held, it flips between the old photo and the retake he had chosen, every
  // state.every, and when let go the page is as it was before the press.
  let holding = null;
  let flipping = null;
  let before = null;

  function spaceDown() {
    if (holding || flipping) spaceUp();
    before = { view: state.view, version: state.version, retake: state.retake };
    flip();
    holding = setTimeout(() => {
      holding = null;
      clearInterval(timer);
      choose(before.retake);
      state.view = 'one';
      state.version = 0;
      draw();
      flipping = setInterval(() => {
        state.version = state.version ? 0 : state.retake;
        draw();
      }, state.every);
    }, HOLD_MS);
  }

  function spaceUp() {
    clearTimeout(holding);
    holding = null;
    if (!flipping) return;
    clearInterval(flipping);
    flipping = null;
    show(before.view, before.version);
  }

  function step(by) {
    choose(state.retake + by);
    draw();
  }

  function form(which) {
    if (!anyAdjusted) return;
    state.form = which;
    draw();
  }

  // A steps the chosen retake through the forms it has.
  function nextForm() {
    const section = sections[state.retake - 1];
    const forms = FORMS.filter((each) => has(section, each));
    if (forms.length > 1) form(forms[(forms.indexOf(shownForm(section)) + 1) % forms.length]);
  }

  function full() {
    if (document.fullscreenElement) document.exitFullscreen();
    else stage.requestFullscreen?.();
  }

  // The chosen retake leaves the list, by kind: 'dismiss' (a match he is done with) or 'not-a-match'; the page goes
  // on to the next retake of the series, or back to the list, and the line there can undo it.
  async function takeOff(kind) {
    const section = sections[state.retake - 1];
    const { key } = section.dataset;
    try {
      await post(undo.urls[kind], [key]);
    } catch (error) {
      undo.fail(`Not saved: ${error.message}`);
      return;
    }
    const next = sections[state.retake] ?? sections[state.retake - 2];
    location.replace(`${next ? next.dataset.url : listUrl}?removed=${key}${kind === 'dismiss' ? '&as=dismiss' : ''}`);
  }

  function lineTo(clientX) {
    const img = figureOf(0).querySelector('img');
    if (!img.naturalWidth) return;
    const photo = drawn(img);
    state.at = percent(((clientX - photo.left) / photo.width) * 100);
    placeField();
  }

  // The slider: the line's place in Split, the old photo's strength in Blend, each kept for next time.
  function slide(value) {
    if (state.view === 'split') state.at = percent(value);
    else state.mix = percent(value);
    placeField();
  }
  const slid = () => (state.view === 'split' ? state.at : state.mix);
  const keepSlid = () => keep(state.view === 'split' ? 'line' : 'blend', slid());

  for (const button of controls.querySelectorAll('button')) {
    // A click leaves no focus on the button, so Space then flips the photos rather than pressing the button again.
    button.addEventListener('mousedown', (e) => e.preventDefault());
  }
  controls.addEventListener('click', (e) => {
    const button = e.target.closest('button');
    if (!button) return;
    if (button.dataset.view) chooseView(button.dataset.view);
    else if (button.dataset.form) form(button.dataset.form);
    else if (button.dataset.light) setLight(button.dataset.light);
    else if (button.dataset.step) step(Number(button.dataset.step));
    else if (button.dataset.every) {
      state.every = Number(button.dataset.every);
      keep('every', state.every);
      blink();
      draw();
    } else if ('accept' in button.dataset) accept();
    else if ('notAMatch' in button.dataset) takeOff('not-a-match');
    else if ('dismiss' in button.dataset) takeOff('dismiss');
    else if ('full' in button.dataset) full();
    else if ('edgesSwitch' in button.dataset) toggleEdges();
    else if (button.dataset.zoom === 'in') zoomTo(view.scale * ZOOM_STEP);
    else if (button.dataset.zoom === 'out') zoomTo(view.scale / ZOOM_STEP);
    else if (button.dataset.zoom === 'whole') whole();
  });

  // A click on a photo flips, or side by side shows that one alone; the click that ends a drag does nothing.
  stage.addEventListener('click', (e) => {
    if (dragged) {
      dragged = false;
      return;
    }
    const figure = e.target.closest('[data-version]');
    if (state.view === 'split' || !figure || e.target.tagName !== 'IMG') return;
    if (state.view === 'side') show('one', Number(figure.dataset.version) === 0 ? 0 : state.retake);
    else flip();
  });

  function nearLine(e) {
    if (state.view !== 'split') return false;
    const img = figureOf(0).querySelector('img');
    if (!img.naturalWidth) return false;
    const photo = drawn(img);
    const x = photo.left + (photo.width * state.at) / 100;
    return Math.abs(e.clientX - x) <= (LINE_REACH[e.pointerType] || LINE_REACH.mouse);
  }

  function panFrom(x, y) {
    const img = photoAt(x, y);
    return { kind: 'pan', x, y, view: { ...view }, photo: img.naturalWidth ? drawn(img) : null };
  }

  function pinchNow() {
    const [one, two] = [...pointers.values()];
    return { distance: Math.hypot(one.x - two.x, one.y - two.y) || 1, x: (one.x + two.x) / 2, y: (one.y + two.y) / 2 };
  }

  // A captured press's click and double-click go to the stage, so a press is captured only once it drags, and a
  // click keeps its photo.
  function capture(pointerId) {
    try {
      stage.setPointerCapture(pointerId);
    } catch {
      // The drag still works while over the photos.
    }
  }

  const overPhoto = (e) => panes.some((pane) => {
    const box = pane.getBoundingClientRect();
    return box.width > 0 && e.clientX >= box.left && e.clientX <= box.right
      && e.clientY >= box.top && e.clientY <= box.bottom;
  });

  // In Split a press on a photo puts the line there and a drag moves it; zoomed in, a press near the line does, and
  // elsewhere a drag moves around what shows, as in every view. Two fingers pinch.
  stage.addEventListener('pointerdown', (e) => {
    if ((e.pointerType === 'mouse' && e.button !== 0) || !e.target.closest('.rp-pane')) return;
    pointers.set(e.pointerId, { x: e.clientX, y: e.clientY });
    if (pointers.size === 2) {
      const start = pinchNow();
      const img = photoAt(start.x, start.y);
      drag = { kind: 'pinch', start, view: { ...view }, photo: img.naturalWidth ? drawn(img) : null };
      dragged = true;
      pointers.forEach((_, pointerId) => capture(pointerId));
      return;
    }
    if (pointers.size > 2) return;
    dragged = false;
    if (state.view === 'split' && (view.scale === 1 || nearLine(e))) {
      e.preventDefault();
      capture(e.pointerId);
      drag = { kind: 'line' };
      lineTo(e.clientX);
    } else {
      if (view.scale > 1) e.preventDefault();
      drag = panFrom(e.clientX, e.clientY);
    }
  });
  stage.addEventListener('pointermove', (e) => {
    const pointer = pointers.get(e.pointerId);
    if (!pointer) {
      stage.classList.toggle('is-at-line', view.scale > 1 && nearLine(e));
      return;
    }
    pointer.x = e.clientX;
    pointer.y = e.clientY;
    if (!drag) return;
    if (drag.kind === 'pinch') {
      if (pointers.size < 2 || !drag.photo) return;
      setView(...pinched(drag, pinchNow()));
    } else if (drag.kind === 'line') {
      lineTo(e.clientX);
    } else {
      const dx = e.clientX - drag.x;
      const dy = e.clientY - drag.y;
      if (!dragged && Math.hypot(dx, dy) < DRAG_SLOP) return;
      if (!dragged) capture(e.pointerId);
      dragged = true;
      if (view.scale === 1 || !drag.photo) return;
      stage.classList.add('is-panning');
      setView(view.scale, ...panned(drag, dx, dy, view.scale));
    }
  });
  function release(e) {
    if (!pointers.delete(e.pointerId)) return;
    if (drag && drag.kind === 'pinch') {
      // The finger left on the photo goes on moving what shows.
      if (pointers.size === 1) {
        const [rest] = pointers.values();
        drag = panFrom(rest.x, rest.y);
      } else if (!pointers.size) drag = null;
      return;
    }
    if (pointers.size) return;
    if (drag && drag.kind === 'line') keep('line', state.at);
    else if (drag && drag.kind === 'pan' && !dragged && e.type === 'pointerup' && state.view === 'split') {
      // A click while zoomed in still puts the line there.
      lineTo(e.clientX);
      keep('line', state.at);
    }
    drag = null;
    stage.classList.remove('is-panning');
  }
  stage.addEventListener('pointerup', release);
  stage.addEventListener('pointercancel', release);
  stage.addEventListener('dblclick', (e) => {
    if (!overPhoto(e)) return;
    if (view.scale > 1) whole();
    else zoomTo(DOUBLE_CLICK_ZOOM, e.clientX, e.clientY);
  });
  // The wheel zooms at the pointer: forward in, back out to the whole photo, where it scrolls the page on as before.
  stage.addEventListener('wheel', (e) => {
    if (!e.target.closest('.rp-pane')) return;
    const next = wheeled(view, e);
    if (next === null) return;
    e.preventDefault();
    zoomTo(next, e.clientX, e.clientY);
  }, { passive: false });
  slider.addEventListener('input', () => slide(Number(slider.value)));
  slider.addEventListener('change', keepSlid);
  // The slider's own step is fine for dragging; its arrow keys move it a whole percent, 10 with Shift, and do not
  // choose another retake.
  slider.addEventListener('keydown', (e) => {
    const by = { ArrowLeft: -1, ArrowDown: -1, ArrowRight: 1, ArrowUp: 1 }[e.key];
    if (!by) return;
    e.preventDefault();
    slide(Math.round(slid()) + by * (e.shiftKey ? 10 : 1));
    keepSlid();
  });
  // The edges are found again at the photos' new size once the resizing stops, as each finding takes a moment. The
  // panes are watched too, as side by side halves them in a stage of the same size.
  const resized = new ResizeObserver(() => {
    applyView();
    if (state.view === 'split' || state.view === 'blend') placeField();
    clearTimeout(edgesTimer);
    edgesTimer = setTimeout(drawEdges, 150);
  });
  resized.observe(stage);
  panes.forEach((pane) => resized.observe(pane));
  for (const img of stage.querySelectorAll('img')) {
    img.addEventListener('load', () => {
      applyView();
      if (state.view === 'split' || state.view === 'blend') placeField();
      drawEdges();
    });
  }

  for (const row of picks) {
    row.addEventListener('click', (e) => {
      if (e.ctrlKey || e.metaKey || e.shiftKey || e.button !== 0) return;
      e.preventDefault();
      choose(Number(row.dataset.pick));
      draw();
    });
  }

  // Publish asks what shows, to crop to it, and accepts every accepted retake in the form it shows first.
  document.addEventListener('rephoto:ask-view', (e) => {
    const section = sections[state.retake - 1];
    const shown = shownForm(section);
    Object.assign(e.detail, {
      scale: view.scale, part: shownPart(), form: shown, box: JSON.parse(section.dataset.boxes || '{}')[shown] || null,
    });
  });
  document.addEventListener('rephoto:accepted', (e) => {
    for (const { key, form: accepted } of e.detail.accepted) {
      const section = sections.find((each) => each.dataset.key === key);
      if (section) section.dataset.accepted = accepted;
    }
    draw();
  });
  document.addEventListener('rephoto:form', (e) => form(e.detail.form));
  // Blink as a GIF asks what blinks: in Blink all the old photo and the included retakes, each retake with the old
  // photo's lines and its own; otherwise the old photo and the chosen retake, both with both's lines. Each picture as it
  // shows, with the line under it; the speed; the part the zoom shows; and the lines at a size, as the photos have
  // them. pending while Blink all's pictures are being made.
  document.addEventListener('rephoto:ask-blink', (e) => {
    const allView = state.view === 'all';
    const versions = allView ? sequence() : [0, state.retake];
    const pending = allView && !allOf(0);
    const forms = [...new Set(versions.slice(1).map((version) => shownForm(sections[version - 1])))];
    const part = shownPart();
    const speed = controls.querySelector(`[data-every="${state.every}"]`);
    Object.assign(e.detail, {
      pending: pending || lightBusy,
      lightPending: !pending && lightBusy,
      light: state.light,
      lightLabel: LIGHT_LABELS[state.light],
      versions,
      pictures: pending ? [] : versions.map((version, n) => {
        const figure = pictureOf(version);
        const caption = figure.querySelector('figcaption');
        const lead = caption.querySelector('strong')?.textContent.trim() ?? '';
        const rest = caption.textContent.trim().slice(lead.length).trim();
        const lines = allView ? (n ? [0, n] : [0]) : [0, 1];
        return { img: figure.querySelector('img'), colour: version ? 'retake' : 'old', lead, rest, lines };
      }),
      form: forms.join('-'),
      formLabel: forms.map((form) => FORM_LABELS[form]).join(', '),
      every: state.every,
      everyLabel: speed ? speed.textContent.trim() : `${state.every / 1000} s`,
      scale: view.scale,
      part,
      edges: state.edges,
      edgeColours: Object.values(EDGE_COLOURS),
      lines: (img, width, height, colour) => edgeLines(img, width, height, EDGE_COLOURS[colour], part),
    });
  });
  // Blink as a GIF chooses the retakes that blink (at least one), shown in Blink all, and the speed.
  document.addEventListener('rephoto:include', (e) => {
    const versions = e.detail.versions.filter((version) => version >= 1 && version <= count);
    if (!versions.length) return;
    state.included = new Set(versions);
    show('all', 0);
  });
  document.addEventListener('rephoto:every', (e) => {
    if (!speeds.includes(e.detail.every)) return;
    state.every = e.detail.every;
    keep('every', state.every);
    blink();
    draw();
  });
  document.addEventListener('rephoto:view', (e) => {
    if (state.view !== e.detail.view) show(e.detail.view);
  });

  const keys = {
    p: () => document.querySelector('[data-publish-open]')?.click(),
    g: () => document.querySelector('[data-gif-open]')?.click(),
    s: () => chooseView('side'),
    l: () => chooseView('split'),
    d: () => chooseView('blend'),
    o: () => chooseView('old'),
    n: () => chooseView('new'),
    b: () => chooseView('blink'),
    ...(count > 1 ? { 'shift+b': () => chooseView('all') } : {}),
    e: toggleEdges,
    a: nextForm,
    c: nextLight,
    ...(acceptButton ? { enter: accept } : {}),
    f: full,
    x: () => takeOff('not-a-match'),
    h: () => takeOff('dismiss'),
    u: () => undo.undo(),
    '+': () => zoomTo(view.scale * ZOOM_STEP),
    '=': () => zoomTo(view.scale * ZOOM_STEP),
    '-': () => zoomTo(view.scale / ZOOM_STEP),
    _: () => zoomTo(view.scale / ZOOM_STEP),
    0: whole,
    escape: whole,
    ...(count > 1 ? { arrowleft: () => step(-1), arrowright: () => step(1) } : {}),
  };
  document.addEventListener('keydown', (e) => {
    if (e.defaultPrevented || e.ctrlKey || e.metaKey || e.altKey || isTyping(e.target)) return;
    if (e.repeat) {
      // Space held repeats; the page must not scroll.
      if (e.key === ' ') e.preventDefault();
      return;
    }
    if (e.key === ' ') {
      e.preventDefault();
      spaceDown();
      return;
    }
    // Enter on a link or a button is theirs.
    if (e.key === 'Enter' && e.target.closest?.('a, button, summary, [role="button"]')) return;
    const key = e.key.toLowerCase();
    // Shift with an arrow moves around a zoomed photo.
    if (e.shiftKey && key.startsWith('arrow') && view.scale > 1) {
      e.preventDefault();
      pan(key);
      return;
    }
    // Esc at the whole photo is the browser's, which leaves full screen.
    if (key === 'escape' && view.scale === 1) return;
    const act = (e.shiftKey && keys[`shift+${key}`]) || keys[key];
    if (!act) return;
    e.preventDefault();
    act();
  });
  document.addEventListener('keyup', (e) => {
    if (e.key === ' ') spaceUp();
  });
  window.addEventListener('blur', spaceUp);

  draw();
}

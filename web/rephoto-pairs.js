// The list of rephoto pairs: Dismiss or Not a match for a row (by button, or H / X under pointer, or for picked rows)
// removes rows from the list immediately; U undoes the last action. On Dismissed / Not-a-match views, Back (or X)
// restores rows to the list.
import { isTyping } from './rephoto-dom.js';
import { arrived, post, said, undoLine } from './rephoto-not-a-match.js?v=3';

const line = undoLine();
arrived(line, () => location.pathname + location.search);

const table = document.querySelector('[data-rephoto-list]');
if (table) {
  const body = table.tBodies[0];
  // The mark that took this list's pairs off, on the lists of those off; none on the list itself.
  const { off } = table.dataset;
  const pickAll = table.querySelector('[data-pick-all]');
  const pickedCount = document.querySelector('[data-picked]');
  const actPicked = [...document.querySelectorAll('[data-act-picked]')];
  let lastPick = null;
  let pointer = null;
  let refreshing = null;

  const rows = () => [...body.rows];
  const box = (row) => row.querySelector('[data-pick]');
  const keysOf = (list) => list.flatMap((row) => row.dataset.keys.split(' '));

  function count() {
    const all = rows();
    const picked = all.filter((row) => box(row).checked).length;
    pickedCount.textContent = String(picked);
    for (const button of actPicked) button.disabled = !picked;
    pickAll.checked = picked > 0 && picked === all.length;
    pickAll.indeterminate = picked > 0 && picked < all.length;
    for (const row of all) row.classList.toggle('is-selected', box(row).checked);
  }

  // The counts above the list, read again from the page once he stops for a moment.
  function refresh() {
    clearTimeout(refreshing);
    refreshing = setTimeout(async () => {
      try {
        const response = await fetch(location.href);
        if (!response.ok) return;
        const page = new DOMParser().parseFromString(await response.text(), 'text/html');
        for (const selector of ['[data-rephoto-counts]', '[data-rephoto-filters]', '[data-rephoto-off-links]']) {
          const fresh = page.querySelector(selector);
          if (fresh) document.querySelector(selector)?.replaceWith(fresh);
        }
      } catch {
        // The counts stay as they were until the page is loaded again.
      }
    }, 500);
  }

  // Each row goes back before the row that followed it; the last taken off goes back first, so that row is there.
  function putBack(places) {
    for (const { row, next } of [...places].reverse()) body.insertBefore(row, next?.parentNode === body ? next : null);
    count();
    refresh();
  }

  // The rows leave at once, by kind: 'dismiss', 'not-a-match' or 'back'; if the server rejects it, they come back.
  // Undo takes them off again the way this list's were, or brings them back.
  async function act(list, kind) {
    if (!list.length) return;
    const places = list.map((row) => ({ row, next: row.nextElementSibling }));
    for (const row of list) {
      box(row).checked = false;
      row.remove();
    }
    count();
    const keys = keysOf(list);
    try {
      await post(line.urls[kind], keys);
    } catch (error) {
      putBack(places);
      line.fail(`Not saved, so the rows are back: ${error.message}`);
      return;
    }
    line.push({
      text: said(keys.length, kind),
      undo: async () => {
        await post(line.urls[kind === 'back' ? off : 'back'], keys);
        putBack(places);
      },
    });
    refresh();
  }

  body.addEventListener('click', (e) => {
    const button = e.target.closest('[data-act]');
    if (button) {
      act([button.closest('tr')], button.dataset.act);
      return;
    }
    const pick = e.target.closest('[data-pick]');
    if (!pick) return;
    // Shift and a click pick, or unpick, every row from the last box clicked to this one.
    const all = rows();
    const from = lastPick?.isConnected ? all.indexOf(lastPick.closest('tr')) : -1;
    if (e.shiftKey && from >= 0) {
      const to = all.indexOf(pick.closest('tr'));
      for (const row of all.slice(Math.min(from, to), Math.max(from, to) + 1)) box(row).checked = pick.checked;
    }
    lastPick = pick;
    count();
  });
  // Shift and a click would also select the text between.
  body.addEventListener('mousedown', (e) => {
    if (e.shiftKey && e.target.closest('[data-pick]')) e.preventDefault();
  });
  pickAll.addEventListener('change', () => {
    for (const row of rows()) box(row).checked = pickAll.checked;
    count();
  });
  for (const button of actPicked) {
    button.addEventListener('click', () => act(rows().filter((row) => box(row).checked), button.dataset.actPicked));
  }

  document.addEventListener('pointermove', (e) => { pointer = [e.clientX, e.clientY]; }, { passive: true });
  // The row under the pointer now: once a row leaves, the next one has moved up under it.
  function rowUnderPointer() {
    const row = pointer && document.elementFromPoint(...pointer)?.closest('tr');
    return row?.parentNode === body ? row : null;
  }

  document.addEventListener('keydown', (e) => {
    if (e.defaultPrevented || e.repeat || e.ctrlKey || e.metaKey || e.altKey || isTyping(e.target)) return;
    const key = e.key.toLowerCase();
    const kind = off ? key === 'x' && 'back' : { h: 'dismiss', x: 'not-a-match' }[key];
    if (!kind) return;
    const row = rowUnderPointer();
    if (!row) return;
    e.preventDefault();
    act([row], kind);
  });
  count();
}

document.addEventListener('keydown', (e) => {
  if (e.defaultPrevented || e.repeat || e.ctrlKey || e.metaKey || e.altKey || isTyping(e.target)) return;
  if (e.key.toLowerCase() !== 'u') return;
  e.preventDefault();
  line.undo();
});

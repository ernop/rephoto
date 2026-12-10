// Dismiss, Not a match and Back on the list on the rephoto pages: tell the server and show what was done in the
// toolbar, whose Undo (or U) reverses the last action.

function csrfToken() {
  const match = document.cookie.match(/(^|;\s*)csrftoken=([^;]+)/);
  return match ? decodeURIComponent(match[2]) : '';
}

// POST the fields, pairs of name and value; resolves to the server's JSON response.
export async function send(url, fields) {
  const response = await fetch(url, {
    method: 'POST',
    headers: { 'X-CSRFToken': csrfToken() },
    body: new URLSearchParams(fields),
  });
  if (!response.ok) throw new Error(`server answered ${response.status} ${response.statusText}`);
  return response.json();
}

// POST key=... for each key; resolves to the keys it changed.
export async function post(url, keys) {
  return (await send(url, keys.map((key) => ['key', key]))).done;
}

// What a mark did, by its kind: 'dismiss', 'not-a-match' or 'back'.
export function said(pairs, kind) {
  const count = `${pairs} pair${pairs === 1 ? '' : 's'}`;
  if (kind === 'dismiss') return `Dismissed: ${count} off the list, still a match.`;
  if (kind === 'not-a-match') return `Not a match: ${count} off the list.`;
  return `Back on the list: ${count}.`;
}

// The words, and what was done, the last first. Each push is { text, undo: async () => {} }.
export function undoLine() {
  const box = document.querySelector('[data-undo]');
  const text = box.querySelector('[data-undo-text]');
  const button = box.querySelector('[data-undo-button]');
  const done = [];

  function show(words, failed = false) {
    box.hidden = !words;
    text.textContent = words || '';
    box.classList.toggle('text-bad', failed);
    button.hidden = failed || !done.length;
  }

  async function undo() {
    const last = done.pop();
    if (!last) return;
    show(done.at(-1)?.text);
    try {
      await last.undo();
    } catch (error) {
      show(`Undo did not go through: ${error.message}`, true);
    }
  }

  // A click leaves no focus on the button, so a key afterwards goes to the page.
  button.addEventListener('mousedown', (e) => e.preventDefault());
  button.addEventListener('click', undo);
  return {
    urls: { 'not-a-match': box.dataset.notAMatchUrl, dismiss: box.dataset.dismissUrl, back: box.dataset.backUrl },
    push(entry) {
      done.push(entry);
      show(entry.text);
    },
    fail(words) {
      show(words, true);
    },
    undo,
  };
}

// Arriving from a pair's page that took it off the list (?removed=key,... and as=dismiss for Dismiss, else Not a
// match): the line says so, and its Undo brings the pairs back and opens where(keys).
export function arrived(line, where) {
  const query = new URLSearchParams(location.search);
  const keys = (query.get('removed') || '').split(',').filter((key) => /^[0-9a-f]{12}-[0-9a-f]{12}$/.test(key));
  if (!keys.length) return;
  const kind = query.get('as') === 'dismiss' ? 'dismiss' : 'not-a-match';
  query.delete('removed');
  query.delete('as');
  history.replaceState(null, '', location.pathname + (query.size ? `?${query}` : ''));
  line.push({
    text: said(keys.length, kind),
    undo: async () => {
      await post(line.urls.back, keys);
      location.replace(where(keys));
    },
  });
}

"""
Local viewer for the phone's New spots and their retakes over adb, http://rephoto.localhost, port PORT.

A New spot is a photo taken in the app from the map's + button. Its note lives in the phone's
Documents/Rephoto/base/, each retake's note in Documents/Rephoto/, and both photos in DCIM/Camera. Each page reads the
notes and the list of DCIM/Camera from the phone with adb, by cable or Wi-Fi, once. A photo comes from the phone when
the browser first asks for it, is checked against the SHA-256 its note gives, and the browser caches it, since a file's
name never gets other content. This computer stores only which pairs the user dismissed, marked not a match, or opened:
data/state.json.

The pages reuse the shared web scripts and styles from ../web/ (rephoto-pair.js, rephoto-pairs.js,
rephoto-not-a-match.js, rephoto.css) and wording helpers from ../python/rephoto_lib/rephoto_words.py, using the same
pair keys (the first 12 characters of the two SHA-256s). They show retakes as taken.

Run: py -3 -X utf8 -u server.py
"""
import hashlib
import html
import json
import re
import subprocess
import sys
import threading
from collections.abc import Callable
from dataclasses import dataclass
from datetime import datetime
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import NamedTuple
from urllib.parse import parse_qs, urlsplit

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO / 'python'))

from rephoto_lib.rephoto_words import (FLIP_SPEEDS, LINE_SCALE, captions, gap_text, later_text,  # noqa: E402
                                       time_of_day_text)

PORT = 8793
WEB = REPO / 'web'
STATIC = Path(__file__).resolve().parent / 'static'
WEB_STATIC_MAP = {
    'css/rephoto.css': 'rephoto.css',
    'js/gif-maker.js': 'gif-maker.js',
    'js/photo-zoom.js': 'photo-zoom.js',
    'js/rephoto-custom-math.js': 'rephoto-custom-math.js',
    'js/rephoto-dom.js': 'rephoto-dom.js',
    'js/rephoto-edges.js': 'rephoto-edges.js',
    'js/rephoto-light.js': 'rephoto-light.js',
    'js/rephoto-not-a-match.js': 'rephoto-not-a-match.js',
    'js/rephoto-pair.js': 'rephoto-pair.js',
    'js/rephoto-pairs.js': 'rephoto-pairs.js',
}
STATE = Path(__file__).resolve().parent / 'data' / 'state.json'
ADB = (Path.home() / 'AppData' / 'Local' / 'Android' / 'Sdk' / 'platform-tools' / 'adb.exe' if sys.platform == 'win32'
       else Path.home() / 'Android' / 'Sdk' / 'platform-tools' / 'adb')
ADB_TIMEOUT = 60
NOTES = '/sdcard/Documents/Rephoto'
CAMERA = '/sdcard/DCIM/Camera'
# Every note, each after a line naming it, then the names in DCIM/Camera. One awk reads every note (a separate
# process per note was 13x slower on large collections). awk names a file as it starts reading it; an empty
# one, which it never starts, is named from ARGV, so it still shows as an unreadable note.
SNAPSHOT = (f'cd {NOTES} || exit 1; set --; for note in base/*.json *.json; do [ -e "$note" ] && set -- "$@" "$note"; '
            'done; [ $# -eq 0 ] || awk \'BEGIN { i = 1 } FNR == 1 { while (ARGV[i] != FILENAME) '
            'printf "\\n@@ %s\\n", ARGV[i++]; printf "\\n@@ %s\\n", ARGV[i++] } { print } '
            'END { while (i < ARGC) printf "\\n@@ %s\\n", ARGV[i++] }\' "$@" || exit 1; '
            f'printf "\\n@@ camera\\n"; ls {CAMERA}')
PHONE_READS = 4  # photos read from the phone at once; the link is shared, and each read is an adb process
# A line of `adb devices -l`: name, state, and what else adb knows, the id last. By cable the name is the phone's serial
# number; by Wi-Fi it holds that number and can hold a space.
CONNECTION = re.compile(r'(adb-(.+)-\w+(?: \(\d+\))?\._adb-tls-connect\._tcp|\S+) +(.+?)( usb:\S+)?(?: \w+:.*)? '
                        r'transport_id:(\d+)')
SHA256 = re.compile(r'[0-9a-f]{64}')
KEY = re.compile(r'[0-9a-f]{12}-[0-9a-f]{12}')
PHOTO_NAME = re.compile(r'[\w.-]+\.(?i:jpe?g)', re.ASCII)
PAIR_PATH = re.compile(r'/pair/([0-9a-f]{12}-[0-9a-f]{12})/')
PHOTO_PATH = re.compile(r'/photo/([0-9a-f]{64})/([\w.-]+\.(?i:jpe?g))', re.ASCII)
# A mark that takes a pair off the list, the state's record of the pairs it took off, and their list's title and address.
OFF = {'dismiss': 'dismissed', 'not-a-match': 'not_a_match'}
OFF_TITLES = {'dismiss': 'Dismissed', 'not-a-match': 'Not a match'}
OFF_PATHS = {'dismiss': '/dismissed/', 'not-a-match': '/not-a-match/'}
LIST_TITLE = 'Rephoto pairs on the phone'
TYPES = {'.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.woff2': 'font/woff2',
         '.woff': 'font/woff', '.png': 'image/png', '.ico': 'image/x-icon', '.map': 'application/json'}
VIEWS = (('split', 'Split', 'L'), ('side', 'Side by side', 'S'), ('blend', 'Blend', 'D'), ('old', 'Old', 'O'),
         ('new', 'New', 'N'), ('blink', 'Blink', 'B'))
e = html.escape


class PhoneError(RuntimeError):
    """What keeps the pages from reading the phone, said so he can fix it."""


class StateError(RuntimeError):
    """data/state.json cannot be read."""


def adb(*args: str, phone: str | None) -> bytes:
    """What adb prints. phone is the name need_phone() gives; only adb's own list of devices goes without."""
    command = [str(ADB), *(['-s', phone] if phone else []), *args]
    try:
        result = subprocess.run(command, capture_output=True, timeout=ADB_TIMEOUT, check=False)
    except FileNotFoundError as exc:
        raise PhoneError(f'No adb at {ADB}: install Android platform-tools there.') from exc
    except subprocess.TimeoutExpired as exc:
        raise PhoneError(f"adb {args[0]} gave no full answer within {ADB_TIMEOUT} seconds. A phone that has just left "
                         "the Wi-Fi stays on adb's list for some time.") from exc
    if result.returncode != 0:
        said = (result.stderr or result.stdout).decode('utf-8', 'replace').strip()
        raise PhoneError(f'adb {" ".join(args[:2])} failed: {said}')
    return result.stdout


class Connection(NamedTuple):
    """A phone on the cable and on Wi-Fi has two, and adb takes them for two devices. The best one is the greatest."""
    ready: bool
    by_cable: bool  # not known on Windows, where adb does not say it
    id: int  # adb counts on: of two by Wi-Fi, the older one can be dead already
    phone: str
    name: str
    state: str

    def __str__(self) -> str:
        return f'{self.name}{" on the cable" if self.by_cable else ""}{"" if self.ready else f" ({self.state})"}'


def need_phone() -> str:
    """The name adb has for the phone: the one on the cable, else the only one. A phone that is not ready on the cable,
    such as one that has not allowed this computer there, can be so by Wi-Fi. Raises PhoneError, saying what to do,
    without such a phone. One charging on the cable can still be out of adb's reach: a loose plug, a cable or port that
    carries only power, or USB debugging off."""
    found = [CONNECTION.match(line) for line in adb('devices', '-l', phone=None).decode('utf-8').splitlines()]
    connections = [Connection(line[3] == 'device', bool(line[4]), int(line[5]), line[2] or line[1], line[1], line[3])
                   for line in found if line]
    phones = {each.phone for each in connections if each.by_cable} or {each.phone for each in connections}
    if not phones:
        raise PhoneError('Cannot reach the phone over USB or Wi-Fi. On the cable it may be charging all the same: '
                         'replug it or try another cable or port, with USB debugging on.')
    if len(phones) > 1:
        raise PhoneError(f'More than one phone or emulator is connected ({", ".join(map(str, connections))}): '
                         'leave only the phone.')
    best = max(each for each in connections if each.phone in phones)
    if best.ready:
        return best.name
    if best.state == 'unauthorized':
        raise PhoneError(f'The phone{" on the cable" if best.by_cable else ""} has not allowed this computer: unlock '
                         'it and tap Allow on "Allow USB debugging?".')
    raise PhoneError(f'The phone is connected but not ready ({best.state}): on the cable, unplug it and plug it back in.')


@dataclass(frozen=True, eq=False)
class Photo:
    name: str
    sha256: str
    taken: datetime
    note: dict

    @property
    def url(self) -> str:
        return f'/photo/{self.sha256}/{self.name}'


@dataclass(frozen=True, eq=False)
class Retake(Photo):
    old: str

    @property
    def key(self) -> str:
        return f'{self.old[:12]}-{self.sha256[:12]}'


@dataclass(frozen=True)
class Series:
    """A New spot and its retakes on a list, the earliest first."""
    spot: Photo
    retakes: list[Retake]

    @property
    def latest(self) -> Retake:
        return self.retakes[-1]

    @property
    def keys(self) -> list[str]:
        return [retake.key for retake in self.retakes]


@dataclass(frozen=True)
class Snapshot:
    """What the phone holds: its New spots by SHA-256; their retakes, the earliest first; how many retakes are of
    external library photos; the names in DCIM/Camera; and each note that could not be read."""
    spots: dict[str, Photo]
    retakes: list[Retake]
    others: int
    camera: frozenset[str]
    problems: list[str]

    def series(self, keep: Callable[[Retake], bool]) -> list[Series]:
        """Each New spot with its retakes that keep() takes, the one retaken last first."""
        by_spot: dict[str, list[Retake]] = {}
        for retake in self.retakes:
            if keep(retake):
                by_spot.setdefault(retake.old, []).append(retake)
        found = [Series(self.spots[sha], retakes) for sha, retakes in by_spot.items()]
        return sorted(found, key=lambda each: each.latest.taken, reverse=True)

    def missing(self, photos: list[Photo]) -> list[str]:
        return [f"{photo.name} is not in the phone's DCIM/Camera, so it cannot show."
                for photo in photos if photo.name not in self.camera]


def _text(note: dict, field: str, pattern: re.Pattern, what: str) -> str:
    value = note.get(field)
    if not isinstance(value, str) or not pattern.fullmatch(value):
        raise ValueError(f'its "{field}" is not {what}: {value!r}')
    return value


def _taken(note: dict) -> datetime:
    taken = datetime.fromisoformat(str(note.get('taken')))
    if taken.tzinfo is None:
        raise ValueError(f'its "taken" has no offset from UTC: {note.get("taken")!r}')
    return taken


def parse_snapshot(text: str) -> Snapshot:
    spots: dict[str, Photo] = {}
    retake_notes: list[tuple[str, dict]] = []
    camera: frozenset[str] = frozenset()
    problems: list[str] = []
    for chunk in text.replace('\r\n', '\n').split('\n@@ ')[1:]:
        name, _, body = chunk.partition('\n')
        if name == 'camera':
            camera = frozenset(line.strip() for line in body.splitlines() if line.strip())
            continue
        try:
            note = json.loads(body)
            if not isinstance(note, dict):
                raise ValueError('it is not a JSON object')
            if name.startswith('base/'):
                spot = Photo(_text(note, 'photo', PHOTO_NAME, 'a photo name'),
                             _text(note, 'sha256', SHA256, 'a SHA-256'), _taken(note), note)
                spots[spot.sha256] = spot
            else:
                retake_notes.append((name, note))
        except ValueError as exc:
            problems.append(f'The note {name} cannot be read: {exc}.')
    retakes, others = [], 0
    for name, note in retake_notes:
        if note.get('old') not in spots:
            others += 1
            continue
        try:
            retakes.append(Retake(_text(note, 'retake', PHOTO_NAME, 'a photo name'),
                                  _text(note, 'sha256', SHA256, 'a SHA-256'), _taken(note), note, note['old']))
        except ValueError as exc:
            problems.append(f'The note {name} cannot be read: {exc}.')
    return Snapshot(spots, sorted(retakes, key=lambda retake: retake.taken), others, camera, problems)


def read_phone() -> Snapshot:
    return parse_snapshot(adb('shell', SNAPSHOT, phone=need_phone()).decode('utf-8'))


def read_photo(name: str) -> bytes:
    return adb('exec-out', 'cat', f'{CAMERA}/{name}', phone=need_phone())


class State:
    """Which pairs he took off the list here, by mark, and which he has opened, each with when: data/state.json."""

    NAMES = ('dismissed', 'not_a_match', 'seen')

    def __init__(self, path: Path):
        self.path = path
        self.lock = threading.Lock()

    def read(self) -> dict[str, dict[str, str]]:
        if not self.path.exists():
            return {name: {} for name in self.NAMES}
        try:
            state = json.loads(self.path.read_text(encoding='utf-8'))
        except ValueError as exc:
            raise StateError(f'{self.path} is not JSON ({exc}): mend it or delete it.') from exc
        if not isinstance(state, dict) or any(not isinstance(state.get(name), dict) for name in self.NAMES):
            raise StateError(f'{self.path} is not a record of {", ".join(self.NAMES)}: mend it or delete it.')
        return state

    def _change(self, edit: Callable[[dict], list[str]]) -> list[str]:
        with self.lock:
            state = self.read()
            done = edit(state)
            if done:
                self.path.parent.mkdir(parents=True, exist_ok=True)
                part = self.path.with_name(self.path.name + '.part')
                part.write_text(json.dumps(state, indent=1, sort_keys=True), encoding='utf-8')
                part.replace(self.path)
            return done

    @staticmethod
    def off(state: dict, key: str) -> str | None:
        """The mark that took the pair off the list, or None while it is on it."""
        return next((mark for mark, name in OFF.items() if key in state[name]), None)

    def take_off(self, keys: list[str], mark: str) -> list[str]:
        def edit(state):
            done = [key for key in dict.fromkeys(keys) if self.off(state, key) is None]
            for key in done:
                state[OFF[mark]][key] = _now()
            return done
        return self._change(edit)

    def back(self, keys: list[str]) -> list[str]:
        def edit(state):
            done = [key for key in dict.fromkeys(keys) if self.off(state, key) is not None]
            for key in done:
                for name in OFF.values():
                    state[name].pop(key, None)
            return done
        return self._change(edit)

    def mark_seen(self, keys: list[str]) -> None:
        def edit(state):
            done = [key for key in keys if key not in state['seen']]
            for key in done:
                state['seen'][key] = _now()
            return done
        self._change(edit)


def _now() -> str:
    return datetime.now().astimezone().isoformat(timespec='seconds')


class App:
    """The pages' state and their way to the phone, which tests replace."""

    def __init__(self, state: State, phone: Callable[[], Snapshot] = read_phone,
                 photo: Callable[[str], bytes] = read_photo):
        self.state = state
        self.phone = phone
        self.photo = photo
        self.reads = threading.BoundedSemaphore(PHONE_READS)
        self.last: Snapshot | None = None

    def snapshot(self) -> Snapshot:
        self.last = self.phone()
        return self.last

    def pair_keys(self) -> set[str]:
        """The pairs on the phone when a page last looked, which a mark from that page names."""
        return {retake.key for retake in (self.last or self.snapshot()).retakes}

    def read_photo(self, name: str) -> bytes:
        with self.reads:
            return self.photo(name)


# Pages


def page(title: str, body: str, scripts: str = '') -> str:
    return f'''<!DOCTYPE html>
<html lang="en" data-bs-theme="light">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>{e(title)}</title>
    <link rel="icon" href="/static/icons/rephoto.svg" type="image/svg+xml">
    <link href="/static/vendor/bootstrap-5.3.3/bootstrap.min.css" rel="stylesheet">
    <link href="/static/vendor/bootstrap-icons-1.11.3/bootstrap-icons.min.css" rel="stylesheet">
    <link href="/static/vendor/fonts/fonts.css" rel="stylesheet">
    <link rel="stylesheet" href="/static/css/tokens.css">
    <link rel="stylesheet" href="/static/css/base.css">
    <link rel="stylesheet" href="/static/css/components.css">
    <link rel="stylesheet" href="/static/css/catalog.css">
    <script src="/static/js/tokens.js"></script>
    <link rel="stylesheet" href="/static/css/rephoto.css">
</head>
<body>
    <header class="rephoto-header">
        <div class="container-fluid d-flex align-items-center justify-content-between">
            <a class="rephoto-brand" href="/">Rephoto, from the phone</a>
        </div>
    </header>
    <main class="container-fluid px-4 py-4">
{body}
    </main>
    <script src="/static/js/split-resize.js"></script>
    {scripts}
</body>
</html>
'''


def messages(lines: list[str]) -> str:
    if not lines:
        return ''
    shown = ''.join(f'<div class="page-message is-error">{e(line)}</div>' for line in lines)
    return f'<div class="page-messages" role="status">{shown}</div>'


def error_page(title: str, said: str) -> str:
    return page(title, f'<div class="page-head"><h1>{e(title)}</h1></div>{messages([said])}'
                       f'<p><a class="btn btn-sm btn-outline-secondary" href="/">{LIST_TITLE}</a></p>')


UNDO = ('<span class="rp-undo" role="status" data-undo data-not-a-match-url="/mark/not-a-match" '
        'data-dismiss-url="/mark/dismiss" data-back-url="/mark/back" hidden><span data-undo-text></span>'
        '<button type="button" class="btn btn-sm btn-outline-secondary" data-undo-button aria-keyshortcuts="U">'
        'Undo <kbd>U</kbd></button></span>')


def _clock(moment: datetime, form: str = '%Y-%m-%d %H:%M') -> str:
    return moment.strftime(form)


def _count(count: int, word: str) -> str:
    return f'<strong>{count:,}</strong> {word}{"" if count == 1 else "s"}'


def list_page(snapshot: Snapshot, state: dict, off: str | None = None) -> str:
    """The New spots with retakes, the one retaken last first; with off, the pairs that mark took off the list."""
    series = snapshot.series(lambda retake: State.off(state, retake.key) == off)
    pairs = sum(len(each.retakes) for each in series)
    new = 0 if off else sum(key not in state['seen'] for each in series for key in each.keys)
    counts = f'{_count(pairs, "pair")} of {_count(len(series), "New spot")}'
    if new:
        counts += f', <strong>{new:,}</strong> new'
    off_links = ''
    for mark in OFF:
        total = sum(State.off(state, retake.key) == mark for retake in snapshot.retakes)
        shown = '' if total else ' hidden'
        off_links += (f'<a class="btn btn-sm btn-outline-secondary" href="{OFF_PATHS[mark]}"{shown}>'
                      f'{OFF_TITLES[mark]} <strong>{total:,}</strong></a>')
    title = OFF_TITLES[off] if off else LIST_TITLE
    if off:
        crumbs = (f'<nav aria-label="breadcrumb"><ol class="breadcrumb"><li class="breadcrumb-item">'
                  f'<a href="/">{LIST_TITLE}</a></li><li class="breadcrumb-item active" aria-current="page">'
                  f'{title}</li></ol></nav>')
        elsewhere = ''
        acts = ('<button type="button" class="btn btn-sm btn-outline-secondary" data-act-picked="back" disabled>'
                'Back on the list</button>')
        list_marks = f' data-off="{off}"'
    else:
        crumbs = ''
        retaken = {retake.old for retake in snapshot.retakes}
        waiting = sum(sha not in retaken for sha in snapshot.spots)
        elsewhere = (f'<span class="metric-inline">{_count(waiting, "New spot")} with no retake yet</span>'
                     f'<span class="metric-inline">{_count(snapshot.others, "retake")} of archived library photos</span>')
        acts = ('<button type="button" class="btn btn-sm btn-outline-secondary" data-act-picked="dismiss" disabled>'
                'Dismiss</button><button type="button" class="btn btn-sm btn-outline-danger" '
                'data-act-picked="not-a-match" disabled>Not a match</button>')
        list_marks = ''
    picked = f'{acts}<span class="metric-inline"><strong data-picked>0</strong> picked</span>' if series else ''
    missing = [line for each in series for line in snapshot.missing([each.spot, each.latest])]
    if series:
        rows = ''.join(_row(each, state, off) for each in series)
        table = f'''<div class="table-scroll">
    <table class="data-table rp-list" data-sort-table="rephoto-local-{off or 'list'}" data-rephoto-list{list_marks}>
        <thead><tr>
            <th class="rp-pick"><input type="checkbox" class="form-check-input" data-pick-all aria-label="Pick every row shown"></th>
            <th>New spot, latest retake</th>
            <th></th>
            <th class="num" data-sort="num" data-sort-default="descending">Latest retake</th>
            <th data-sort="num">New</th>
            <th class="num" data-sort="num">New spot</th>
            <th class="num" data-sort="num">Retakes</th>
            <th class="fill" data-sort="num">Later</th>
        </tr></thead>
        <tbody>{rows}
        </tbody>
    </table>
</div>
<script src="/static/js/sortable-table.js"></script>'''
    elif off:
        table = '<div class="card"><div class="empty-state">None: every pair is on the list.</div></div>'
    else:
        table = ('<div class="card"><div class="empty-state">No retake of a New spot is on the phone and on the list. '
                 "Take a New spot with the map's +, retake it, and it is here.</div></div>")
    body = f'''{crumbs}
<div class="page-head">
    <h1>{title}</h1>
    <span class="metric-inline" data-rephoto-counts>{counts}</span>
    {elsewhere}
    <div class="page-head-actions">
        <span class="rp-off-links" data-rephoto-off-links>{off_links}</span>
    </div>
</div>
{messages(snapshot.problems + missing)}
<div class="toolbar">
    {picked}
    {UNDO}
</div>
{table}'''
    return page(title, body, '<script type="module" src="/static/js/rephoto-pairs.js"></script>')


def _row(series: Series, state: dict, off: str | None) -> str:
    spot, latest = series.spot, series.latest
    count = len(series.retakes)
    all_of = f', all {count}' if count > 1 else ''
    link = f'/pair/{latest.key}/'
    thumbs = (f'<img src="{e(spot.url)}" alt="The New spot" loading="lazy">'
              f'<img src="{e(latest.url)}" alt="The latest retake" loading="lazy">')
    when = _clock(latest.taken)
    if off:
        acts = (f'<button type="button" class="btn btn-sm btn-outline-secondary" data-act="back">'
                f'Back on the list{all_of}</button>')
        new = 0
    else:
        thumbs = f'<a href="{link}">{thumbs}</a>'
        when = f'<a href="{link}">{when}</a>'
        acts = (f'<button type="button" class="btn btn-sm btn-outline-secondary" data-act="dismiss">Dismiss{all_of}'
                f'</button><button type="button" class="btn btn-sm btn-outline-danger" data-act="not-a-match">'
                f'Not a match{all_of}</button>')
        new = sum(key not in state['seen'] for key in series.keys)
    badge = f'<span class="badge badge-info">{new} new</span>' if new else ''
    later_seconds = round((latest.taken - spot.taken).total_seconds())
    return f'''
            <tr data-keys="{' '.join(series.keys)}">
                <td class="rp-pick"><input type="checkbox" class="form-check-input" data-pick aria-label="Pick the New spot of {_clock(spot.taken)}"></td>
                <td class="rp-thumbs">{thumbs}</td>
                <td class="rp-acts">{acts}</td>
                <td class="num" data-sort-value="{latest.taken.timestamp():.0f}">{when}</td>
                <td data-sort-value="{new}">{badge}</td>
                <td class="num" data-sort-value="{spot.taken.timestamp():.0f}">{_clock(spot.taken)}</td>
                <td class="num">{count}</td>
                <td class="fill" data-sort-value="{later_seconds}">{e(later_text(spot.taken, latest.taken))}</td>
            </tr>'''


def _degrees(value) -> str:
    return f'{value:.0f}°' if isinstance(value, (int, float)) else ''


def _zoom(value) -> str:
    return f'{value:.2f}×' if isinstance(value, (int, float)) else ''


FACT_CELLS = {'num': 'class="value num"', 'text': 'class="value"'}


def _facts(rows: list[tuple[str, str, str]]) -> str:
    """A facts table of (label, value, kind), leaving out what the note did not say. A kind of 'num' or 'text' shows
    the value large; 'file' cuts a long name short on its one line, whole in its title."""
    cells = ''
    for label, value, kind in rows:
        if value:
            cell = f'class="truncate" title="{e(value)}"' if kind == 'file' else FACT_CELLS[kind]
            cells += f'<tr><th>{label}</th><td {cell}>{e(value)}</td></tr>'
    return f'<table class="facts">{cells}</table>'


def _scale() -> str:
    marks = []
    for at, number in LINE_SCALE:
        minor = ' class="is-minor"' if number is None else ''
        marks.append(f'<span{minor} style="--at: {at}">{"" if number is None else number}</span>')
    return ''.join(marks)


def pair_page(series: Series, key: str, new_keys: set[str], missing: list[str]) -> str:
    """One New spot and its retakes on the list, the one of key chosen: rephoto-pair.js's page, its photos as taken."""
    spot, retakes = series.spot, series.retakes
    count = len(retakes)
    at = series.keys.index(key)
    chosen = retakes[at]
    views = ''.join(f'<button type="button" class="nav-control" data-view="{view}" '
                    f'aria-pressed="{"true" if view == "split" else "false"}" aria-keyshortcuts="{letter}">'
                    f'{label} <kbd>{letter}</kbd></button>' for view, label, letter in VIEWS)
    speeds = ''.join(f'<button type="button" class="nav-control" data-every="{every}" aria-pressed="false">'
                     f'{e(label)}</button>' for every, label in FLIP_SPEEDS)
    steps = ''
    place = ''
    table = ''
    if count > 1:
        views += ('<button type="button" class="nav-control" data-view="all" aria-pressed="false" '
                  'aria-keyshortcuts="Shift+B">Blink all <kbd>Shift+B</kbd></button>')
        steps = ('<div class="nav-control-group" role="group" aria-label="Choose the retake">'
                 '<button type="button" class="nav-control" data-step="-1" aria-keyshortcuts="ArrowLeft">Earlier '
                 '<kbd>←</kbd></button><button type="button" class="nav-control" data-step="1" '
                 'aria-keyshortcuts="ArrowRight">Later <kbd>→</kbd></button></div>')
        place = (f'<span class="metric-inline">retake <strong data-place>{at + 1}</strong> of '
                 f'<strong>{count}</strong></span>')
        rows = ''
        for n, retake in enumerate(retakes, 1):
            selected = ' class="is-selected"' if n - 1 == at else ''
            badge = '<span class="badge badge-info">New</span> ' if retake.key in new_keys else ''
            rows += (f'<tr data-pick="{n}"{selected}><td class="num">{badge}<a href="/pair/{retake.key}/">'
                     f'{_clock(retake.taken, "%Y-%m-%d %H:%M:%S")}</a></td>'
                     f'<td class="num">{e(gap_text(spot.taken, retake.taken))}</td></tr>')
        table = ('<h3>Retakes</h3><table class="data-table is-dense"><thead><tr><th class="num">Taken</th>'
                 f'<th class="num">Later</th></tr></thead><tbody>{rows}</tbody></table>')
    figures = (f'<figure class="rp-shot" data-version="0" data-shot="old"><div class="rp-pane">'
               f'<img src="{e(spot.url)}" alt="The New spot"></div><figcaption><strong>Old</strong> '
               f'<span data-old-caption>{e(captions(spot.taken, chosen.taken)[0])}</span></figcaption></figure>')
    sections = ''
    for n, retake in enumerate(retakes, 1):
        behind = '' if n - 1 == at else ' is-behind'
        hidden = '' if n - 1 == at else ' hidden'
        old_caption, retake_caption = captions(spot.taken, retake.taken)
        figures += (f'<figure class="rp-shot is-retake{behind}" data-version="{n}" data-shot="taken">'
                    f'<div class="rp-pane"><img src="{e(retake.url)}" alt="The retake of {_clock(retake.taken)} as '
                    f'taken"></div><figcaption><strong>{e(gap_text(spot.taken, retake.taken))} later</strong> '
                    f'{e(retake_caption)}</figcaption></figure>')
        facts = _facts([('Taken', _clock(retake.taken, '%a %Y-%m-%d %H:%M:%S'), 'num'),
                        ('Time of day', time_of_day_text(spot.taken, retake.taken), 'text'),
                        ('Zoom', _zoom(retake.note.get('zoom')), 'num'),
                        ('Facing', _degrees(retake.note.get('heading')), 'num'),
                        ('File', retake.name, 'file')])
        sections += (f'<section data-retake="{n}" data-key="{retake.key}" data-url="/pair/{retake.key}/" '
                     f'data-taken="{_clock(retake.taken, "%Y-%m-%d %H:%M:%S")}" data-forms="taken" data-best="taken" '
                     f'data-later="{e(later_text(spot.taken, retake.taken))}" data-old-caption="{e(old_caption)}"'
                     f'{hidden}><h3>Retake</h3>{facts}</section>')
    accuracy = spot.note.get('accuracy')
    spot_facts = _facts([('Taken', _clock(spot.taken, '%a %Y-%m-%d %H:%M:%S'), 'num'),
                         ('Zoom', _zoom(spot.note.get('zoom')), 'num'),
                         ('Facing', _degrees(spot.note.get('heading')), 'num'),
                         ('GPS within', f'{accuracy:.1f} m' if isinstance(accuracy, (int, float)) else '', 'num'),
                         ('File', spot.name, 'file')])
    body = f'''<nav aria-label="breadcrumb">
    <ol class="breadcrumb">
        <li class="breadcrumb-item"><a href="/">{LIST_TITLE}</a></li>
        <li class="breadcrumb-item active" aria-current="page">{e(spot.name)}</li>
    </ol>
</nav>
<div class="page-head">
    <h1>Rephoto pair</h1>
    <span class="metric-inline" data-later-line><strong data-later>{e(later_text(spot.taken, chosen.taken))}</strong> later</span>
    {place}
</div>
{messages(missing)}
<div class="toolbar" data-rephoto-controls>
    <div class="nav-control-group" role="group" aria-label="Show; the one shown, pressed again, goes back to Split">{views}</div>
    <strong>Every</strong>
    <div class="nav-control-group" role="group" aria-label="Flip every, for Blink and for Space held">{speeds}</div>
    <button type="button" class="nav-control" data-edges-switch aria-pressed="false" aria-keyshortcuts="E" title="The New spot's edges in magenta and the retake's in green, white where they meet">Edges <kbd>E</kbd></button>
    <strong>Zoom</strong>
    <div class="nav-control-group" role="group" aria-label="Zoom: every photo the same; the wheel, a pinch or a double-click, and a drag moves around">
        <button type="button" class="nav-control" data-zoom="out" aria-label="Zoom out" aria-keyshortcuts="-" title="Zoom out (−)">−</button>
        <output class="nav-control rp-zoom-level" data-zoom-level aria-live="polite">1.0×</output>
        <button type="button" class="nav-control" data-zoom="in" aria-label="Zoom in" aria-keyshortcuts="+" title="Zoom in (+)">+</button>
        <button type="button" class="nav-control" data-zoom="whole" aria-keyshortcuts="0" title="The whole photo (0 or Esc)" disabled>Whole <kbd>0</kbd></button>
    </div>
    <strong>Light</strong>
    <div class="nav-control-group" role="group" aria-label="Light: how the photos are lit, for comparison only">
        <button type="button" class="nav-control" data-light="original" aria-pressed="true" aria-keyshortcuts="C" title="Each photo with its own colour and brightness as saved">Original <kbd>C</kbd></button>
        <button type="button" class="nav-control" data-light="even" aria-pressed="false" aria-keyshortcuts="C" title="Match the compared photos to each other's midpoint in brightness and colour">Even</button>
        <button type="button" class="nav-control" data-light="standard" aria-pressed="false" aria-keyshortcuts="C" title="Bring each photo on its own to neutral daylight white balance, midtone brightness and gentle local contrast">Standard</button>
    </div>
    {steps}
    <div class="toolbar-end">
        {UNDO}
        <button type="button" class="btn btn-sm btn-outline-secondary" data-dismiss aria-keyshortcuts="H" title="A match you are done with for now: off the list, still a match">Dismiss <kbd>H</kbd></button>
        <button type="button" class="btn btn-sm btn-outline-danger" data-not-a-match data-list="/" aria-keyshortcuts="X" title="Not of the New spot's place at all">Not a match <kbd>X</kbd></button>
        <button type="button" class="nav-control" data-full aria-keyshortcuts="F">Full screen <kbd>F</kbd></button>
    </div>
</div>

<div class="split is-side-end is-resizable is-fill rp-split" data-split="rephoto-pair" data-split-initial="78" data-split-min="40" data-split-max="90">
    <div class="rp-stage is-split" data-rephoto-stage>
        {figures}
        <canvas class="rp-edges" data-edges hidden aria-hidden="true"></canvas>
        <div class="rp-line" data-line hidden></div>
        <div class="range-field rp-line-field" data-line-field hidden>
            <div class="rp-line-head">
                <span class="truncate" data-line-old></span>
                <span><strong data-line-label hidden>Old photo</strong> <output class="range-value" for="rp-line-at" data-line-value>50%</output></span>
                <span class="truncate" data-line-new></span>
            </div>
            <input type="range" class="form-range" id="rp-line-at" min="0" max="100" step="0.1" value="50" aria-label="The line, in percent of the photo's width from its left edge: the New spot left of it, the retake right" data-blend-label="The New spot's strength over the retake, in percent: 0 shows the retake alone, 100 the New spot alone">
            <div class="range-scale is-placed" aria-hidden="true">{_scale()}</div>
        </div>
    </div>

    <div class="split-handle" aria-label="Photos width"></div>

    <div class="rp-panel">
        {table}
        {sections}
        <h3>New spot</h3>
        {spot_facts}
    </div>
</div>'''
    return page(f'Rephoto pair {spot.taken:%Y-%m-%d}', body,
                '<script type="module" src="/static/js/rephoto-pair.js"></script>')


# The server


class Pages(BaseHTTPRequestHandler):
    app: App  # set on the class make_server() makes
    protocol_version = 'HTTP/1.1'
    timeout = 60  # an idle kept-alive connection gives back its thread

    def do_GET(self):
        path = urlsplit(self.path).path
        try:
            if path == '/':
                self._html(list_page(self.app.snapshot(), self.app.state.read()))
            elif path in OFF_PATHS.values():
                mark = next(mark for mark, at in OFF_PATHS.items() if at == path)
                self._html(list_page(self.app.snapshot(), self.app.state.read(), mark))
            elif match := PAIR_PATH.fullmatch(path):
                self._pair(match.group(1))
            elif match := PHOTO_PATH.fullmatch(path):
                self._photo(match.group(1), match.group(2))
            elif path.startswith('/static/'):
                self._static(path.removeprefix('/static/'))
            else:
                self._html(error_page('Not here', f'No page at {path}.'), HTTPStatus.NOT_FOUND)
        except PhoneError as exc:
            self._html(error_page('Cannot read the phone', str(exc)), HTTPStatus.SERVICE_UNAVAILABLE)
        except StateError as exc:
            self._html(error_page('Cannot read what was marked here', str(exc)), HTTPStatus.INTERNAL_SERVER_ERROR)

    def do_POST(self):
        # Read before any answer: on a kept-alive connection an unread body would be taken for the next request.
        body = self.rfile.read(int(self.headers.get('Content-Length') or 0)).decode('utf-8')
        path = urlsplit(self.path).path
        mark = path.removeprefix('/mark/')
        if not path.startswith('/mark/') or mark not in (*OFF, 'back'):
            self._json({'error': f'No mark at {path}.'}, HTTPStatus.NOT_FOUND)
            return
        keys = [key for key in parse_qs(body).get('key', []) if KEY.fullmatch(key)]
        try:
            if mark == 'back':
                done = self.app.state.back(keys)
            else:
                known = self.app.pair_keys()
                done = self.app.state.take_off([key for key in keys if key in known], mark)
        except PhoneError as exc:
            self._json({'error': str(exc)}, HTTPStatus.SERVICE_UNAVAILABLE)
            return
        except StateError as exc:
            self._json({'error': str(exc)}, HTTPStatus.INTERNAL_SERVER_ERROR)
            return
        self._json({'done': done})

    def _pair(self, key: str):
        snapshot = self.app.snapshot()
        state = self.app.state.read()
        on_list = snapshot.series(lambda retake: State.off(state, retake.key) is None)
        series = next((each for each in on_list if key in each.keys), None)
        if series is None:
            said = ('That pair is off the list here: see Dismissed or Not a match on the list.'
                    if State.off(state, key) else 'The phone has no such pair.')
            self._html(error_page('No such pair on the list', said), HTTPStatus.NOT_FOUND)
            return
        new_keys = {each for each in series.keys if each not in state['seen']}
        self.app.state.mark_seen(series.keys)
        self._html(pair_page(series, key, new_keys, snapshot.missing([series.spot, *series.retakes])))

    def _photo(self, sha256: str, name: str):
        if self.headers.get('If-None-Match') == f'"{sha256}"':
            self.send_response(HTTPStatus.NOT_MODIFIED)
            self.send_header('ETag', f'"{sha256}"')
            self.end_headers()
            return
        data = self.app.read_photo(name)
        if hashlib.sha256(data).hexdigest() != sha256:
            self._text(f'{name} on the phone is not the photo its note names: its SHA-256 differs.',
                       HTTPStatus.BAD_GATEWAY)
            return
        self.send_response(HTTPStatus.OK)
        self.send_header('Content-Type', 'image/jpeg')
        self.send_header('Content-Length', str(len(data)))
        self.send_header('Cache-Control', 'private, max-age=31536000, immutable')
        self.send_header('ETag', f'"{sha256}"')
        self.end_headers()
        self.wfile.write(data)

    def _static(self, relative: str):
        web_name = WEB_STATIC_MAP.get(relative)
        if web_name is not None:
            path = (WEB / web_name).resolve()
            root = WEB.resolve()
        else:
            path = (STATIC / relative).resolve()
            root = STATIC.resolve()
        if not path.is_relative_to(root) or not path.is_file() or path.suffix not in TYPES:
            self._text(f'No file static/{relative}.', HTTPStatus.NOT_FOUND)
            return
        self._send(path.read_bytes(), TYPES[path.suffix], HTTPStatus.OK, 'no-cache')

    def _send(self, body: bytes, content_type: str, status: HTTPStatus, cache: str = 'no-store'):
        self.send_response(status)
        self.send_header('Content-Type', content_type)
        self.send_header('Content-Length', str(len(body)))
        self.send_header('Cache-Control', cache)
        self.end_headers()
        self.wfile.write(body)

    def _html(self, text: str, status: HTTPStatus = HTTPStatus.OK):
        self._send(text.encode('utf-8'), 'text/html; charset=utf-8', status)

    def _json(self, value: dict, status: HTTPStatus = HTTPStatus.OK):
        self._send(json.dumps(value).encode('utf-8'), 'application/json', status)

    def _text(self, text: str, status: HTTPStatus):
        self._send(text.encode('utf-8'), 'text/plain; charset=utf-8', status)

    def log_request(self, code='-', size='-'):
        if isinstance(code, int) and code >= 400:
            super().log_request(code, size)


class Server(ThreadingHTTPServer):
    # On Windows, SO_REUSEADDR lets a second server.py listen on the port beside the first, and either may answer;
    # without it the second one's bind fails.
    allow_reuse_address = sys.platform != 'win32'

    def handle_error(self, request, client_address):
        # The browser hung up, as it does when it leaves a page or closes a connection it kept open: nothing failed.
        if isinstance(sys.exc_info()[1], (ConnectionResetError, ConnectionAbortedError, BrokenPipeError)):
            return
        super().handle_error(request, client_address)


def make_server(app: App, port: int = PORT) -> Server:
    return Server(('127.0.0.1', port), type('BoundPages', (Pages,), {'app': app}))


def main() -> None:
    server = make_server(App(State(STATE)))
    print(f'Rephoto, from the phone: http://127.0.0.1:{PORT}/ (http://rephoto.localhost)', flush=True)
    server.serve_forever()


if __name__ == '__main__':
    main()

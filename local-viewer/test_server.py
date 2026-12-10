"""
Tests of the phone's pairs on a laptop (server.py), with a made-up phone. From this folder:
py -3 -X utf8 -m unittest -v test_server
"""
import hashlib
import http.client
import json
import re
import tempfile
import threading
import unittest
from pathlib import Path
from unittest import mock
from urllib.parse import urlencode

import server

PHOTOS = {name: name.encode() * 50 for name in ('PXL_spot.jpg', 'PXL_first.jpg', 'PXL_second.jpg', 'PXL_other.jpg')}
SHA = {name: hashlib.sha256(data).hexdigest() for name, data in PHOTOS.items()}
SPOT = SHA['PXL_spot.jpg']
FIRST = f"{SPOT[:12]}-{SHA['PXL_first.jpg'][:12]}"
SECOND = f"{SPOT[:12]}-{SHA['PXL_second.jpg'][:12]}"


def note(**fields) -> str:
    return json.dumps(fields)


# As the phone answers SNAPSHOT: each note after a line naming it, a New spot's under base/, then DCIM/Camera's names.
PHONE = '\n'.join([
    '',
    '@@ base/20261115-100000.json',
    note(photo='PXL_spot.jpg', sha256=SPOT, taken='2026-11-15T10:00:00-08:00', zoom=1.0, heading=90.4, accuracy=4.2),
    '@@ base/20261115-100500.json',
    '{"photo": ',
    '@@ 20261115-103000.json',
    note(retake='PXL_second.jpg', sha256=SHA['PXL_second.jpg'], old=SPOT, taken='2026-11-15T10:30:00-08:00',
         zoom=1.0, heading=91.0),
    '@@ 20261115-101500.json',
    note(retake='PXL_first.jpg', sha256=SHA['PXL_first.jpg'], old=SPOT, taken='2026-11-15T10:15:00-08:00'),
    '@@ 20261115-090000.json',
    note(retake='PXL_other.jpg', sha256=SHA['PXL_other.jpg'], old='f' * 64, taken='2026-11-15T09:00:00-08:00'),
    '@@ camera',
    'PXL_spot.jpg', 'PXL_first.jpg', 'PXL_second.jpg', 'PXL_other.jpg', '',
])


class ParseTest(unittest.TestCase):
    def test_spots_retakes_others_and_problems(self):
        snapshot = server.parse_snapshot(PHONE)
        self.assertEqual(list(snapshot.spots), [SPOT])
        self.assertEqual([retake.name for retake in snapshot.retakes], ['PXL_first.jpg', 'PXL_second.jpg'])
        self.assertEqual([retake.key for retake in snapshot.retakes], [FIRST, SECOND])
        self.assertEqual(snapshot.others, 1)
        self.assertEqual(len(snapshot.problems), 1)
        self.assertIn('base/20261115-100500.json', snapshot.problems[0])

    def test_windows_line_ends(self):
        snapshot = server.parse_snapshot(PHONE.replace('\n', '\r\n'))
        self.assertEqual(len(snapshot.retakes), 2)
        self.assertIn('PXL_spot.jpg', snapshot.camera)

    def test_a_time_without_its_offset_is_a_problem(self):
        snapshot = server.parse_snapshot(PHONE.replace('2026-11-15T10:15:00-08:00', '2026-11-15T10:15:00'))
        self.assertEqual([retake.name for retake in snapshot.retakes], ['PXL_second.jpg'])
        self.assertTrue(any('offset' in problem for problem in snapshot.problems))

    def test_a_photo_gone_from_the_camera_is_said(self):
        snapshot = server.parse_snapshot(PHONE.replace('PXL_second.jpg\n', ''))
        said = snapshot.missing([snapshot.spots[SPOT], *snapshot.retakes])
        self.assertEqual(len(said), 1)
        self.assertIn('PXL_second.jpg', said[0])

    def test_series_newest_first(self):
        snapshot = server.parse_snapshot(PHONE)
        [series] = snapshot.series(lambda retake: True)
        self.assertEqual(series.keys, [FIRST, SECOND])
        self.assertEqual(series.latest.name, 'PXL_second.jpg')


class NeedPhoneTest(unittest.TestCase):
    def said(self, devices: str) -> str:
        with mock.patch.object(server, 'adb', return_value=f'List of devices attached\n{devices}\n'.encode()):
            try:
                server.need_phone()
            except server.PhoneError as exc:
                return str(exc)
        return ''

    def test_each_state(self):
        self.assertEqual(self.said('47021FDAS004B3\tdevice'), '')
        self.assertIn('Cannot reach the phone', self.said(''))
        self.assertIn('Allow USB debugging', self.said('47021FDAS004B3\tunauthorized'))
        self.assertIn('not ready (offline)', self.said('47021FDAS004B3\toffline'))
        self.assertIn('More than one', self.said('47021FDAS004B3\tdevice\nemulator-5554\tdevice'))


class StateTest(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.state = server.State(Path(self.folder.name) / 'data' / 'state.json')

    def tearDown(self):
        self.folder.cleanup()

    def test_off_once_then_back(self):
        self.assertEqual(self.state.take_off([FIRST, FIRST, SECOND], 'dismiss'), [FIRST, SECOND])
        self.assertEqual(self.state.take_off([FIRST], 'not-a-match'), [])
        self.assertEqual(server.State.off(self.state.read(), FIRST), 'dismiss')
        self.assertEqual(self.state.back([FIRST, 'a' * 12 + '-' + 'b' * 12]), [FIRST])
        self.assertIsNone(server.State.off(self.state.read(), FIRST))
        self.assertEqual(server.State.off(self.state.read(), SECOND), 'dismiss')

    def test_seen_once(self):
        self.state.mark_seen([FIRST])
        when = self.state.read()['seen'][FIRST]
        self.state.mark_seen([FIRST, SECOND])
        self.assertEqual(self.state.read()['seen'][FIRST], when)
        self.assertIn(SECOND, self.state.read()['seen'])

    def test_a_file_not_its_shape_is_an_error(self):
        self.state.path.parent.mkdir(parents=True)
        self.state.path.write_text('{"dismissed": []}', encoding='utf-8')
        with self.assertRaises(server.StateError):
            self.state.read()
        self.state.path.write_text('{"dismissed": ', encoding='utf-8')
        with self.assertRaises(server.StateError):
            self.state.read()


class PagesTest(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.phone_text = PHONE
        self.phone_error = None
        self.state = server.State(Path(self.folder.name) / 'state.json')
        quiet = mock.patch.object(server.Pages, 'log_message')  # the 4xx and 5xx the tests ask for
        quiet.start()
        self.addCleanup(quiet.stop)
        self.server = server.make_server(server.App(self.state, self.phone, PHOTOS.__getitem__), 0)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.folder.cleanup()

    def phone(self) -> server.Snapshot:
        if self.phone_error:
            raise server.PhoneError(self.phone_error)
        return server.parse_snapshot(self.phone_text)

    def ask(self, method: str, path: str, body: str | None = None, headers: dict | None = None):
        connection = http.client.HTTPConnection('127.0.0.1', self.server.server_address[1], timeout=10)
        try:
            connection.request(method, path, body=body, headers=headers or {})
            response = connection.getresponse()
            return response.status, response.getheader('Content-Type'), response.read()
        finally:
            connection.close()

    def page(self, path: str, status: int = 200) -> str:
        got, kind, body = self.ask('GET', path)
        self.assertEqual(got, status, body[:500])
        self.assertEqual(kind, 'text/html; charset=utf-8')
        return body.decode('utf-8')

    def mark(self, mark: str, *keys: str) -> list[str]:
        status, _, body = self.ask('POST', f'/mark/{mark}', urlencode([('key', key) for key in keys]),
                                   {'Content-Type': 'application/x-www-form-urlencoded'})
        self.assertEqual(status, 200, body)
        return json.loads(body)['done']

    def test_the_list(self):
        text = self.page('/')
        self.assertIn('data-rephoto-list', text)
        self.assertIn(f'data-keys="{FIRST} {SECOND}"', text)
        self.assertIn('<strong>2</strong> new', text)
        self.assertIn('base/20261115-100500.json', text)
        self.assertIn('/static/js/rephoto-pairs.js', text)
        self.assertIn('/static/icons/rephoto.svg', text)

    def test_a_pair_page_has_what_rephoto_pair_js_reads(self):
        text = self.page(f'/pair/{SECOND}/')
        for needed in ('data-rephoto-stage', 'data-rephoto-controls', 'data-version="0" data-shot="old"',
                       'data-version="1" data-shot="taken"', 'data-version="2" data-shot="taken"', 'data-retake="1"',
                       'data-retake="2"', 'data-line ', 'data-line-field', 'data-line-value', 'data-line-label',
                       'data-line-old', 'data-line-new', 'data-old-caption', 'data-zoom-level', 'data-edges',
                       'data-not-a-match data-list="/"', 'data-dismiss ', 'data-undo ', 'data-forms="taken"',
                       'data-best="taken"', 'data-pick="1"', 'data-pick="2"', 'data-every=', 'data-edges-switch',
                       'class="rp-pane"', '/static/js/rephoto-pair.js'):
            self.assertIn(needed, text)
        self.assertNotIn('data-accept', text)
        sections = dict(re.findall(r'<section data-retake="(\d)"[^>]*?( hidden)?>', text))
        self.assertEqual(sections, {'1': ' hidden', '2': ''})
        self.assertEqual(set(self.state.read()['seen']), {FIRST, SECOND})
        self.assertNotIn('<strong>2</strong> new', self.page('/'))

    def test_marks(self):
        self.assertEqual(self.mark('dismiss', FIRST, 'not a key'), [FIRST])
        self.assertEqual(self.mark('dismiss', 'a' * 12 + '-' + 'b' * 12), [])
        self.assertIn(f'data-keys="{SECOND}"', self.page('/'))
        dismissed = self.page('/dismissed/')
        self.assertIn(f'data-keys="{FIRST}"', dismissed)
        self.assertIn('data-off="dismiss"', dismissed)
        self.assertIn('off the list', self.page(f'/pair/{FIRST}/', 404))
        self.assertEqual(self.mark('not-a-match', SECOND), [SECOND])
        self.assertIn(f'data-keys="{SECOND}"', self.page('/not-a-match/'))
        self.assertEqual(self.mark('back', FIRST, SECOND), [FIRST, SECOND])
        self.assertIn(f'data-keys="{FIRST} {SECOND}"', self.page('/'))

    def test_a_refused_post_leaves_the_connection_usable(self):
        connection = http.client.HTTPConnection('127.0.0.1', self.server.server_address[1], timeout=10)
        try:
            connection.request('POST', '/mark/publish', body='key=' + FIRST)
            refused = connection.getresponse()
            refused.read()
            connection.request('GET', '/')
            answer = connection.getresponse()
            answer.read()
            self.assertEqual((refused.status, answer.status), (404, 200))
        finally:
            connection.close()

    def test_photos(self):
        path = f"/photo/{SHA['PXL_first.jpg']}/PXL_first.jpg"
        status, kind, body = self.ask('GET', path)
        self.assertEqual((status, kind, body), (200, 'image/jpeg', PHOTOS['PXL_first.jpg']))
        self.assertEqual(self.ask('GET', path, headers={'If-None-Match': f'"{SHA["PXL_first.jpg"]}"'})[0], 304)
        self.assertEqual(self.ask('GET', f"/photo/{SHA['PXL_second.jpg']}/PXL_first.jpg")[0], 502)

    def test_no_phone(self):
        self.phone_error = 'Cannot reach the phone over USB.'
        self.assertIn('Cannot reach the phone over USB.', self.page('/', 503))
        self.assertIn('Cannot reach the phone over USB.', self.page(f'/pair/{FIRST}/', 503))

    def test_a_state_file_it_cannot_read(self):
        self.state.path.write_text('[]', encoding='utf-8')
        self.assertIn('mend it or delete it', self.page('/', 500))
        self.assertEqual(self.ask('POST', '/mark/dismiss', 'key=' + FIRST,
                                  {'Content-Type': 'application/x-www-form-urlencoded'})[0], 500)

    def test_static_files_only_from_static(self):
        folder = Path(self.folder.name)
        (folder / 'static').mkdir()
        (folder / 'static' / 'a.js').write_text('let a;', encoding='utf-8')
        (folder / 'b.js').write_text('let b;', encoding='utf-8')
        with mock.patch.object(server, 'STATIC', folder / 'static'):
            self.assertEqual(self.ask('GET', '/static/a.js?v=2')[:2], (200, 'text/javascript'))
            self.assertEqual(self.ask('GET', '/static/../b.js')[0], 404)
        self.assertEqual(self.ask('GET', '/static/js/rephoto-pair.js')[0], 200)
        self.assertEqual(self.ask('GET', '/static/icons/rephoto.svg')[:2], (200, 'image/svg+xml'))

    def test_unknown_page(self):
        self.page('/nothing/', 404)

    def test_a_second_server_cannot_take_the_port(self):
        with self.assertRaises(OSError):
            server.make_server(server.App(self.state, self.phone, PHOTOS.__getitem__), self.server.server_address[1])


if __name__ == '__main__':
    unittest.main()

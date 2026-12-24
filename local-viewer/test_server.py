"""
Tests of the phone's pairs on a laptop (server.py), with a made-up phone. From this folder:
py -3 -X utf8 -m unittest -v test_server
"""
import hashlib
import http.client
import json
import re
import subprocess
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


# Lines of `adb devices -l`. One phone, on the cable and by Wi-Fi: CABLE and WIFI. NOT_ALLOWED: it has not allowed this
# computer on the cable. WIFI_AGAIN: it is back, and adb still lists the connection from before.
CABLE = 'MADEUPNUMBER1          device usb:3-2 product:p model:m device:d transport_id:4'
NOT_ALLOWED = 'MADEUPNUMBER1          unauthorized usb:3-2 transport_id:4'
WIFI = 'adb-MADEUPNUMBER1-AbCdEf._adb-tls-connect._tcp device product:p model:m device:d transport_id:5'
WIFI_AGAIN = 'adb-MADEUPNUMBER1-AbCdEf (2)._adb-tls-connect._tcp device product:p model:m device:d transport_id:12'
OTHER_CABLE = 'MADEUPNUMBER2          device usb:3-4 product:p model:m device:d transport_id:6'
EMULATOR = 'emulator-5554          device product:p model:m device:d transport_id:7'
WIFI_NAME, WIFI_AGAIN_NAME = (line.partition(' device ')[0] for line in (WIFI, WIFI_AGAIN))


def on_windows(line: str) -> str:
    """As adb prints it there: without the USB port."""
    return re.sub(r' usb:\S+', '', line) + '\r'


class NeedPhoneTest(unittest.TestCase):
    def setUp(self):
        self.asked: list[list[str]] = []
        patched = mock.patch.object(server.subprocess, 'run', self.run_adb)
        patched.start()
        self.addCleanup(patched.stop)

    def run_adb(self, command, **_):
        self.asked.append(command[1:])
        said = '\n'.join(['List of devices attached', *self.listed, '', '']) if command[1] == 'devices' else PHONE
        return subprocess.CompletedProcess(command, 0, said.encode(), b'')

    def chosen(self, *listed: str) -> str:
        """The connection that both ways to the phone take, each after one look at the list."""
        self.listed, names = listed, set()
        for read in (server.read_phone, lambda: server.read_photo('PXL_spot.jpg')):
            self.asked.clear()
            read()
            look, (option, name, *_) = self.asked
            self.assertEqual((look, option), (['devices', '-l'], '-s'))
            names.add(name)
        [name] = names
        return name

    def said(self, *listed: str) -> str:
        """Why the phone cannot be read. adb is asked for nothing but its list."""
        self.listed = listed
        self.asked.clear()
        with self.assertRaises(server.PhoneError) as raised:
            server.read_phone()
        self.assertEqual(self.asked, [['devices', '-l']])
        return str(raised.exception)

    def test_the_phone_on_the_cable_else_by_wifi(self):
        self.assertEqual(self.chosen(CABLE), 'MADEUPNUMBER1')
        self.assertEqual(self.chosen(WIFI), WIFI_NAME)
        self.assertEqual(self.chosen(CABLE, WIFI), 'MADEUPNUMBER1')
        self.assertEqual(self.chosen(CABLE, EMULATOR), 'MADEUPNUMBER1')
        self.assertEqual(self.chosen(WIFI_AGAIN, WIFI), WIFI_AGAIN_NAME)

    def test_a_phone_that_has_allowed_this_computer_by_wifi_only(self):
        self.assertEqual(self.chosen(NOT_ALLOWED, WIFI), WIFI_NAME)
        self.assertEqual(self.chosen(on_windows(NOT_ALLOWED), on_windows(WIFI)), WIFI_NAME)

    def test_windows_does_not_say_which_is_on_the_cable(self):
        self.assertEqual(self.chosen(on_windows(CABLE)), 'MADEUPNUMBER1')
        self.assertIn(self.chosen(on_windows(CABLE), on_windows(WIFI)), ('MADEUPNUMBER1', WIFI_NAME))
        self.assertIn('More than one', self.said(on_windows(CABLE), on_windows(EMULATOR)))

    def test_devices_that_really_differ(self):
        self.assertIn('More than one phone or emulator is connected (MADEUPNUMBER1 on the cable, MADEUPNUMBER2 on the '
                      'cable)', self.said(CABLE, OTHER_CABLE))
        self.assertIn(f'More than one phone or emulator is connected ({WIFI_NAME}, emulator-5554)',
                      self.said(WIFI, EMULATOR))
        self.assertIn('(MADEUPNUMBER1 on the cable (unauthorized), MADEUPNUMBER2 on the cable)',
                      self.said(NOT_ALLOWED, OTHER_CABLE))

    def test_a_phone_that_adb_cannot_use(self):
        self.assertIn('Cannot reach the phone', self.said())
        for others in ((), (EMULATOR,), (WIFI.replace('MADEUPNUMBER1', 'MADEUPNUMBER2'),)):
            self.assertIn('The phone on the cable has not allowed this computer', self.said(NOT_ALLOWED, *others))
        for line in (CABLE, WIFI):
            self.assertIn('not ready (offline)', self.said(line.replace(' device ', ' offline ')))
        denied = 'no permissions (missing udev rules?); see [http://developer.android.com/tools/device.html]'
        self.assertIn(f'not ready ({denied})', self.said(CABLE.replace('device', denied, 1)))

    def test_an_error_names_the_command_and_not_the_connection(self):
        failed = subprocess.CompletedProcess([], 1, b'', b'adb: device offline')
        with (mock.patch.object(server.subprocess, 'run', return_value=failed),
              self.assertRaisesRegex(server.PhoneError, '^adb exec-out cat failed: adb: device offline$')):
            server.adb('exec-out', 'cat', 'a photo', phone='MADEUPNUMBER1')

    def test_a_phone_that_has_left_the_wifi_without_adb_knowing_yet(self):
        def silent(command, *, timeout, **_):
            raise subprocess.TimeoutExpired(command, timeout)
        with (mock.patch.object(server.subprocess, 'run', silent),
              self.assertRaisesRegex(server.PhoneError, '^adb exec-out gave no full answer within 60 seconds')):
            server.adb('exec-out', 'cat', 'a photo', phone=WIFI_NAME)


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

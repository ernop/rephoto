"""Harvest candidate historic/retro photos for a travel area and render contact sheets for visual curation.

Subcommands:
    commons        Tile Wikimedia Commons GeoSearch across --bbox (or read --cache-json), score for outdoor
                   ground-level Rephoto candidates across 1940-2020, and write a 19-column CSV.
    flickr-search  Search geotagged Flickr photos in --bbox for --year-min..--year-max by interestingness,
                   download preview thumbs into scratch storage, and write a manifest JSON for curation.
    flickr-enrich  Fetch per-photo geo/date/full-res sizes for vision-approved Flickr manifest items and
                   build a 19-column CSV (or enriched JSON).
    roadarch       Parse RoadsideArchitecture photo + [map] Street View blocks in --bbox into a manifest JSON.
    sheets         Render labeled 4x4 contact sheets from fetched thumbnails or from a manifest + --thumbs-dir
                   (never drawing text over image pixels) so vision agents can inspect every candidate.
"""
from __future__ import annotations

import argparse
import csv
import html
import io
import json
import math
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

REPO_ROOT = Path(__file__).resolve().parent.parent
BROWSER_USER_AGENT = (
    'Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 '
    '(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36'
)
WIKIMEDIA_USER_AGENT = 'RephotoAreaHarvest/1.0 (https://github.com/ernop/rephoto)'

CSV_COLUMNS = (
    'n', 'set', 'city', 'title', 'date', 'source', 'institution', 'rights',
    'page', 'full', 'view', 'lat', 'lng', 'heading', 'confidence', 'viewed',
    'stands', 'evidence', 'notes',
)
LISTS_DIR = REPO_ROOT / 'harvest-out'
STORAGE_DIR = REPO_ROOT / 'harvest-out' / 'storage'
FONT_PATH = Path('/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf')

# Exclude non-place, indoor, species, product, aerial, and duplicate shots before visual curation.
NOISE_PATTERN = re.compile(
    r'inaturalist|pussycat dolls|britney|concert|portrait|selfie|headshot|logo|map of|diagram|chart|'
    r'grave|headstone|tombstone|cemetery plot|plaque close|menu|food|dish|plate|noodle|pho |burrito|mochi|'
    r'butterfly|spider|beetle|bird|duck|goose|squirrel|deer|coyote|snake|lizard|mushroom|fungus|kitten|'
    r'flower|blossom|wildflower|insect|bee |wasp|moth|caterpillar|leaf |leaves|bark|lichen|moss|animal|'
    r'aircraft|airplane|cessna|piper |beechcraft|boeing|helicopter|\bn\d{3,5}[a-z]{0,2}\b|'
    r'\(cropped\)|interior|inside |exhibit|display case|artifact|classroom|auditorium|gymnasium|'
    r'football|baseball game|soccer|basketball|parade crowd|protest|rally|march |clouds |woodstove|'
    r'razer|blackwidow|motorcycle|flat track|trial motorcycle|mx motorcycle|iss\d{3}|astronaut|'
    r'screenshot|aerial|from air|from the air|airview|bird\'s-eye',
    re.I,
)
FLICKR_NOISE_PATTERN = re.compile(
    NOISE_PATTERN.pattern
    + r'|\b(?:wedding|bride|groom|engagement|birthday|graduation|baby|toddler|puppy|kitten|dog|dogs|'
    + r'cat|cats|pet|pets|prom|mascot|macro|sushi|ramen|taco|cake|dinner|lunch|breakfast|band|guitar|'
    + r'stage|cosplay|anime|fireworks|moon|eclipse|astronomy|galaxy|nebula)\b',
    re.I,
)
GOOD_PLACE_PATTERN = re.compile(
    r'park|bridge|church|temple|pagoda|garden|station|depot|street|road|avenue|blvd|boulevard|'
    r'plaza|school|library|theater|theatre|observatory|sign|neon|mural|market|barn|ranch|creek|'
    r'lake|hill|trail|overlook|gate|arch|tower|hall|building|store|cafe|restaurant|drive-in|hotel',
    re.I,
)


def load_existing_pages(lists_dir: Path = LISTS_DIR, ignore_names: set[str] | None = None) -> set[str]:
    pages: set[str] = set()
    if not lists_dir.is_dir():
        return pages
    ignored = ignore_names or set()
    for csv_path in sorted(lists_dir.glob('*.csv')):
        if csv_path.name in ignored:
            continue
        with csv_path.open(encoding='utf-8', newline='') as handle:
            for row in csv.DictReader(handle):
                page = (row.get('page') or '').strip()
                if page:
                    pages.add(page)
    return pages


def write_candidates_csv(path: Path, rows: list[dict[str, str]]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open('w', encoding='utf-8', newline='') as handle:
        writer = csv.DictWriter(handle, fieldnames=CSV_COLUMNS)
        writer.writeheader()
        for row in rows:
            writer.writerow({col: row.get(col, '') for col in CSV_COLUMNS})


def _get_json(url: str, user_agent: str = WIKIMEDIA_USER_AGENT, timeout: float = 25.0) -> dict:
    req = urllib.request.Request(url, headers={'User-Agent': user_agent})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode('utf-8', errors='replace'))


def _strip_html(text: str) -> str:
    return re.sub(r'\s+', ' ', re.sub(r'<[^>]+>', ' ', text or '')).strip()


def _parse_direction(raw_dir: object) -> float | None:
    if raw_dir is None:
        return None
    try:
        if isinstance(raw_dir, str) and '/' in raw_dir:
            num, den = raw_dir.split('/', 1)
            den_f = float(den)
            value = float(num) / den_f if den_f else None
        else:
            value = float(raw_dir)
    except (TypeError, ValueError):
        return None
    if value is None or not math.isfinite(value):
        return None
    return round(value % 360.0, 1)


def tile_commons_geosearch(
    bbox: tuple[float, float, float, float],
    radius_m: int = 2800,
    step_lat: float = 0.035,
    step_lon: float = 0.037,
    pause_s: float = 0.15,
) -> list[dict]:
    """Query Wikimedia Commons geosearch across a lat/lon bounding box and return unique geotagged stubs."""
    lat_min, lon_min, lat_max, lon_max = bbox
    by_id: dict[int, dict] = {}
    lat = lat_min + step_lat / 2
    while lat <= lat_max + step_lat / 2:
        lon = lon_min + step_lon / 2
        while lon <= lon_max + step_lon / 2:
            params = urllib.parse.urlencode({
                'action': 'query',
                'list': 'geosearch',
                'gsnamespace': 6,
                'gscoord': f'{lat:.5f}|{lon:.5f}',
                'gsradius': radius_m,
                'gslimit': 500,
                'format': 'json',
            })
            data = _get_json(f'https://commons.wikimedia.org/w/api.php?{params}')
            for hit in data.get('query', {}).get('geosearch', []):
                h_lat, h_lon = hit.get('lat'), hit.get('lon')
                if h_lat is None or h_lon is None:
                    continue
                if lat_min <= h_lat <= lat_max and lon_min <= h_lon <= lon_max:
                    by_id[hit['pageid']] = hit
            time.sleep(pause_s)
            lon += step_lon
        lat += step_lat
    return list(by_id.values())


def fetch_commons_metadata(stubs: list[dict], pause_s: float = 0.15) -> list[dict]:
    """Fetch imageinfo, categories, EXIF GPSImgDirection, and descriptions for Commons page IDs."""
    by_id = {int(item['pageid']): item for item in stubs}
    ids = list(by_id)
    records: list[dict] = []
    for start in range(0, len(ids), 50):
        batch = '|'.join(str(pid) for pid in ids[start:start + 50])
        params = urllib.parse.urlencode({
            'action': 'query',
            'pageids': batch,
            'prop': 'imageinfo|categories|coordinates',
            'iiprop': 'url|size|mime|extmetadata|metadata',
            'iiurlwidth': 640,
            'cllimit': 'max',
            'clshow': '!hidden',
            'format': 'json',
        })
        data = _get_json(f'https://commons.wikimedia.org/w/api.php?{params}')
        for pid_s, page in data.get('query', {}).get('pages', {}).items():
            pid = int(pid_s)
            stub = by_id.get(pid, {})
            info_list = page.get('imageinfo') or []
            if not info_list:
                continue
            ii = info_list[0]
            ext = ii.get('extmetadata') or {}
            meta = {
                item['name']: item['value']
                for item in (ii.get('metadata') or [])
                if isinstance(item, dict) and 'name' in item
            }
            lat, lon = stub.get('lat'), stub.get('lon')
            if lat is None and page.get('coordinates'):
                lat = page['coordinates'][0].get('lat')
                lon = page['coordinates'][0].get('lon')
            dt_orig = (ext.get('DateTimeOriginal', {}) or {}).get('value') or ''
            dt_any = dt_orig or ((ext.get('DateTime', {}) or {}).get('value') or '')
            dt_clean = _strip_html(dt_any)
            year_match = re.search(r'(18\d\d|19\d\d|20\d\d)', dt_clean)
            year = int(year_match.group(1)) if year_match else None
            records.append({
                'pageid': pid,
                'title': page.get('title', ''),
                'lat': lat,
                'lon': lon,
                'heading': _parse_direction(meta.get('GPSImgDirection')),
                'year': year,
                'date': dt_clean[:40],
                'mime': ii.get('mime'),
                'width': ii.get('width', 0),
                'height': ii.get('height', 0),
                'size': ii.get('size', 0),
                'url': ii.get('url'),
                'thumburl': ii.get('thumburl'),
                'page': ii.get('descriptionurl'),
                'camera': f"{meta.get('Make', '')} {meta.get('Model', '')}".strip(),
                'artist': _strip_html((ext.get('Artist', {}) or {}).get('value') or '')[:80],
                'license': _strip_html((ext.get('LicenseShortName', {}) or {}).get('value') or '')[:40],
                'desc': _strip_html((ext.get('ImageDescription', {}) or {}).get('value') or '')[:240],
                'cats': [c['title'].replace('Category:', '') for c in (page.get('categories') or [])],
            })
        time.sleep(pause_s)
    return records


def _clean_commons_title(raw_title: str) -> str:
    name = raw_title.removeprefix('File:')
    name = re.sub(r'\.[^.]+$', '', name)
    name = re.sub(r'\s*-\s*panoramio(?:\s*\(\d+\))?$', '', name, flags=re.I)
    name = re.sub(r'\s*\(\d{6,}\)$', '', name)
    return name.strip()[:120]


def _commons_score(rec: dict) -> float:
    title = rec.get('title') or ''
    desc = rec.get('desc') or ''
    artist = rec.get('artist') or ''
    cats = ' '.join(rec.get('cats') or [])
    blob = f'{title} {desc} {cats}'
    score = 0.0
    year = rec.get('year') or 2020
    # Favor older photos (especially pre-2016) so rephotos span meaningful time.
    if year < 2000:
        score += 35.0
    elif year <= 2010:
        score += 24.0
    elif year <= 2016:
        score += 14.0
    else:
        score += 4.0
    if rec.get('heading') is not None:
        score += 10.0
    if 'panoramio' in blob.lower() or 'flickr' in blob.lower() or 'public library' in artist.lower():
        score += 8.0
    if 'quality images' in cats.lower():
        score += 8.0
    if GOOD_PLACE_PATTERN.search(blob):
        score += 10.0
    if 'mapillary' in title.lower():
        score -= 22.0
    if 'fastily' in artist.lower().replace(' ', ''):
        score -= 12.0
    if re.search(r'^(IMG|DSC|DSCF|PXL|MVIMG|VID)[\s_\d]', _clean_commons_title(title), re.I):
        score -= 6.0
    return score


def select_commons_candidates(
    records: list[dict],
    year_min: int = 1940,
    year_max: int = 2020,
    min_px: int = 800,
    max_bytes: int = 8_000_000,
    cell_deg: float = 0.0014,
    max_per_cell: int = 2,
    max_per_artist: int = 14,
    limit: int = 155,
    prefix: str = 'TRV',
    city: str = '',
    exclude_pages: set[str] | None = None,
    location_filter=None,
    zone_cap_fn=None,
) -> list[dict[str, str]]:
    """Filter, score, spatially diversify, and format Commons records into rephoto-historic rows."""
    excluded = exclude_pages or set()
    pool: list[tuple[float, dict]] = []
    seen_pages: set[str] = set()
    for rec in records:
        page = (rec.get('page') or '').strip()
        full = (rec.get('url') or '').strip()
        lat, lon = rec.get('lat'), rec.get('lon')
        year = rec.get('year')
        if not page or not full or page in excluded or page in seen_pages:
            continue
        if lat is None or lon is None or year is None or not (year_min <= year <= year_max):
            continue
        if rec.get('mime') != 'image/jpeg' or max(rec.get('width', 0), rec.get('height', 0)) < min_px:
            continue
        if (rec.get('size') or 0) > max_bytes:
            continue
        if location_filter is not None and not location_filter(rec):
            continue
        blob = ' '.join([rec.get('title') or '', rec.get('desc') or '', ' '.join(rec.get('cats') or [])])
        if NOISE_PATTERN.search(blob):
            continue
        seen_pages.add(page)
        pool.append((_commons_score(rec), rec))

    pool.sort(key=lambda item: (-item[0], item[1].get('year') or 9999, item[1].get('pageid') or 0))

    cell_counts: Counter[tuple[int, int]] = Counter()
    artist_counts: Counter[str] = Counter()
    zone_counts: Counter[str] = Counter()
    picked: list[dict] = []

    for _, rec in pool:
        if len(picked) >= limit:
            break
        cell = (round(rec['lat'] / cell_deg), round(rec['lon'] / cell_deg))
        if cell_counts[cell] >= max_per_cell:
            continue
        artist = (rec.get('artist') or 'Unknown').strip()
        if artist_counts[artist] >= max_per_artist:
            continue
        if zone_cap_fn is not None:
            zone_name, zone_cap = zone_cap_fn(rec)
            if zone_name and zone_counts[zone_name] >= zone_cap:
                continue
        else:
            zone_name = ''
        cell_counts[cell] += 1
        artist_counts[artist] += 1
        if zone_name:
            zone_counts[zone_name] += 1
        picked.append(rec)

    rows: list[dict[str, str]] = []
    for idx, rec in enumerate(picked, 1):
        title = _clean_commons_title(rec['title'])
        date_str = str(rec['year']) if not rec.get('date') else rec['date'][:10]
        if not re.search(r'(19\d\d|20\d\d)', date_str):
            date_str = str(rec['year'])
        lic = rec.get('license') or 'Wikimedia Commons'
        artist = rec.get('artist') or 'Wikimedia Commons contributor'
        evidence = f"Wikimedia Commons geotag ({rec['lat']:.5f}, {rec['lon']:.5f})"
        if rec.get('heading') is not None:
            evidence += f"; EXIF heading {rec['heading']:.1f} deg"
        if rec.get('desc'):
            evidence += f". {rec['desc'][:140]}"
        rows.append({
            'n': f'{prefix}{idx:03d}',
            'set': 'reserve',
            'city': city or 'Travel',
            'title': title,
            'date': date_str,
            'source': 'Wikimedia Commons',
            'institution': f'Wikimedia Commons ({artist})',
            'rights': lic,
            'page': rec['page'],
            'full': rec['url'],
            'view': rec.get('thumburl') or rec['url'],
            'lat': f"{rec['lat']:.6f}",
            'lng': f"{rec['lon']:.6f}",
            'heading': '' if rec.get('heading') is None else f"{rec['heading']:.1f}",
            'confidence': 'high' if rec.get('heading') is not None or 'panoramio' not in rec['title'].lower() else 'medium',
            'viewed': 'no',
            'stands': 'check',
            'evidence': evidence,
            'notes': rec.get('camera') or '',
        })
    return rows


def _get_text(url: str, user_agent: str = BROWSER_USER_AGENT, timeout: float = 20.0) -> str:
    req = urllib.request.Request(url, headers={'User-Agent': user_agent})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            status = getattr(resp, 'status', 200)
            if status in (202, 403, 429, 503):
                raise RuntimeError(f'Blocked HTTP {status} from {urllib.parse.urlsplit(url).netloc}: {url}')
            return resp.read().decode('utf-8', errors='replace')
    except urllib.error.HTTPError as exc:
        if exc.code in (403, 429, 503):
            raise RuntimeError(f'Refused HTTP {exc.code} from {urllib.parse.urlsplit(url).netloc}: {url}') from exc
        raise


def _normalize_https(url: str) -> str:
    if url.startswith('//'):
        return 'https:' + url
    return url


def _extract_flickr_model_export(html_text: str) -> dict:
    match = re.search(r'modelExport:\s*(\{.*?\}),\s*\n\s*auth:', html_text, re.S)
    if not match:
        if 'captcha' in html_text.lower() or 'verify you are human' in html_text.lower():
            raise RuntimeError('Flickr returned a bot/CAPTCHA challenge page')
        raise ValueError('Flickr HTML missing modelExport JSON')
    return json.loads(match.group(1))


def _pick_flickr_size(sizes_data: dict, order: tuple[str, ...], min_edge: int = 0) -> tuple[str, int, int] | None:
    if not isinstance(sizes_data, dict):
        return None
    for key in order:
        entry = sizes_data.get(key)
        if not isinstance(entry, dict):
            continue
        inner = entry.get('data') if isinstance(entry.get('data'), dict) else entry
        url = inner.get('url') or inner.get('displayUrl')
        if not url:
            continue
        w = int(inner.get('width') or 0)
        h = int(inner.get('height') or 0)
        if min_edge and max(w, h) < min_edge:
            continue
        return _normalize_https(url), w, h
    return None


def _in_bbox(lat: float | None, lon: float | None, bbox: tuple[float, float, float, float]) -> bool:
    if lat is None or lon is None:
        return False
    return bbox[0] <= lat <= bbox[2] and bbox[1] <= lon <= bbox[3]


def _make_box_exclude_filter(exclude_boxes: list[tuple[float, float, float, float]]):
    if not exclude_boxes:
        return None
    return lambda lat, lon: not any(_in_bbox(lat, lon, box) for box in exclude_boxes)


def _year_bounds_utc(year_min: int, year_max: int) -> tuple[int, int]:
    start = int(datetime(year_min, 1, 1, 0, 0, 0, tzinfo=timezone.utc).timestamp())
    end = int(datetime(year_max, 12, 31, 23, 59, 59, tzinfo=timezone.utc).timestamp())
    return start, end


def search_flickr_bbox(
    bbox: tuple[float, float, float, float],
    year_min: int = 1995,
    year_max: int = 2014,
    grid: int = 4,
    pages: int = 2,
    terms: tuple[str, ...] = (),
    max_per_owner: int = 3,
    pause_s: float = 0.6,
    exclude_pages: set[str] | None = None,
) -> list[dict]:
    """Search geotagged Flickr photos across grid tiles and optional terms, sorted by interestingness."""
    lat_min, lon_min, lat_max, lon_max = bbox
    ts_min, ts_max = _year_bounds_utc(year_min, year_max)
    excluded = exclude_pages or set()
    queries: list[tuple[str, tuple[float, float, float, float], int]] = []

    lat_step = (lat_max - lat_min) / max(grid, 1)
    lon_step = (lon_max - lon_min) / max(grid, 1)
    for r_idx in range(max(grid, 1)):
        for c_idx in range(max(grid, 1)):
            sub = (
                lat_min + r_idx * lat_step,
                lon_min + c_idx * lon_step,
                lat_min + (r_idx + 1) * lat_step,
                lon_min + (c_idx + 1) * lon_step,
            )
            for page_num in range(1, max(pages, 1) + 1):
                queries.append(('', sub, page_num))

    for term in terms:
        clean_term = term.strip()
        if clean_term:
            queries.append((clean_term, bbox, 1))

    by_id: dict[str, dict] = {}
    owner_counts: Counter[str] = Counter()

    for idx, (term, sub, page_num) in enumerate(queries):
        if idx > 0 and pause_s > 0:
            time.sleep(pause_s)
        s_lat_min, s_lon_min, s_lat_max, s_lon_max = sub
        params = {
            'bbox': f'{s_lon_min:.5f},{s_lat_min:.5f},{s_lon_max:.5f},{s_lat_max:.5f}',
            'min_taken_date': str(ts_min),
            'max_taken_date': str(ts_max),
            'sort': 'interestingness-desc',
            'content_types': '0',
            'media': 'photos',
            'view_all': '1',
            'page': str(page_num),
        }
        if term:
            params['text'] = term
        search_url = f'https://www.flickr.com/search/?{urllib.parse.urlencode(params)}'
        body = _get_text(search_url)
        exported = _extract_flickr_model_export(body)
        sp_models = exported.get('main', {}).get('search-photos-lite-models') or []
        if not sp_models:
            continue
        raw_list = (((sp_models[0].get('data') or {}).get('photos') or {}).get('data') or {}).get('_data') or []
        for wrap in raw_list:
            if not isinstance(wrap, dict) or not isinstance(wrap.get('data'), dict):
                continue
            item = wrap['data']
            pid = str(item.get('id') or '').strip()
            if not pid or pid in by_id:
                continue
            owner_nsid = (item.get('ownerNsid') or '').strip()
            path_alias = (item.get('pathAlias') or '').strip()
            owner = path_alias or owner_nsid
            if not owner:
                continue
            page_url = f'https://www.flickr.com/photos/{owner}/{pid}/'
            if page_url in excluded:
                continue
            title = html.unescape(str(item.get('title') or '')).strip()
            if FLICKR_NOISE_PATTERN.search(title):
                continue
            owner_key = owner_nsid or owner
            if owner_counts[owner_key] >= max_per_owner:
                continue
            sizes_data = ((item.get('sizes') or {}).get('data') or {})
            thumb = _pick_flickr_size(sizes_data, ('w', 'n', 'm', 'c', 'z'))
            if not thumb:
                continue
            owner_counts[owner_key] += 1
            by_id[pid] = {
                'id': pid,
                'label': f'F{pid}',
                'source': 'Flickr',
                'title': title or f'Flickr {pid}',
                'owner': owner,
                'owner_nsid': owner_nsid,
                'artist': (item.get('realname') or item.get('username') or owner).strip()[:80],
                'license': str(item.get('license') or ''),
                'page': page_url,
                'thumb_url': thumb[0],
                'query_term': term,
            }
    return list(by_id.values())


def download_manifest_thumbs(items: list[dict], thumbs_dir: Path, pause_s: float = 0.15) -> list[dict]:
    """Download preview thumbnails into thumbs_dir for manifest contact-sheet review."""
    thumbs_dir.mkdir(parents=True, exist_ok=True)
    kept: list[dict] = []
    for idx, item in enumerate(items):
        label = item.get('label') or str(item['id'])
        thumb_url = _normalize_https(item.get('thumb_url') or '')
        if not thumb_url:
            continue
        dest = thumbs_dir / f'{label}.jpg'
        if not dest.is_file():
            if idx > 0 and pause_s > 0:
                time.sleep(pause_s)
            req = urllib.request.Request(thumb_url, headers={'User-Agent': BROWSER_USER_AGENT})
            try:
                with urllib.request.urlopen(req, timeout=20.0) as resp:
                    status = getattr(resp, 'status', 200)
                    if status in (202, 403, 429, 503):
                        raise RuntimeError(f'Blocked HTTP {status} downloading thumb {thumb_url}')
                    raw = resp.read()
                with Image.open(io.BytesIO(raw)) as im:
                    rgb = im.convert('RGB')
                    rgb.save(dest, 'JPEG', quality=88)
            except RuntimeError:
                raise
            except Exception as exc:
                print(f'Skip thumb {label} ({thumb_url}): {exc}', file=sys.stderr)
                continue
        updated = dict(item)
        updated['thumb_path'] = str(dest)
        kept.append(updated)
    return kept


def fetch_flickr_photo_details(item: dict, pause_s: float = 0.5) -> dict | None:
    """Fetch per-photo geo, dateTaken, and full-res URL from a Flickr photo page."""
    if pause_s > 0:
        time.sleep(pause_s)
    body = _get_text(item['page'])
    exported = _extract_flickr_model_export(body)
    main = exported.get('main') or {}
    pm = (main.get('photo-models') or [{}])[0].get('data') or {}
    geo = (main.get('photo-geo-models') or [{}])[0].get('data') or {}
    stats = (main.get('photo-stats-models') or [{}])[0].get('data') or {}
    lic_data = (main.get('license-models') or [{}])[0].get('data') or {}

    if not geo.get('hasGeo') or geo.get('latitude') is None or geo.get('longitude') is None:
        return None
    date_taken = str(stats.get('dateTaken') or '').strip()
    year_m = re.search(r'(19\d\d|20\d\d)', date_taken)
    if not year_m:
        return None
    sizes_data = ((pm.get('sizes') or {}).get('data') or {})
    full_pick = _pick_flickr_size(sizes_data, ('k', 'h', 'l', 'c'), min_edge=800)
    if not full_pick:
        return None
    view_pick = _pick_flickr_size(sizes_data, ('c', 'z', 'm'))
    desc = _strip_html(html.unescape(str(pm.get('description') or '')))[:180]
    title = html.unescape(str(pm.get('title') or item.get('title') or '')).strip()[:120]
    rights = str(lic_data.get('name') or lic_data.get('url') or item.get('license') or 'Flickr')[:60]

    enriched = dict(item)
    enriched.update({
        'title': title or item.get('title') or f"Flickr {item['id']}",
        'lat': float(geo['latitude']),
        'lng': float(geo['longitude']),
        'accuracy': int(geo.get('accuracy') or 0),
        'date': date_taken[:10],
        'year': int(year_m.group(1)),
        'full': full_pick[0],
        'view': view_pick[0] if view_pick else full_pick[0],
        'width': full_pick[1],
        'height': full_pick[2],
        'rights': rights,
        'desc': desc,
    })
    return enriched


def build_flickr_csv_rows(
    items: list[dict],
    bbox: tuple[float, float, float, float],
    year_min: int = 1995,
    year_max: int = 2014,
    min_accuracy: int = 15,
    cell_deg: float = 0.0012,
    max_per_cell: int = 2,
    max_per_owner: int = 4,
    city: str = 'San Jose',
    prefix: str = 'SJ',
    exclude_pages: set[str] | None = None,
    location_filter=None,
) -> list[dict[str, str]]:
    """Filter enriched Flickr items by geo accuracy, year, bbox, and spatial cell caps."""
    excluded = exclude_pages or set()
    pool: list[dict] = []
    seen_pages: set[str] = set()
    for rec in items:
        page = (rec.get('page') or '').strip()
        lat, lng = rec.get('lat'), rec.get('lng')
        year = rec.get('year')
        if not page or page in excluded or page in seen_pages:
            continue
        if not _in_bbox(lat, lng, bbox):
            continue
        if location_filter is not None and not location_filter(lat, lng):
            continue
        if (rec.get('accuracy') or 0) < min_accuracy:
            continue
        if year is None or not (year_min <= int(year) <= year_max):
            continue
        if max(rec.get('width') or 0, rec.get('height') or 0) < 800:
            continue
        seen_pages.add(page)
        pool.append(rec)

    pool.sort(key=lambda r: (-(int(r.get('beauty') or 3)), int(r.get('year') or 9999), str(r.get('id') or '')))

    cell_counts: Counter[tuple[int, int]] = Counter()
    owner_counts: Counter[str] = Counter()
    rows: list[dict[str, str]] = []
    for rec in pool:
        cell = (round(rec['lat'] / cell_deg), round(rec['lon' if 'lon' in rec else 'lng'] / cell_deg))
        if cell_counts[cell] >= max_per_cell:
            continue
        owner_key = (rec.get('owner_nsid') or rec.get('owner') or 'Unknown').strip()
        if owner_counts[owner_key] >= max_per_owner:
            continue
        cell_counts[cell] += 1
        owner_counts[owner_key] += 1
        acc = rec.get('accuracy') or 0
        title = (rec.get('clean_title') or rec.get('title') or '').strip()[:120]
        evidence = f"Flickr street-level geotag (accuracy {acc}, taken {rec.get('date')})"
        if rec.get('desc'):
            evidence += f". {rec['desc'][:120]}"
        idx = len(rows) + 1
        rows.append({
            'n': f'{prefix}{idx:03d}',
            'set': 'main',
            'city': city,
            'title': title,
            'date': rec.get('date') or str(rec['year']),
            'source': 'Flickr',
            'institution': f"Flickr ({rec.get('artist') or rec.get('owner')})",
            'rights': rec.get('rights') or 'Flickr',
            'page': rec['page'],
            'full': rec['full'],
            'view': rec.get('view') or rec['full'],
            'lat': f"{rec['lat']:.6f}",
            'lng': f"{rec['lng']:.6f}",
            'heading': '',
            'confidence': 'high' if acc >= 16 else 'medium',
            'viewed': 'yes',
            'stands': 'check',
            'evidence': evidence,
            'notes': f"Flickr id {rec['id']}",
        })
    return rows


def _extract_roadarch_tables_before(prev_html: str) -> list[tuple[str, list[tuple[str, str]]]]:
    """Pair photo-table captions with their (full_href, thumb_src) links inside one RoadArch section."""
    # Trim any trailing fragment before the first <table in prev_html only if prior section text leaked in.
    last_desc_end = max(prev_html.rfind('</td></TABLE'), prev_html.rfind('</font></td></tr></table>'))
    chunk = prev_html[last_desc_end:] if last_desc_end >= 0 else prev_html
    tables = re.findall(r'(?is)<table\b[^>]*>(.*?)</table>', chunk)
    groups: list[tuple[str, list[tuple[str, str]]]] = []
    last_label = 'RoadsideArchitecture San Jose'
    for table in tables:
        if 'ffedc9' in table.lower() or '.jpg' not in table.lower():
            continue
        trs = re.findall(r'(?is)<tr\b[^>]*>(.*?)</tr>', table)
        headers: list[tuple[int, str]] = []
        photos: list[tuple[str, str]] = []
        for tr in trs:
            img_pairs = re.findall(
                r'(?is)<a[^>]+href=["\']([^"\']+\.jpg)["\'][^>]*>\s*<img[^>]+src=["\']([^"\']+)["\']',
                tr,
            )
            if img_pairs:
                photos.extend(img_pairs)
                continue
            if headers:
                # Ignore secondary sub-year caption rows like "2014:" / "2025:".
                continue
            cells = re.findall(r'(?is)<td([^>]*)>(.*?)</td>', tr)
            row_headers: list[tuple[int, str]] = []
            for attrs, cell_html in cells:
                text = _strip_html(html.unescape(cell_html))
                if not text or re.match(r'^\d{4}:?$', text):
                    continue
                if 'San Jose Signs' in text or 'Mid-century Modern' in text or 'hit "refresh"' in text:
                    continue
                cs_m = re.search(r'colspan\s*=\s*["\']?(\d+)', attrs, re.I)
                colspan = int(cs_m.group(1)) if cs_m else 1
                row_headers.append((colspan, text))
            if row_headers:
                headers = row_headers
        if not photos:
            continue
        if len(headers) <= 1:
            label = headers[0][1] if headers else last_label
            last_label = label
            groups.append((label, photos))
            continue
        offset = 0
        for colspan, label in headers:
            slice_photos = photos[offset:offset + colspan]
            offset += colspan
            last_label = label
            if slice_photos:
                groups.append((label, slice_photos))
    return groups


def _parse_streetview_url(url: str) -> tuple[float, float, float | None] | None:
    match = re.search(r'@(-?\d+\.\d+),(-?\d+\.\d+),3a,[^/]*', url)
    if not match:
        return None
    lat, lng = float(match.group(1)), float(match.group(2))
    h_match = re.search(r',(\d+(?:\.\d+)?)h\b', match.group(0))
    heading = round(float(h_match.group(1)) % 360.0, 1) if h_match else None
    return lat, lng, heading


def parse_roadarch_page(
    url: str,
    bbox: tuple[float, float, float, float],
    location_filter=None,
    prefix: str = 'RA',
) -> list[dict]:
    """Parse a RoadsideArchitecture page pairing JPG photos, captions, and Google Street View [map] coords."""
    page_html = _get_text(url)
    sections = re.split(r'(?i)(?=<td[^>]+bgcolor=["\']?ffedc9)', page_html)
    records: list[dict] = []
    seen_full: set[str] = set()

    for sec_idx in range(1, len(sections)):
        prev_html = sections[sec_idx - 1]
        desc_end = re.search(r'(?i)(?:<table\b|</table>)', sections[sec_idx])
        desc_html = sections[sec_idx][:desc_end.start()] if desc_end else sections[sec_idx]
        groups = _extract_roadarch_tables_before(prev_html)
        map_matches = [
            (m.start(), m.group(1))
            for m in re.finditer(r'(?is)<a[^>]+href=["\']([^"\']+)["\'][^>]*>\s*\[map\]\s*</a>', desc_html)
        ]
        if not groups or not map_matches:
            continue
        parsed_maps = [(pos, _parse_streetview_url(m_url)) for pos, m_url in map_matches]
        non_gone = [g for g in groups if '[gone]' not in g[0].lower()]

        group_to_map: list[tuple[str, list[tuple[str, str]], tuple[float, float, float | None]]] = []
        if len(non_gone) == len(parsed_maps):
            for (label, photos), (_, sv) in zip(non_gone, parsed_maps):
                if sv is not None:
                    group_to_map.append((label, photos, sv))
        else:
            # Split desc_html into paragraphs and assign [map] links by mentioned place name when gone/unmapped spots exist.
            paras = re.split(r'(?i)<p\b', desc_html)
            for label, photos in non_gone:
                core_name = re.sub(r'\bSan Jose,\s*CA\b.*$', '', label, flags=re.I).strip()
                tokens = [tok.lower() for tok in re.findall(r'[A-Za-z0-9\']{3,}', core_name) if tok.lower() not in ('former', 'ave', 'rd', 'st', 'blvd')]
                matched_sv = None
                for para in paras:
                    para_txt = _strip_html(html.unescape(para)).lower()
                    if tokens and any(tok in para_txt for tok in tokens[:2]):
                        p_map = re.search(r'(?is)<a[^>]+href=["\']([^"\']+)["\'][^>]*>\s*\[map\]\s*</a>', para)
                        if p_map:
                            matched_sv = _parse_streetview_url(p_map.group(1))
                            break
                if matched_sv is None and len(parsed_maps) == 1:
                    matched_sv = parsed_maps[0][1]
                if matched_sv is not None:
                    group_to_map.append((label, photos, matched_sv))

        desc_clean = _strip_html(html.unescape(desc_html))
        for label, photos, (lat, lng, heading) in group_to_map:
            if not _in_bbox(lat, lng, bbox):
                continue
            if location_filter is not None and not location_filter(lat, lng):
                continue
            clean_title = re.sub(r'\s*San Jose,\s*CA\b', '', label, flags=re.I).strip()
            for href, src in photos:
                full_url = urllib.parse.urljoin(url, href)
                if full_url in seen_full:
                    continue
                seen_full.add(full_url)
                thumb_url = urllib.parse.urljoin(url, src)
                ym = re.search(r'/(\d{2})/(\d{1,2})/([^/]+)\.jpg$', full_url, re.I)
                if ym and 0 <= int(ym.group(1)) <= 26:
                    year = 2000 + int(ym.group(1))
                    date_str = f'{year:04d}-{int(ym.group(2)):02d}'
                else:
                    y_cap = re.search(r'(19\d\d|20\d\d)', desc_clean)
                    year = int(y_cap.group(1)) if y_cap else 2014
                    date_str = str(year)
                slug = re.sub(r'[^a-z0-9]+', '_', Path(urllib.parse.urlsplit(full_url).path).stem.lower()).strip('_')
                rec_id = f'{prefix.lower()}_{len(records) + 1:02d}_{slug[:16]}'
                records.append({
                    'id': rec_id,
                    'label': f'{prefix}{len(records) + 1:02d}',
                    'source': 'RoadsideArchitecture',
                    'title': clean_title[:120],
                    'date': date_str,
                    'year': year,
                    'lat': round(lat, 6),
                    'lng': round(lng, 6),
                    'heading': heading,
                    'confidence': 'high',
                    'stands': 'no' if '[gone]' in label.lower() else 'check',
                    'page': f'{url}#{slug}',
                    'full': full_url,
                    'view': full_url,
                    'thumb_url': thumb_url,
                    'artist': 'Debra Jane Seltzer / RoadsideArchitecture',
                    'rights': 'RoadsideArchitecture (personal reference)',
                    'evidence': f'RoadsideArchitecture [map] Street View ({lat:.6f}, {lng:.6f}); {desc_clean[:140]}',
                    'notes': desc_clean[:200],
                })
    return records


def _render_sheet_items(
    items: list[tuple[str, str, str, Path]],
    out_dir: Path,
    cols: int = 4,
    rows_per_sheet: int = 4,
    cell_w: int = 360,
    cell_h: int = 270,
    label_h: int = 44,
) -> list[Path]:
    """Render labeled contact sheets from (label, tag, title, thumb_path) tuples without covering pixels."""
    out_dir.mkdir(parents=True, exist_ok=True)
    font = ImageFont.truetype(str(FONT_PATH), 20)
    small_font = ImageFont.truetype(str(FONT_PATH), 13)
    per_sheet = cols * rows_per_sheet
    sheets: list[Path] = []

    for sheet_idx, start in enumerate(range(0, len(items), per_sheet), 1):
        chunk = items[start:start + per_sheet]
        actual_rows = math.ceil(len(chunk) / cols)
        sheet = Image.new('RGB', (cols * cell_w, actual_rows * (cell_h + label_h)), (18, 18, 18))
        draw = ImageDraw.Draw(sheet)
        for offset, (label, tag, title, thumb_path) in enumerate(chunk):
            r_idx, c_idx = divmod(offset, cols)
            x0, y0 = c_idx * cell_w, r_idx * (cell_h + label_h)
            with Image.open(thumb_path) as im:
                rgb = im.convert('RGB')
                rgb.thumbnail((cell_w - 8, cell_h - 8), Image.LANCZOS)
                px = x0 + (cell_w - rgb.width) // 2
                py = y0 + (cell_h - rgb.height) // 2
                sheet.paste(rgb, (px, py))
            # Label strip lives strictly below the image pixels.
            label_y = y0 + cell_h + 2
            header = f'{label} ({tag})'
            draw.text((x0 + 8, label_y), header, fill=(255, 220, 90), font=font)
            draw.text((x0 + 8, label_y + 23), title[:38], fill=(230, 230, 230), font=small_font)
        out_path = out_dir / f'sheet_{sheet_idx:02d}.jpg'
        sheet.save(out_path, 'JPEG', quality=90)
        sheets.append(out_path)
    return sheets


def build_contact_sheets(
    csv_path: Path,
    out_dir: Path,
    cols: int = 4,
    rows_per_sheet: int = 4,
    cell_w: int = 360,
    cell_h: int = 270,
    label_h: int = 44,
    storage_dir: Path = STORAGE_DIR,
) -> list[Path]:
    """Build labeled contact sheets from local <storage_dir>/thumbs/<sha256>.jpg."""
    fetch_state = json.loads((storage_dir / 'fetch.json').read_text(encoding='utf-8'))
    urls = fetch_state.get('urls', {})
    thumbs_dir = storage_dir / 'thumbs'

    items: list[tuple[str, str, str, Path]] = []
    with csv_path.open(encoding='utf-8', newline='') as handle:
        for row in csv.DictReader(handle):
            entry = urls.get(row['full']) or urls.get(row['view']) or {}
            sha = entry.get('sha256')
            if not sha:
                continue
            thumb = thumbs_dir / f'{sha}.jpg'
            if thumb.is_file():
                items.append((row['n'], row['date'][:4] or '?', row['title'], thumb))

    return _render_sheet_items(items, out_dir, cols=cols, rows_per_sheet=rows_per_sheet, cell_w=cell_w, cell_h=cell_h, label_h=label_h)


def build_contact_sheets_from_manifest(
    manifest_path: Path,
    thumbs_dir: Path,
    out_dir: Path,
    cols: int = 4,
    rows_per_sheet: int = 4,
    cell_w: int = 360,
    cell_h: int = 270,
    label_h: int = 44,
) -> list[Path]:
    """Build labeled contact sheets from a scratch manifest JSON and preview thumbnails before fetching."""
    records = json.loads(manifest_path.read_text(encoding='utf-8'))
    items: list[tuple[str, str, str, Path]] = []
    for rec in records:
        label = str(rec.get('label') or rec.get('id') or '').strip()
        if not label:
            continue
        thumb = Path(rec['thumb_path']) if rec.get('thumb_path') else (thumbs_dir / f'{label}.jpg')
        if not thumb.is_file():
            continue
        tag = str(rec.get('date') or rec.get('year') or rec.get('owner') or '?')[:14]
        title = str(rec.get('title') or label)
        items.append((label, tag, title, thumb))

    return _render_sheet_items(items, out_dir, cols=cols, rows_per_sheet=rows_per_sheet, cell_w=cell_w, cell_h=cell_h, label_h=label_h)


def _parse_bbox(raw: str) -> tuple[float, float, float, float]:
    parts = [float(part.strip()) for part in raw.split(',')]
    if len(parts) != 4:
        raise ValueError('Expected --bbox lat_min,lon_min,lat_max,lon_max')
    return parts[0], parts[1], parts[2], parts[3]


def main() -> None:
    global WIKIMEDIA_USER_AGENT
    parser = argparse.ArgumentParser(description='Harvest area candidates and render curation sheets.')
    parser.add_argument(
        '--user-agent',
        default='',
        help='Optional User-Agent override for Wikimedia Commons API requests',
    )
    sub = parser.add_subparsers(dest='cmd', required=True)

    p_com = sub.add_parser('commons', help='Harvest Wikimedia Commons geotagged candidates')
    p_com.add_argument('--bbox', default='', help='lat_min,lon_min,lat_max,lon_max')
    p_com.add_argument('--cache-json', default='', help='Existing Commons metadata JSON to reuse')
    p_com.add_argument('--out-cache-json', default='', help='Optional path to cache fetched metadata')
    p_com.add_argument('--out-csv', required=True)
    p_com.add_argument('--city', required=True)
    p_com.add_argument('--prefix', default='TRV')
    p_com.add_argument('--year-min', type=int, default=1940)
    p_com.add_argument('--year-max', type=int, default=2020)
    p_com.add_argument('--max-per-cell', type=int, default=2)
    p_com.add_argument('--max-per-artist', type=int, default=14)
    p_com.add_argument('--limit', type=int, default=155)

    p_fl = sub.add_parser('flickr-search', help='Search geotagged Flickr photos by bbox/years and download preview thumbs')
    p_fl.add_argument('--bbox', required=True, help='lat_min,lon_min,lat_max,lon_max')
    p_fl.add_argument('--out-manifest', required=True)
    p_fl.add_argument('--thumbs-dir', required=True)
    p_fl.add_argument('--year-min', type=int, default=1995)
    p_fl.add_argument('--year-max', type=int, default=2014)
    p_fl.add_argument('--grid', type=int, default=4)
    p_fl.add_argument('--pages', type=int, default=2)
    p_fl.add_argument('--terms', default='', help='Comma-separated text queries scoped inside --bbox')
    p_fl.add_argument('--max-per-owner', type=int, default=3)
    p_fl.add_argument('--pause-s', type=float, default=0.6)

    p_fe = sub.add_parser('flickr-enrich', help='Fetch per-photo geo/date/full-res metadata for Flickr manifest items')
    p_fe.add_argument('--manifest', required=True)
    p_fe.add_argument('--bbox', required=True, help='lat_min,lon_min,lat_max,lon_max')
    p_fe.add_argument('--exclude-bbox', action='append', default=[], help='Optional bbox(es) to exclude')
    p_fe.add_argument('--out-json', required=True)
    p_fe.add_argument('--out-csv', default='')
    p_fe.add_argument('--city', default='San Jose')
    p_fe.add_argument('--prefix', default='SJ')
    p_fe.add_argument('--year-min', type=int, default=1995)
    p_fe.add_argument('--year-max', type=int, default=2014)
    p_fe.add_argument('--min-accuracy', type=int, default=15)
    p_fe.add_argument('--max-per-cell', type=int, default=2)
    p_fe.add_argument('--max-per-owner', type=int, default=4)
    p_fe.add_argument('--pause-s', type=float, default=0.5)

    p_ra = sub.add_parser('roadarch', help='Parse a RoadsideArchitecture page for geotagged signs/buildings')
    p_ra.add_argument('--url', required=True)
    p_ra.add_argument('--bbox', required=True, help='lat_min,lon_min,lat_max,lon_max')
    p_ra.add_argument('--exclude-bbox', action='append', default=[], help='Optional bbox(es) to exclude')
    p_ra.add_argument('--prefix', default='RA')
    p_ra.add_argument('--out-manifest', required=True)
    p_ra.add_argument('--thumbs-dir', required=True)

    p_sh = sub.add_parser('sheets', help='Render 4x4 contact sheets from fetched thumbnails or scratch manifest')
    p_sh.add_argument('--csv', default='')
    p_sh.add_argument('--manifest', default='')
    p_sh.add_argument('--thumbs-dir', default='')
    p_sh.add_argument('--out-dir', required=True)
    p_sh.add_argument('--cols', type=int, default=4)
    p_sh.add_argument('--rows', type=int, default=4)

    args = parser.parse_args()
    if args.user_agent:
        WIKIMEDIA_USER_AGENT = args.user_agent
    if args.cmd == 'commons':
        if args.cache_json:
            records = json.loads(Path(args.cache_json).read_text(encoding='utf-8'))
        else:
            if not args.bbox:
                raise SystemExit('Provide either --bbox or --cache-json')
            stubs = tile_commons_geosearch(_parse_bbox(args.bbox))
            records = fetch_commons_metadata(stubs)
            if args.out_cache_json:
                Path(args.out_cache_json).write_text(json.dumps(records), encoding='utf-8')
        bbox = _parse_bbox(args.bbox) if args.bbox else None
        loc_filter = (
            (lambda rec: bbox[0] <= rec['lat'] <= bbox[2] and bbox[1] <= rec['lon'] <= bbox[3])
            if bbox else None
        )
        out_path = Path(args.out_csv)
        rows = select_commons_candidates(
            records,
            year_min=args.year_min,
            year_max=args.year_max,
            max_per_cell=args.max_per_cell,
            max_per_artist=args.max_per_artist,
            limit=args.limit,
            prefix=args.prefix,
            city=args.city,
            exclude_pages=load_existing_pages(ignore_names={out_path.name}),
            location_filter=loc_filter,
        )
        write_candidates_csv(out_path, rows)
        print(f'Wrote {len(rows)} Commons rows to {args.out_csv}')
    elif args.cmd == 'flickr-search':
        bbox = _parse_bbox(args.bbox)
        terms = tuple(t.strip() for t in args.terms.split(',') if t.strip())
        raw_items = search_flickr_bbox(
            bbox,
            year_min=args.year_min,
            year_max=args.year_max,
            grid=args.grid,
            pages=args.pages,
            terms=terms,
            max_per_owner=args.max_per_owner,
            pause_s=args.pause_s,
            exclude_pages=load_existing_pages(),
        )
        items = download_manifest_thumbs(raw_items, Path(args.thumbs_dir))
        out_m = Path(args.out_manifest)
        out_m.parent.mkdir(parents=True, exist_ok=True)
        out_m.write_text(json.dumps(items, indent=1), encoding='utf-8')
        print(f'Saved {len(items)} Flickr candidates (from {len(raw_items)} hits) to {out_m}')
    elif args.cmd == 'flickr-enrich':
        bbox = _parse_bbox(args.bbox)
        loc_filter = _make_box_exclude_filter([_parse_bbox(b) for b in args.exclude_bbox])
        manifest = json.loads(Path(args.manifest).read_text(encoding='utf-8'))
        existing_by_id: dict[str, dict] = {}
        out_json = Path(args.out_json)
        if out_json.is_file():
            for row in json.loads(out_json.read_text(encoding='utf-8')):
                existing_by_id[str(row['id'])] = row
        enriched: list[dict] = []
        for idx, item in enumerate(manifest, 1):
            pid = str(item['id'])
            det = existing_by_id.get(pid)
            if det is None:
                det = fetch_flickr_photo_details(item, pause_s=args.pause_s)
            if det is not None:
                for key in ('beauty', 'clean_title', 'reason'):
                    if key in item:
                        det[key] = item[key]
                enriched.append(det)
            if idx % 25 == 0:
                print(f'Enriched {idx}/{len(manifest)} Flickr items ({len(enriched)} valid)...', file=sys.stderr)
        out_json.parent.mkdir(parents=True, exist_ok=True)
        out_json.write_text(json.dumps(enriched, indent=1), encoding='utf-8')
        print(f'Enriched {len(enriched)}/{len(manifest)} valid Flickr items -> {out_json}')
        if args.out_csv:
            out_csv = Path(args.out_csv)
            rows = build_flickr_csv_rows(
                enriched,
                bbox=bbox,
                year_min=args.year_min,
                year_max=args.year_max,
                min_accuracy=args.min_accuracy,
                max_per_owner=args.max_per_owner,
                city=args.city,
                prefix=args.prefix,
                exclude_pages=load_existing_pages(ignore_names={out_csv.name}),
                location_filter=loc_filter,
            )
            write_candidates_csv(out_csv, rows)
            print(f'Wrote {len(rows)} rows to {out_csv}')
    elif args.cmd == 'roadarch':
        bbox = _parse_bbox(args.bbox)
        loc_filter = _make_box_exclude_filter([_parse_bbox(b) for b in args.exclude_bbox])
        raw_items = parse_roadarch_page(args.url, bbox=bbox, location_filter=loc_filter, prefix=args.prefix)
        items = download_manifest_thumbs(raw_items, Path(args.thumbs_dir))
        out_m = Path(args.out_manifest)
        out_m.parent.mkdir(parents=True, exist_ok=True)
        out_m.write_text(json.dumps(items, indent=1), encoding='utf-8')
        print(f'Saved {len(items)} RoadArch candidates to {out_m}')
    elif args.cmd == 'sheets':
        if args.manifest:
            if not args.thumbs_dir:
                raise SystemExit('Provide --thumbs-dir alongside --manifest')
            sheets = build_contact_sheets_from_manifest(
                Path(args.manifest), Path(args.thumbs_dir), Path(args.out_dir), cols=args.cols, rows_per_sheet=args.rows,
            )
        elif args.csv:
            sheets = build_contact_sheets(Path(args.csv), Path(args.out_dir), cols=args.cols, rows_per_sheet=args.rows)
        else:
            raise SystemExit('Provide either --csv or --manifest')
        print(f'Built {len(sheets)} contact sheets in {args.out_dir} ({args.cols}x{args.rows})')


if __name__ == '__main__':
    main()

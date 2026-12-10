"""
Human-readable time gaps, photo timestamps, and time-of-day comparisons for Rephoto, plus a pair page's Blink
speeds and slider scale. Standard library only, so the local ADB viewer and web server pages share the same wording.
"""
from datetime import date, datetime

# A pair's page: how often Blink and Space held flip, in milliseconds; rephoto-pair.js starts at 0.1 s and
# remembers the user's choice. The split's slider has a notch every 5% and a number every 25%.
FLIP_SPEEDS = [(1000, '1 s'), (500, '0.5 s'), (250, '0.25 s'), (150, '0.15 s'), (100, '0.1 s'), (50, '0.05 s')]
LINE_SCALE = [(f'{n / 100:g}', n if n % 25 == 0 else None) for n in range(0, 101, 5)]


def add_years(day: date, years: int) -> date:
    try:
        return day.replace(year=day.year + years)
    except ValueError:  # 29 February in a year without one
        return day.replace(year=day.year + years, day=28)


def since(old: date, new: date) -> tuple[int, int]:
    """Whole years from old to new, then the days after the last anniversary, as the app counts them
    (Format.since): from 29 February the year counts on 1 March."""
    years = new.year - old.year - ((new.month, new.day) < (old.month, old.day))
    return years, (new - add_years(old, years)).days


def span(old: date, new: date) -> str:
    """'10 years, 173 days'; '173 days' under a year."""
    years, days = since(old, new)
    day_text = '1 day' if days == 1 else f'{days:,} days'
    if years == 0:
        return day_text
    return f'{"1 year" if years == 1 else f"{years:,} years"}, {day_text}'


def gap_text(old: datetime, new: datetime) -> str:
    """How much later new is, at the level that means most: '40 s', '45 min', '1 h 20 min', '7 h',
    '3 days', '5 weeks', '14 months' or '8 years', rounded to the nearest."""
    seconds = abs((new - old).total_seconds())
    plural = lambda count, unit: f'{count:,} {unit}{"" if count == 1 else "s"}'  # noqa: E731
    if round(seconds) < 60:
        return f'{round(seconds)} s'
    minutes = round(seconds / 60)
    if minutes < 60:
        return f'{minutes} min'
    if minutes < 120:
        return f'1 h {minutes - 60} min' if minutes > 60 else '1 h'
    hours = round(seconds / 3600)
    if hours < 24:
        return f'{hours} h'
    days = round(seconds / 86400)
    if days < 14:
        return plural(days, 'day')
    if days < 56:
        return plural(round(days / 7), 'week')
    if days < 730:
        return plural(round(days / 30.44), 'month')
    return plural(round(days / 365.25), 'year')


def later_text(old: datetime, new: datetime) -> str:
    """'2 years, 334 days'; within a day, at the level that means most: '45 min'."""
    if abs((new - old).total_seconds()) < 86400:
        return gap_text(old, new)
    return span(old.date(), new.date())


def when_texts(old: datetime, new: datetime) -> tuple[str, str]:
    """When each photo was taken, at the level that tells them apart and places the latest: the years
    two years apart or more ('2018', '2026'); the months from eight weeks ('Mar 2025', 'Oct 2026'); the days from a
    day ('Oct 3', 'Oct 30, 2026', the old one's year only where it differs); under a day the date once, under the old
    photo, and the retake's only where it is another day."""
    seconds = abs((new - old).total_seconds())
    if seconds >= 730 * 86400:
        return str(old.year), str(new.year)
    if seconds >= 56 * 86400:
        return f'{old:%b %Y}', f'{new:%b %Y}'
    if seconds >= 86400:
        return (f'{old:%b} {old.day}' + (f', {old.year}' if old.year != new.year else ''),
                f'{new:%b} {new.day}, {new.year}')
    return f'{old:%b} {old.day}, {old.year}', '' if new.date() == old.date() else f'{new:%b} {new.day}'


def captions(old: datetime, new: datetime | None) -> tuple[str, str]:
    """The line under each photo, after its bold lead ('Old', or how much later): when, then the time of day by the
    clock: ('2018 · 16:36', '2021 · 15:19'); under a day ('Oct 30, 2026 · 16:05', '16:50')."""
    if new is None:
        return f'{old:%Y-%m-%d · %H:%M}', ''
    old_when, new_when = when_texts(old, new)
    return f'{old_when} · {old:%H:%M}', f'{new_when} · {new:%H:%M}' if new_when else f'{new:%H:%M}'


def time_of_day_text(then: datetime, now: datetime) -> str:
    """How the retake's time of day falls against the old photo's, by the clock, as the app says it:
    'matches' within the hour, else '7 h later' or '2 h earlier', the short way round midnight."""
    minutes = now.hour * 60 + now.minute - (then.hour * 60 + then.minute)
    if minutes > 720:
        minutes -= 1440
    if minutes < -720:
        minutes += 1440
    if abs(minutes) < 60:
        return 'matches'
    hours = int(abs(minutes) / 60 + 0.5)
    return f'{hours} h {"later" if minutes > 0 else "earlier"}'

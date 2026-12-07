#!/usr/bin/env python3
"""Calendar - GB: your own proxy. Python 3.9 or newer, standard library only.

    PORT=8080 PROXY_SECRET=my-secret python3 proxy.py

What the watch asks and what it gets back is in ../PROTOCOL.md.
"""
import calendar
import datetime as dt
import html
import json
import os
import re
import socket
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass, field
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from zoneinfo import ZoneInfo

UTC = dt.timezone.utc
DAY = 86400
TIMEOUT = 8
MAX_BYTES = 8 * 1024 * 1024
TITLE_MAX = 40
DESC_MAX = 80
# The day of an all-day event is not over everywhere on earth until 14 hours after its end in UTC
ALLDAY_SLACK = 14 * 3600

CALENDAR_URL = re.compile(r"https://calendar\.google\.com/calendar/ical/[A-Za-z0-9%._@~+\-]+/[A-Za-z0-9\-]+/[a-z]+\.ics")
HOLIDAY_URL = "https://calendar.google.com/calendar/ical/{}.{}%23holiday%40group.v.calendar.google.com/public/basic.ics"
WEEKDAYS = {day: i for i, day in enumerate(["MO", "TU", "WE", "TH", "FR", "SA", "SU"])}
PERIOD_DAYS = {"DAILY": 1, "WEEKLY": 7, "MONTHLY": 31, "YEARLY": 366}


@dataclass
class Event:
    start: dt.datetime = None   # local time in tz
    tz: dt.tzinfo = None        # None for an all-day event
    length: int = 0             # seconds
    uid: str = ""
    rrule: dict = None
    exdates: set = field(default_factory=set)
    replaces: int = None        # RECURRENCE-ID: the start of the occurrence this event replaces
    title: str = ""
    location: str = ""
    description: str = ""
    cancelled: bool = False


def number(value, default):
    try:
        return int(value)
    except (TypeError, ValueError):
        return default


def nth(items, pos):
    """items[pos] counted from 1, or from the end when negative. None when there is no such item."""
    i = pos - 1 if pos > 0 else pos
    return items[i] if pos and -len(items) <= i < len(items) else None


def unfold(ics):
    lines = []
    for line in ics.replace("\r\n", "\n").replace("\r", "\n").split("\n"):
        if line[:1] in (" ", "\t") and lines:
            lines[-1] += line[1:]
        elif line:
            lines.append(line)
    return lines


def split_line(line):
    """'DTSTART;TZID=Europe/Amsterdam:20261207T090000' -> ('DTSTART', {'TZID': 'Europe/Amsterdam'}, '20261207T090000')"""
    quoted = False
    for i, ch in enumerate(line):
        if ch == '"':
            quoted = not quoted
        elif ch == ":" and not quoted:
            break
    else:
        return line.upper(), {}, ""
    name, *params = line[:i].split(";")
    params = {key.upper(): value.strip('"') for key, _, value in (p.partition("=") for p in params)}
    return name.upper(), params, line[i + 1:]


def text(value, limit=TITLE_MAX):
    value = re.sub(r"\\([nN,;\\])", lambda m: " " if m[1] in "nN" else m[1], value)
    value = " ".join(value.split())
    return value if len(value) <= limit else value[:limit - 2].rstrip() + ".."


def plain(description):
    # Events made in Google's web calendar have HTML in their description
    description = re.sub(r"<br\s*/?>|</p>|</li>|</div>", r"\\n", description, flags=re.I)
    description = re.sub(r"<[^>]{0,300}>", "", description)
    return html.unescape(description).replace("\xa0", " ")


def zone(name, default):
    try:
        return ZoneInfo(name) if name else default
    except Exception:
        return default


def when(params, value, default_tz):
    """A DATE or DATE-TIME -> (local datetime, its zone). The zone is None for a date."""
    value = value.strip()
    if params.get("VALUE") == "DATE" or len(value) == 8:
        return dt.datetime.strptime(value[:8], "%Y%m%d"), None
    local = dt.datetime.strptime(value[:15], "%Y%m%dT%H%M%S")
    return local, UTC if value.endswith("Z") else zone(params.get("TZID"), default_tz)


def epoch(local, tz):
    return int(local.replace(tzinfo=tz or UTC).timestamp())


def duration(value):
    m = re.fullmatch(r"[+-]?P(?:(\d+)W)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?)?", value.strip().upper())
    if not m:
        return 0
    weeks, days, hours, minutes, seconds = (int(x or 0) for x in m.groups())
    return (weeks * 7 + days) * DAY + hours * 3600 + minutes * 60 + seconds


def parse(ics):
    lines = unfold(ics)
    cal_tz = UTC
    for line in lines:
        if line.upper().startswith("X-WR-TIMEZONE:"):
            cal_tz = zone(line.split(":", 1)[1].strip(), UTC)
            break
    events, props, depth = [], None, 0
    for line in lines:
        name, params, value = split_line(line)
        if name == "BEGIN":
            if props is not None:
                depth += 1  # a VALARM inside the event
            elif value.upper() == "VEVENT":
                props, depth = [], 0
        elif name == "END":
            if props is None:
                continue
            if depth:
                depth -= 1
            elif value.upper() == "VEVENT":
                event = make_event(props, cal_tz)
                if event:
                    events.append(event)
                props = None
        elif props is not None and depth == 0:
            props.append((name, params, value))
    return events


def make_event(props, cal_tz):
    ev, end, length = Event(), None, None
    try:
        for name, params, value in props:
            if name == "DTSTART":
                ev.start, ev.tz = when(params, value, cal_tz)
            elif name == "DTEND":
                end = when(params, value, cal_tz)
            elif name == "DURATION":
                length = duration(value)
            elif name == "UID":
                ev.uid = value
            elif name == "RRULE":
                ev.rrule = dict(p.split("=", 1) for p in value.upper().split(";") if "=" in p)
            elif name == "EXDATE":
                ev.exdates.update(epoch(*when(params, v, cal_tz)) for v in value.split(","))
            elif name == "RECURRENCE-ID":
                ev.replaces = epoch(*when(params, value, cal_tz))
            elif name == "SUMMARY":
                ev.title = text(value)
            elif name == "LOCATION":
                ev.location = text(value)
            elif name == "DESCRIPTION":
                ev.description = text(plain(value), DESC_MAX)
            elif name == "STATUS":
                ev.cancelled = value.upper() == "CANCELLED"
    except ValueError:
        return None
    if ev.start is None:
        return None
    if end is not None:
        end_local, end_tz = end
        if ev.tz is None or end_tz is None:
            length = int((end_local - ev.start).total_seconds())
        else:
            length = epoch(end_local, end_tz) - epoch(ev.start, ev.tz)
    elif length is None:
        length = DAY if ev.tz is None else 0
    ev.length = max(0, length)
    return ev


def by_numbers(rule, key):
    return [int(p) for p in rule.get(key, "").split(",") if re.fullmatch(r"[+-]?\d+", p)]


def by_weekdays(rule):
    """BYDAY=MO,3FR,-1SU -> [(0, 0), (3, 4), (-1, 6)]"""
    days = []
    for part in rule.get("BYDAY", "").split(","):
        m = re.fullmatch(r"([+-]?\d+)?(MO|TU|WE|TH|FR|SA|SU)", part)
        if m:
            days.append((int(m[1] or 0), WEEKDAYS[m[2]]))
    return days


def month_days(year, month, weekdays, monthdays, start_day):
    last = calendar.monthrange(year, month)[1]
    if not weekdays and not monthdays:
        return [dt.date(year, month, start_day)] if start_day <= last else []
    days = set(range(1, last + 1))
    if monthdays:
        days &= {d if d > 0 else last + 1 + d for d in monthdays}
    if weekdays:
        first_weekday = dt.date(year, month, 1).weekday()
        hits = set()
        for pos, weekday in weekdays:
            same = range(1 + (weekday - first_weekday) % 7, last + 1, 7)
            if pos == 0:
                hits.update(same)
            else:
                hits.add(nth(same, pos))
        days &= hits
    return [dt.date(year, month, d) for d in sorted(days)]


def occurrences(ev, lo, hi):
    """The local start times of a repeating event that may overlap lo..hi."""
    rule, start, tz = ev.rrule, ev.start, ev.tz
    freq = rule.get("FREQ")
    if freq not in PERIOD_DAYS:
        return []
    interval = max(1, number(rule.get("INTERVAL"), 1))
    count = number(rule.get("COUNT"), 0)
    until = None
    if rule.get("UNTIL"):
        local, until_tz = when({}, rule["UNTIL"], tz or UTC)
        # An UNTIL without a time includes that whole day
        until = epoch(local, until_tz or tz) + (DAY - 1 if until_tz is None else 0)
    weekdays, monthdays = by_weekdays(rule), by_numbers(rule, "BYMONTHDAY")
    months, setpos = by_numbers(rule, "BYMONTH"), by_numbers(rule, "BYSETPOS")
    week_start = WEEKDAYS.get(rule.get("WKST"), 0)
    first, time_of_day = start.date(), start.time()

    def period(n):
        """The dates of the n-th period of the rule, and the day that period begins."""
        if freq == "DAILY":
            day = first + dt.timedelta(days=n * interval)
            match = ((not weekdays or day.weekday() in [wd for _, wd in weekdays])
                     and (not months or day.month in months)
                     and (not monthdays or day.day in monthdays))
            return [day] if match else [], day
        if freq == "WEEKLY":
            begin = first - dt.timedelta(days=(first.weekday() - week_start) % 7) + dt.timedelta(weeks=n * interval)
            offsets = sorted((wd - week_start) % 7 for _, wd in weekdays) if weekdays else [(first.weekday() - week_start) % 7]
            days = [begin + dt.timedelta(days=offset) for offset in offsets]
            return [d for d in days if not months or d.month in months], begin
        if freq == "MONTHLY":
            year, month = divmod(first.year * 12 + first.month - 1 + n * interval, 12)
            begin = dt.date(year, month + 1, 1)
            if months and begin.month not in months:
                return [], begin
            return month_days(year, month + 1, weekdays, monthdays, first.day), begin
        year = first.year + n * interval
        days = [d for month in months or [first.month] for d in month_days(year, month, weekdays, monthdays, first.day)]
        return sorted(days), dt.date(year, 1, 1)

    skip = 0
    gap = lo - ev.length - epoch(start, tz)
    if not count and gap > 0:
        # Without a COUNT there is no need to walk through the past
        skip = max(0, gap // (PERIOD_DAYS[freq] * DAY * interval) - 1)
    starts, made = [], 0
    for n in range(skip, skip + 20000):
        days, begin = period(n)
        if setpos:
            days = sorted({nth(days, pos) for pos in setpos} - {None})
        for day in days:
            local = dt.datetime.combine(day, time_of_day)
            if local < start:
                continue
            t = epoch(local, tz)
            if until is not None and t > until:
                return starts
            made += 1
            if t + ev.length >= lo and t <= hi:
                starts.append(local)
            if made == count or t > hi:
                return starts
        if epoch(dt.datetime.combine(begin, time_of_day), tz) > hi:
            break
    return starts


def events(ics, lo, hi, allday):
    """[start, end, all-day, title, location, description] of every event that runs between lo and hi."""
    found = parse(ics)
    replaced = {(ev.uid, ev.replaces) for ev in found if ev.replaces is not None}
    out = []
    for ev in found:
        is_allday = ev.tz is None
        if ev.cancelled or (is_allday and not allday):
            continue
        slack = ALLDAY_SLACK if is_allday else 0
        repeats = ev.rrule and ev.replaces is None
        try:
            starts = occurrences(ev, lo - slack, hi) if repeats else [ev.start]
        except (ValueError, OverflowError):
            continue  # one event with a broken rule doesn't take the calendar down
        for local in starts:
            t = epoch(local, ev.tz)
            if repeats and (t in ev.exdates or (ev.uid, t) in replaced):
                continue
            if t <= hi and t + ev.length + slack >= lo:
                out.append([t, t + ev.length, int(is_allday), ev.title, ev.location, ev.description])
    out.sort(key=lambda e: (e[0], -e[2], e[1]))
    return out


def fetch(url):
    """-> (200, the calendar) or (the error status for the watch, "")"""
    test_feed = os.environ.get("ICAL_TEST_FEED")
    if test_feed:
        return 200, Path(test_feed).read_text(encoding="utf-8")
    request = urllib.request.Request(url, headers={"User-Agent": "CalendarGBProxy/1.0", "Accept": "text/calendar"})
    try:
        with urllib.request.urlopen(request, timeout=TIMEOUT) as response:
            data = response.read(MAX_BYTES + 1)
            if len(data) > MAX_BYTES:
                return 413, ""
            # Google sends a wrong address on to a login page
            if not CALENDAR_URL.fullmatch(response.geturl()):
                return 404, ""
            return 200, data.decode("utf-8", "replace")
    except urllib.error.HTTPError as err:
        return (404 if err.code in (400, 401, 403, 404, 410) else 502), ""
    except socket.timeout:
        return 504, ""
    except Exception:
        return 502, ""


def holiday_url(country, language):
    here = Path(__file__).resolve().parent
    path = next((p for p in (here / "holidays.json", here.parent / "holidays.json") if p.exists()), None)
    if path is None:
        return None
    table = json.loads(path.read_text(encoding="utf-8"))
    code, own_country = table["languages"].get(str(number(language, 0)), ["en", "usa"])
    countries, n = table["countries"], number(country, 0)
    return HOLIDAY_URL.format(code, countries[n - 1] if 0 < n <= len(countries) else own_country)


def no_observances(ics):
    # Observances (Black Friday, the clock change) have a second line in their description, holidays do not
    parts = re.split(r"(?=BEGIN:VEVENT)", re.sub(r"\r?\n[ \t]", "", ics))
    return "".join(p for p in parts if not re.search(r"^DESCRIPTION[^:\n]*:.*\\n", p, re.M))


def to_json(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def error(status):
    return status, to_json({"err": status})


def fit(found, size):
    """The events that fit in size bytes, and the start of the first one left out (0: none were)."""
    out, used = [], 16
    for i, e in enumerate(found):
        n = len(to_json(e)) + 1
        if used + n > size:
            # The first 3 always go, if need be without their description. Events with the same start
            # stay together, because the next page begins at a start time.
            if i >= 3 and e[0] != out[-1][0]:
                return out, e[0]
            if i < 3:
                e = e[:5] + [""]
                n = len(to_json(e)) + 1
        out.append(e)
        used += n
    return out, 0


def answer(q):
    """The query of one request as a dict -> (status, body)."""
    secret = os.environ.get("PROXY_SECRET")
    if secret and q.get("t") != secret:
        return error(403)
    now = int(time.time())
    start = number(q.get("s"), now)
    end = number(q.get("e"), now + 366 * DAY)
    size = max(700, min(7000, number(q.get("mem"), 15000) // 5))
    holidays = "hd" in q

    if holidays:
        url = holiday_url(q["hd"], q.get("l"))
        if url is None:
            return error(404)
    else:
        url = q.get("u", "").strip()
        if not CALENDAR_URL.fullmatch(url):
            return error(400)

    status, ics = fetch(url)
    if status == 200 and "BEGIN:VCALENDAR" not in ics[:2000].upper():
        status = 422
    if status != 200:
        return error(status)
    if holidays:
        ics = no_observances(ics)
    try:
        found = events(ics, start, end, holidays or q.get("a") != "0")
    except Exception:
        return error(422)

    if q.get("c") == "1":
        found = [e for e in found if start <= e[0] < end]
    else:
        found = [e for e in found if e[0] < end and e[1] + (ALLDAY_SLACK if e[2] else 0) > start]
    page, next_start = fit(found, size)
    return 200, to_json({"e": page, "x": next_start})


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass  # the request holds the secret calendar address

    def do_GET(self):
        status, body = answer(dict(urllib.parse.parse_qsl(urllib.parse.urlsplit(self.path).query)))
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


if __name__ == "__main__":
    port = int(os.environ.get("PORT", 8080))
    print(f"Calendar - GB proxy on port {port}", file=sys.stderr)
    ThreadingHTTPServer(("", port), Handler).serve_forever()

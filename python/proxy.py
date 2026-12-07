#!/usr/bin/env python3
"""Calendar - GB: your own proxy, in Python (3.9 or newer, no packages needed).

    python3 proxy.py            listens on port 8080 (PORT=... for another one)

The watch asks this script for a part of a Google Calendar, the script fetches the calendar's secret
iCal address from Google and answers with the events as a small piece of JSON. See ../PROTOCOL.md.

Settings (environment variables, all optional):
    PORT            the port to listen on (8080)
    PROXY_SECRET    when set, a request must carry t=<this>: put ?t=<this> behind the address in the app
    ICAL_TEST_FEED  tests only: a file that is read in place of the address (see ../test)
"""
import calendar
import datetime as dt
import html
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from zoneinfo import ZoneInfo

UTC = dt.timezone.utc
TIMEOUT = 8.0                   # seconds to wait for Google
MAX_BYTES = 8 * 1024 * 1024     # a bigger calendar is refused (413)
BYTES_MIN, BYTES_MAX, BYTES_DEFAULT = 700, 7000, 3000  # the size of an answer
MEM_SHARE = 5                   # an answer may take 1/5 of the watch's free memory (mem)
FIRST = 3                       # the first events always go, without their description when it is tight
TEXT_MAX = 40                   # title / location characters
DESC_MAX = 80                   # description characters
ALLDAY_SLACK = 14 * 3600        # an all-day event still runs somewhere on earth this long after its UTC end
DAY = 86400

# Only Google's own calendar addresses are ever fetched
URL = re.compile(r"^https://calendar\.google\.com/calendar/ical/[A-Za-z0-9%._@~+\-]+/[A-Za-z0-9\-]+/[a-z]+\.ics$")
HOLIDAY = "https://calendar.google.com/calendar/ical/%s.%s%%23holiday%%40group.v.calendar.google.com/public/basic.ics"
_WD = {"MO": 0, "TU": 1, "WE": 2, "TH": 3, "FR": 4, "SA": 5, "SU": 6}


def clamp(v, lo, hi, default):
    """v as a whole number between lo and hi, default when it is not a number."""
    try:
        return max(lo, min(hi, int(v)))
    except (TypeError, ValueError):
        return default


# --- iCal text -> events ---------------------------------------------------------------------------

def unfold(text):
    """Content lines: a line starting with a space or tab continues the one before."""
    out = []
    for line in text.replace("\r\n", "\n").replace("\r", "\n").split("\n"):
        if line[:1] in (" ", "\t") and out:
            out[-1] += line[1:]
        elif line:
            out.append(line)
    return out


def split_line(line):
    """'DTSTART;TZID=Europe/Amsterdam:2026...' -> ('DTSTART', {'TZID': 'Europe/Amsterdam'}, '2026...')."""
    q = False
    for i, ch in enumerate(line):
        if ch == '"':
            q = not q
        elif ch == ":" and not q:
            head, value = line[:i], line[i + 1:]
            break
    else:
        return line.upper(), {}, ""
    parts = head.split(";")
    params = {}
    for p in parts[1:]:
        k, _, v = p.partition("=")
        params[k.upper()] = v.strip('"')
    return parts[0].upper(), params, value


def text(v, n=TEXT_MAX):
    """Unescape and flatten a TEXT value, cut to n characters."""
    v = re.sub(r"\\([nN,;\\])", lambda m: " " if m.group(1) in "nN" else m.group(1), v)
    v = " ".join(v.split())
    return v if len(v) <= n else v[:n - 2].rstrip() + ".."


def plain(v):
    """A description as plain text: Google sends HTML for events made on the web."""
    v = re.sub(r"<br\s*/?>|</p>|</li>|</div>", "\\n", v, flags=re.I)
    v = re.sub(r"<[^>]{0,300}>", "", v)
    return html.unescape(v).replace("\xa0", " ")


def zone(name, default):
    try:
        return ZoneInfo(name) if name else default
    except Exception:
        return default


def when(params, value, default_tz):
    """A DATE or DATE-TIME -> (naive local datetime, tz or None for all-day). UTC times get tz UTC."""
    value = value.strip()
    if params.get("VALUE") == "DATE" or len(value) == 8:
        return dt.datetime.strptime(value[:8], "%Y%m%d"), None
    d = dt.datetime.strptime(value[:15], "%Y%m%dT%H%M%S")
    if value.endswith("Z"):
        return d, UTC
    return d, zone(params.get("TZID"), default_tz)


def epoch(d, tz):
    """Naive local datetime in tz -> epoch seconds. All-day (tz None): as UTC."""
    return int(d.replace(tzinfo=tz or UTC).timestamp())


def parse(ics):
    """-> (events, calendar tz). An event: dict with start, end (naive), tz, uid, rrule, exdates, rid, title, loc."""
    lines = unfold(ics)
    cal_tz = UTC
    for ln in lines:
        if ln.upper().startswith("X-WR-TIMEZONE:"):
            cal_tz = zone(ln.split(":", 1)[1].strip(), UTC)
            break
    events, ev, depth = [], None, 0
    for ln in lines:
        name, params, value = split_line(ln)
        if name == "BEGIN":
            if value.upper() == "VEVENT" and ev is None:
                ev = {"raw": [], "depth": 0}
            elif ev is not None:
                ev["depth"] += 1  # VALARM inside
            continue
        if name == "END":
            if ev is not None:
                if ev["depth"] > 0:
                    ev["depth"] -= 1
                elif value.upper() == "VEVENT":
                    e = _event(ev["raw"], cal_tz)
                    if e:
                        events.append(e)
                    ev = None
            continue
        if ev is not None and ev["depth"] == 0:
            ev["raw"].append((name, params, value))
    return events, cal_tz


def _event(raw, cal_tz):
    e = {"uid": "", "rrule": None, "exdates": set(), "rid": None, "title": "", "loc": "", "desc": "", "end": None, "dur": None}
    start = None
    try:
        for name, params, value in raw:
            if name == "DTSTART":
                start = when(params, value, cal_tz)
            elif name == "DTEND":
                e["end"] = when(params, value, cal_tz)
            elif name == "DURATION":
                e["dur"] = duration(value)
            elif name == "UID":
                e["uid"] = value
            elif name == "RRULE":
                e["rrule"] = dict(p.split("=", 1) for p in value.upper().split(";") if "=" in p)
            elif name == "EXDATE":
                for v in value.split(","):
                    d, tz = when(params, v, cal_tz)
                    e["exdates"].add(epoch(d, tz))
            elif name == "RECURRENCE-ID":
                d, tz = when(params, value, cal_tz)
                e["rid"] = epoch(d, tz)
            elif name == "SUMMARY":
                e["title"] = text(value)
            elif name == "LOCATION":
                e["loc"] = text(value)
            elif name == "DESCRIPTION":
                e["desc"] = text(plain(value), DESC_MAX)
            elif name == "STATUS" and value.upper() == "CANCELLED":
                e["cancelled"] = True
    except (ValueError, OverflowError):
        return None
    if start is None:
        return None
    e["start"], e["tz"] = start
    # Length in seconds: the real time from start to end. All-day (or one end without a time): whole days
    if e["end"] is not None:
        e["len"] = int((e["end"][0] - e["start"]).total_seconds()) if e["end"][1] is None or e["tz"] is None \
            else epoch(*e["end"]) - epoch(e["start"], e["tz"])
    elif e["dur"] is not None:
        e["len"] = e["dur"]
    else:
        e["len"] = 86400 if e["tz"] is None else 0
    if e["len"] < 0:
        e["len"] = 0
    return e


def duration(v):
    m = re.match(r"^([+-])?P(?:(\d+)W)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?)?$", v.strip().upper())
    if not m:
        return 0
    w, d, h, mi, s = (int(x or 0) for x in m.groups()[1:])
    return (w * 7 + d) * 86400 + h * 3600 + mi * 60 + s


# --- Repeating events ------------------------------------------------------------------------------

def _byday(rule):
    out = []
    for p in rule.get("BYDAY", "").split(","):
        m = re.match(r"^([+-]?\d+)?(MO|TU|WE|TH|FR|SA|SU)$", p)
        if m:
            out.append((int(m.group(1)) if m.group(1) else 0, _WD[m.group(2)]))
    return out


def _ints(rule, key):
    out = []
    for p in rule.get(key, "").split(","):
        try:
            out.append(int(p))
        except ValueError:
            pass
    return out


def _month_days(y, m, byday, bymonthday, start_day):
    """Days of month m that match (BYDAY with or without a position, BYMONTHDAY), sorted."""
    last = calendar.monthrange(y, m)[1]
    days = None
    if bymonthday:
        days = {d if d > 0 else last + 1 + d for d in bymonthday}
        days = {d for d in days if 1 <= d <= last}
    if byday:
        hit = set()
        for pos, wd in byday:
            same = [d for d in range(1, last + 1) if dt.date(y, m, d).weekday() == wd]
            if pos == 0:
                hit.update(same)
            elif -len(same) <= pos <= len(same):
                hit.add(same[pos - 1] if pos > 0 else same[pos])
        days = hit if days is None else days & hit
    if days is None:
        days = {start_day} if start_day <= last else set()
    return sorted(days)


def _setpos(items, rule):
    pos = _ints(rule, "BYSETPOS")
    if not pos:
        return items
    out = []
    for p in pos:
        if 1 <= p <= len(items):
            out.append(items[p - 1])
        elif -len(items) <= p <= -1:
            out.append(items[p])
    return sorted(set(out))


def occurrences(e, lo, hi):
    """Start times (naive, in the event's zone) of a repeating event whose occurrence may overlap [lo, hi] (epoch)."""
    rule, start, tz = e["rrule"], e["start"], e["tz"]
    freq = rule.get("FREQ")
    interval = max(1, clamp(rule.get("INTERVAL"), 1, 10000, 1))
    count = clamp(rule.get("COUNT"), 1, 100000, 0)
    until = None
    if rule.get("UNTIL"):
        try:
            d, utz = when({}, rule["UNTIL"], tz or UTC)
            # A date-only UNTIL includes that whole day
            until = epoch(d, utz if utz else (tz or UTC)) + (86399 if utz is None else 0)
        except ValueError:
            pass
    byday, bymonthday, bymonth = _byday(rule), _ints(rule, "BYMONTHDAY"), _ints(rule, "BYMONTH")
    wkst = _WD.get(rule.get("WKST", "MO"), 0)
    tod = start.time()
    out, made, steps = [], 0, 0

    def emit(day):
        """One candidate date: False when the rule is over."""
        nonlocal made
        d = dt.datetime.combine(day, tod)
        if d < start:
            return True
        t = epoch(d, tz)
        if until is not None and t > until:
            return False
        made += 1
        if t + e["len"] >= lo and t <= hi:
            out.append(d)
        if count and made >= count:
            return False
        return t <= hi

    day0 = start.date()
    # Without COUNT the past can be skipped: jump whole periods to just before lo
    skip = 0
    if not count:
        gap = lo - e["len"] - epoch(start, tz)
        if gap > 0:
            per = {"DAILY": 86400, "WEEKLY": 7 * 86400, "MONTHLY": 31 * 86400, "YEARLY": 366 * 86400}.get(freq, 0)
            if per:
                skip = max(0, int(gap // (per * interval)) - 1)
    n = skip
    while steps < 20000:
        steps += 1
        if freq == "DAILY":
            day = day0 + dt.timedelta(days=n * interval)
            ok = (not byday or day.weekday() in [w for _, w in byday]) and (not bymonth or day.month in bymonth) \
                and (not bymonthday or day.day in bymonthday)
            if ok and not emit(day):
                break
            if not ok and epoch(dt.datetime.combine(day, tod), tz) > hi:
                break
        elif freq == "WEEKLY":
            week = day0 - dt.timedelta(days=(day0.weekday() - wkst) % 7) + dt.timedelta(weeks=n * interval)
            wds = sorted(((w - wkst) % 7 for _, w in byday)) if byday else [(day0.weekday() - wkst) % 7]
            days = [week + dt.timedelta(days=w) for w in wds]
            days = [d for d in days if not bymonth or d.month in bymonth]
            if not all(emit(d) for d in _setpos(days, rule)):
                break
            if epoch(dt.datetime.combine(week, tod), tz) > hi:
                break
        elif freq == "MONTHLY":
            mi = day0.year * 12 + day0.month - 1 + n * interval
            y, m = divmod(mi, 12)
            m += 1
            days = [] if bymonth and m not in bymonth else [dt.date(y, m, d) for d in _month_days(y, m, byday, bymonthday, day0.day)]
            if not all(emit(d) for d in _setpos(days, rule)):
                break
            if epoch(dt.datetime(y, m, 1), tz) > hi:
                break
        elif freq == "YEARLY":
            y = day0.year + n * interval
            if y > 9000:
                break
            days = []
            for m in (bymonth or [day0.month]):
                if byday or bymonthday or bymonth:
                    # BYDAY with a position and no BYMONTH counts within the year; rare, treated per start month
                    days += [dt.date(y, m, d) for d in _month_days(y, m, byday, bymonthday, day0.day)]
                elif day0.day <= calendar.monthrange(y, m)[1]:
                    days.append(dt.date(y, m, day0.day))
            if not all(emit(d) for d in _setpos(sorted(days), rule)):
                break
            if epoch(dt.datetime(y, 1, 1), tz) > hi:
                break
        else:
            break
        n += 1
    return out


def events(ics, lo, hi, allday):
    """All events that run or start between lo and hi (epoch), by start."""
    evs, _ = parse(ics)
    # Changed single occurrences replace the one the rule gives: (uid, original start)
    moved = {(e["uid"], e["rid"]) for e in evs if e["rid"] is not None}
    out = []
    for e in evs:
        ad = e["tz"] is None
        if (ad and not allday) or e.get("cancelled"):
            continue
        slack = ALLDAY_SLACK if ad else 0
        if e["rrule"] and e["rid"] is None:
            starts = occurrences(e, lo - slack, hi)
        else:
            starts = [e["start"]]
        for s in starts:
            t = epoch(s, e["tz"])
            if e["rrule"] and e["rid"] is None and (t in e["exdates"] or (e["uid"], t) in moved):
                continue
            end = t + e["len"]
            if t > hi or end + slack <= lo:
                continue
            out.append([t, end, 1 if ad else 0, e["title"], e["loc"], e["desc"]])
    out.sort(key=lambda x: (x[0], -x[2], x[1]))
    return out


# --- Fetching --------------------------------------------------------------------------------------

def fetch(url):
    """-> (status, text): 200 and the calendar, or the status for the watch (404 address refused,
    413 too big, 502 Google down, 504 too slow)."""
    test = os.environ.get("ICAL_TEST_FEED")
    if test:
        with open(test, encoding="utf-8") as f:
            return 200, f.read()
    req = urllib.request.Request(url, headers={"User-Agent": "CalendarGBProxy/1.0", "Accept": "text/calendar"})
    try:
        with urllib.request.urlopen(req, timeout=TIMEOUT) as r:
            data = r.read(MAX_BYTES + 1)
            if len(data) > MAX_BYTES:
                return 413, ""
            # Sent on to another page (a login page): not a calendar
            if not URL.match(r.geturl()):
                return 404, ""
            return 200, data.decode("utf-8", "replace")
    except urllib.error.HTTPError as x:
        return (404 if x.code in (400, 401, 403, 404, 410) else 502), ""
    except TimeoutError:
        return 504, ""
    except Exception:
        return 502, ""


# --- Holidays --------------------------------------------------------------------------------------

def holiday_url(country, lang):
    """The address of Google's public holiday calendar for the app's country and language numbers, None
    without holidays.json (next to this script or one folder up)."""
    here = os.path.dirname(os.path.abspath(__file__))
    for path in (os.path.join(here, "holidays.json"), os.path.join(here, "..", "holidays.json")):
        if os.path.exists(path):
            with open(path, encoding="utf-8") as f:
                table = json.load(f)
            code, own = table["languages"].get(str(clamp(lang, 0, 1 << 30, 0)), ["en", "usa"])
            c = clamp(country, 0, len(table["countries"]), 0)
            return HOLIDAY % (code, table["countries"][c - 1] if c else own)
    return None


def no_observances(ics):
    """The holiday calendar without its observances (Black Friday, the clock change): their description
    has a second line, a public holiday's has one."""
    parts = re.split(r"(?=BEGIN:VEVENT)", re.sub(r"\r?\n[ \t]", "", ics))
    return "".join(x for x in parts if not re.search(r"^DESCRIPTION[^:\n]*:.*\\n", x, re.M))


# --- One request -----------------------------------------------------------------------------------

def trim(ev, size):
    """-> (the first events that fit in size bytes of JSON, the start of the first one left out or 0).
    The first FIRST always go, without description when that helps. Events with the same start stay
    together, so the next page can go on from that start."""
    out, used = [], 16
    for i, e in enumerate(ev):
        b = len(to_json(e)) + 1
        if used + b > size:
            if i >= FIRST and e[0] != out[-1][0]:
                return out, e[0]
            if i < FIRST:
                e = e[:5] + [""]
                b = len(to_json(e)) + 1
        out.append(e)
        used += b
    return out, 0


def to_json(v):
    return json.dumps(v, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def answer(q):
    """One request (q: the query as a dict) -> (status, body as bytes)."""
    secret = os.environ.get("PROXY_SECRET", "")
    if secret and q.get("t", "") != secret:
        return 403, b'{"err":403}'
    now = int(time.time())
    start = clamp(q.get("s"), 0, 1 << 40, now)
    end = clamp(q.get("e"), 0, 1 << 40, now + 366 * DAY)
    follow_up = q.get("c") == "1"
    allday = q.get("a", "1") != "0"
    size = clamp(q.get("mem"), 0, 1 << 30, BYTES_DEFAULT * MEM_SHARE) // MEM_SHARE
    size = max(BYTES_MIN, min(BYTES_MAX, size))

    if "hd" in q:
        url, allday = holiday_url(q.get("hd"), q.get("l")), True
        if url is None:
            return 404, b'{"err":404}'
    else:
        url = q.get("u", "").strip()
        if not URL.match(url) or len(url) >= 400:
            return 400, b'{"err":400}'

    status, ics = fetch(url)
    if status == 200 and "BEGIN:VCALENDAR" not in ics[:2000].upper():
        status = 422
    if status != 200:
        return status, to_json({"err": status})
    if "hd" in q:
        ics = no_observances(ics)
    try:
        ev = events(ics, start, end, allday)
    except Exception:
        return 422, b'{"err":422}'
    # A first page: what runs at start or begins after it. A follow-up page: what begins from start on
    if follow_up:
        ev = [e for e in ev if start <= e[0] < end]
    else:
        ev = [e for e in ev if e[0] < end and e[1] + (ALLDAY_SLACK if e[2] else 0) > start]
    part, nxt = trim(ev, size)
    return 200, to_json({"e": part, "x": nxt})


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass  # no log: the request line holds the secret address

    def do_GET(self):
        query = urllib.parse.urlparse(self.path).query
        status, body = answer({k: v[0] for k, v in urllib.parse.parse_qs(query).items()})
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


if __name__ == "__main__":
    port = int(os.environ.get("PORT", "8080"))
    print("Calendar - GB proxy on port %d" % port, file=sys.stderr)
    ThreadingHTTPServer(("0.0.0.0", port), Handler).serve_forever()

#!/usr/bin/env python3
"""Checks a proxy against the test calendar: every implementation has to give the same events.

    1. Start the proxy with ICAL_TEST_FEED=<this folder>/fixture.ics (it then reads that file, not Google)
    2. python3 conformance.py http://127.0.0.1:8080/

    python3 conformance.py --make    writes expected.json from the Python proxy (../python/proxy.py)
"""
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
U = "https://calendar.google.com/calendar/ical/someone%40gmail.com/private-0123456789abcdef/basic.ics"
T0 = 1796601600  # 7 December 2026 00:00 UTC
DAY = 86400
# name -> the query of the first page
CASES = {
    "two weeks": {"u": U, "s": T0, "e": T0 + 14 * DAY, "mem": 12000},
    "two weeks, small pages": {"u": U, "s": T0, "e": T0 + 14 * DAY, "mem": 3500},
    "two weeks, no all-day": {"u": U, "s": T0, "e": T0 + 14 * DAY, "a": 0, "mem": 35000},
    "a year": {"u": U, "s": T0, "e": T0 + 366 * DAY, "mem": 35000},
    "the past": {"u": U, "s": T0 - 92 * DAY, "e": T0 - 60, "mem": 20000},
    "one day": {"u": U, "s": T0 + 3 * DAY + 36000, "e": T0 + 4 * DAY, "mem": 20000},
    "far ahead": {"u": U, "s": T0 + 1500 * DAY, "e": T0 + 1560 * DAY, "mem": 35000},
    # 16 December 15:00 UTC: an event without an end starts there, and a next page may start there too
    "a next page from an event without an end": {"u": U, "s": T0 + 9 * DAY + 54000, "e": T0 + 10 * DAY, "c": 1, "mem": 20000},
    "holidays": {"hd": 7, "l": 8389354, "s": T0, "e": T0 + 30 * DAY, "mem": 35000},
}
ERRORS = {
    "no address": ({"s": T0}, 400),
    "not a Google address": ({"u": "https://example.com/calendar/ical/a/b/basic.ics"}, 400),
}


def get(base, query):
    url = base + ("&" if "?" in base else "?") + urllib.parse.urlencode(query)
    try:
        with urllib.request.urlopen(url, timeout=30) as r:
            return r.status, r.read()
    except urllib.error.HTTPError as x:
        return x.code, x.read()


def pages(fetch, query):
    """All pages of a query -> (events, problems)."""
    out, problems, q = [], [], dict(query)
    size = max(700, min(7000, int(query.get("mem", 15000)) // 5))
    for n in range(200):
        status, body = fetch(q)
        if status != 200:
            return out, ["page %d: status %d" % (n + 1, status)]
        try:
            j = json.loads(body.decode("utf-8"))
            ev, nxt = j["e"], j["x"]
        except Exception as x:
            return out, ["page %d: not the JSON that is expected (%s)" % (n + 1, x)]
        if len(body) > size and len(ev) > 3:
            problems.append("page %d: %d bytes, more than the %d allowed" % (n + 1, len(body), size))
        if nxt and not ev:
            problems.append("page %d: no events but a next page" % (n + 1))
        out += ev
        if not nxt:
            return out, problems
        q = dict(query, s=nxt, c=1)
    return out, problems + ["more than 200 pages"]


def main():
    if sys.argv[1:2] == ["--make"]:
        sys.path.insert(0, os.path.join(HERE, "..", "python"))
        os.environ["ICAL_TEST_FEED"] = os.path.join(HERE, "fixture.ics")
        import proxy
        fetch = lambda q: proxy.answer({k: str(v) for k, v in q.items()})
        expected = {}
        for name, query in CASES.items():
            expected[name], problems = pages(fetch, query)
            assert not problems, (name, problems)
            print("%-26s %d events" % (name, len(expected[name])))
        with open(os.path.join(HERE, "expected.json"), "w", encoding="utf-8") as f:
            json.dump(expected, f, ensure_ascii=False, indent=1)
        return 0
    if len(sys.argv) < 2:
        print(__doc__)
        return 2
    base = sys.argv[1]
    with open(os.path.join(HERE, "expected.json"), encoding="utf-8") as f:
        expected = json.load(f)
    failed = 0
    for name, query in CASES.items():
        got, problems = pages(lambda q: get(base, q), query)
        if got != expected[name]:
            problems.append("%d events, expected %d" % (len(got), len(expected[name])))
            for a, b in zip(got + [None] * len(expected[name]), expected[name] + [None] * len(got)):
                if a != b:
                    problems.append("first difference:\n      got      %s\n      expected %s" % (json.dumps(a, ensure_ascii=False), json.dumps(b, ensure_ascii=False)))
                    break
        print("%s  %s" % ("ok  " if not problems else "FAIL", name))
        for p in problems:
            print("    " + p)
        failed += bool(problems)
    for name, (query, want) in ERRORS.items():
        status, _ = get(base, query)
        print("%s  %s" % ("ok  " if status == want else "FAIL", name))
        if status != want:
            print("    status %d, expected %d" % (status, want))
            failed += 1
    print("\n%s" % ("All good" if not failed else "%d failed" % failed))
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())

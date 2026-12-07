# What the watch asks and what the proxy answers

Every version in this project does the same thing. When in doubt, the test in `test/` decides.

## The request

One `GET` on the address you set in the app, with these query parameters:

| Parameter | Meaning | Default |
|---|---|---|
| `u` | The calendar's secret address in iCal format. Only `https://calendar.google.com/calendar/ical/.../....ics` is accepted | required |
| `s` | Start of the time asked for, in seconds since 1970 (UTC) | now |
| `e` | End of the time asked for | now + 366 days |
| `c` | `1`: a follow-up page (see Pages) | `0` |
| `a` | `0`: leave all-day events out | `1` |
| `mem` | The watch's free memory in bytes. An answer may be 1/5 of it, at least 700 and at most 7000 bytes | 15000 |
| `t` | Your own secret, when you set one: what you put behind `?t=` in the app | |
| `hd`, `l` | Holidays: the app's country number and the watch's language number, in place of `u` (see Holidays) | |
| `w`, `p`, `m`, `z` | The watch model, PRO, a sync by hand, "plain answer please". A proxy of your own can ignore them | |

## The answer

Status 200 and JSON, UTF-8, not compressed:

```json
{"e":[[1796634000,1796637600,0,"Title","Place","Description"]],"x":0}
```

- `e`: the events, sorted by start. Each one is `[start, end, all-day (0 or 1), title, place, description]`.
  Start and end are seconds since 1970. An all-day event starts at 00:00 UTC of its first day and ends at 00:00 UTC
  of the day after its last one; the watch shows it as its own days.
- `x`: `0` when this was all, else the start time for the next page.
- Title and place are cut to 40 characters, the description to 80; a cut text ends with `..`. Line breaks become
  spaces, HTML in a description is taken out.
- Sorting: by start, then all-day events first, then by end.

When it goes wrong: a status and `{"err":<status>}`.

| Status | Meaning |
|---|---|
| 400 | `u` is missing or not a Google calendar address |
| 403 | Wrong or missing `t` |
| 404 | Google refuses the address (reset, or mistyped), or no `holidays.json` for a holidays request |
| 413 | The calendar is bigger than 8 MB |
| 422 | What Google sent is not a calendar |
| 502 / 504 | Google is down / too slow (8 seconds) |

## Pages

An answer has to fit the watch's memory, so a busy calendar comes in pages.

- A first page (`c` not `1`) holds the events that are still running at `s` or begin before `e`.
  An all-day event counts as running until 14 hours after its end: its day is not over everywhere on earth.
- Events are added while the answer stays under the size. The first 3 always go, without their description when
  that makes them fit. Events with the same start are never split over two pages.
- `x` is the start of the first event that was left out. The watch then asks again with `s=<x>` and `c=1`, and
  gets the events that begin from `s` on.

The proxy keeps nothing between two requests.

## Which events

- Timed events in any time zone (`TZID`, UTC, or the calendar's own zone `X-WR-TIMEZONE`), all-day events,
  events with `DTEND` or `DURATION`.
- Repeating events: `FREQ` daily, weekly, monthly, yearly with `INTERVAL`, `COUNT`, `UNTIL`, `BYDAY` (also `3FR`,
  `-1SU`), `BYMONTHDAY`, `BYMONTH`, `BYSETPOS`, `WKST`. `EXDATE` takes an occurrence out, an event with
  `RECURRENCE-ID` replaces one.
- A repeating event keeps its local time over a clock change (a 9:00 meeting stays at 9:00).
- Cancelled events (`STATUS:CANCELLED`) are left out.
- An event that can't be read (a broken date or repeat rule) is skipped. The rest of the calendar still comes.

## Holidays

With `hd` in the request the proxy fetches one of Google's public holiday calendars in place of `u`:
`https://calendar.google.com/calendar/ical/<language>.<country>%23holiday%40group.v.calendar.google.com/public/basic.ics`.

`holidays.json` holds the two tables: the watch's language number (`l`) gives Google's language code and the
country that goes with it, the app's country number (`hd`, 1 is the first, 0 means "the language's country") gives
Google's name for the country. Observances (Black Friday, the clock change) are taken out: their description has a
second line. All-day events are always included.

## Testing an implementation

`test/fixture.ics` is a calendar with one of everything, `test/expected.json` the events every implementation has to
give for it. Start the proxy with the environment variable `ICAL_TEST_FEED` set to the path of `fixture.ics` (it
then reads that file in place of any address) and run:

```
python3 test/conformance.py http://127.0.0.1:8080/
```
